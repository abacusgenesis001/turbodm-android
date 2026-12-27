package com.turbodm.downloader.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.data.SegmentStatus
import com.turbodm.downloader.data.SettingsRepository
import com.turbodm.downloader.data.TaskRepository
import com.turbodm.downloader.service.DownloadForegroundService
import com.turbodm.downloader.service.MediaStoreExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class TurboDownloadManager(
    private val context: Context,
    private val client: OkHttpClient,
    private val taskRepository: TaskRepository,
    private val settingsRepository: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probe = HttpProbe(client)
    private val segmentedEngine = SegmentedDownloadEngine(
        client = client,
        probe = probe,
        directOutputProvider = MediaStoreExporter.createDirectOutputProvider(context)
    )
    private val hlsEngine = HlsDownloadEngine(
        client = client,
        chunkRemuxer = { chunkFiles, dir, desiredMp4Name, estimatedDurationUs, onProgress ->
            val inputBytes = chunkFiles.sumOf { it.length() }
            var outcome = RemuxOutcome.FAILED

            // Fast path on Android 10+: remux directly from chunks into public Downloads/TurboDM
            // (eliminates both intermediate .ts concatenation AND the post-download copy pass!).
            val pending = MediaStoreExporter.createPendingDownload(context, desiredMp4Name, "video/mp4")
            if (pending != null) {
                outcome = runCatching {
                    context.contentResolver.openFileDescriptor(pending.uri, "rw")?.use { pfd ->
                        TsToMp4Remuxer.remuxChunksToFd(
                            chunkFiles = chunkFiles,
                            outputFd = pfd.fileDescriptor,
                            estimatedDurationUs = estimatedDurationUs,
                            onProgress = onProgress
                        )
                    } ?: RemuxOutcome.FAILED
                }.getOrDefault(RemuxOutcome.FAILED)
                if (outcome == RemuxOutcome.OK) {
                    val size = MediaStoreExporter.finalizePendingDownload(context, pending.uri)
                    if (RemuxValidator.isOutputComplete(outputBytes = size, inputBytes = inputBytes)) {
                        return@HlsDownloadEngine HlsRemuxResult(
                            fileName = pending.displayName,
                            fileSize = size,
                            mimeType = "video/mp4",
                            exportedUri = pending.uri.toString()
                        )
                    }
                    outcome = RemuxOutcome.TRUNCATED
                }
                MediaStoreExporter.abortPendingDownload(context, pending.uri)
            }

            // Do not waste minutes retrying the exact same stream if MediaExtractor already stopped early!
            if (outcome == RemuxOutcome.TRUNCATED) {
                return@HlsDownloadEngine null
            }

            // Fallback: remux directly from chunks into local MP4 (still skips intermediate .ts!).
            val localName = SegmentedDownloadEngine.uniqueFileName(dir, desiredMp4Name)
            val localMp4 = File(dir, localName)
            val localOk = TsToMp4Remuxer.remuxChunks(
                chunkFiles = chunkFiles,
                outputMp4 = localMp4,
                estimatedDurationUs = estimatedDurationUs,
                onProgress = onProgress
            )
            if (localOk && localMp4.exists() &&
                RemuxValidator.isOutputComplete(outputBytes = localMp4.length(), inputBytes = inputBytes)
            ) {
                HlsRemuxResult(
                    fileName = localName,
                    fileSize = localMp4.length(),
                    mimeType = "video/mp4",
                    exportedUri = null
                )
            } else {
                runCatching { localMp4.delete() }
                null
            }
        }
    )
    private val globalSpeedLimiter = SpeedLimiter(settingsRepository.settings.value.globalSpeedLimitKbps)

    private val _tasks = MutableStateFlow(taskRepository.loadAll())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _totalSpeedBytesPerSec = MutableStateFlow(0L)
    val totalSpeedBytesPerSec: StateFlow<Long> = _totalSpeedBytesPerSec.asStateFlow()

    private val _detectedMedia = MutableStateFlow<List<DetectedMedia>>(emptyList())
    val detectedMedia: StateFlow<List<DetectedMedia>> = _detectedMedia.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val lastPersistMap = ConcurrentHashMap<String, Long>()
    private val probedMediaUrls = ConcurrentHashMap.newKeySet<String>()
    private val listLock = Any()

    init {
        scope.launch {
            settingsRepository.settings.collect { settings ->
                globalSpeedLimiter.limitKbps = settings.globalSpeedLimitKbps
            }
        }
    }

    sealed class UrlInspectOutcome {
        data class DirectFile(val probe: ProbeResult) : UrlInspectOutcome()
        data class HlsStream(
            val url: String,
            val title: String,
            val variants: List<HlsVariant>,
            val durationSec: Double?,
            val estimatedSize: Long
        ) : UrlInspectOutcome()
        data class PageMediaList(
            val pageUrl: String,
            val pageTitle: String,
            val items: List<DetectedMedia>,
            val hint: String? = null
        ) : UrlInspectOutcome()
        data class Error(val message: String) : UrlInspectOutcome()
    }

    suspend fun inspectUrl(url: String, headers: Map<String, String> = emptyMap()): ProbeResult? =
        withContext(Dispatchers.IO) {
            runCatching { probe.probe(url, headers) }.getOrNull()
        }

    suspend fun parseUrlForDialog(
        url: String,
        headers: Map<String, String> = emptyMap(),
        onStatus: (String) -> Unit = {}
    ): UrlInspectOutcome = withContext(Dispatchers.IO) {
        val clean = url.trim()
        val settings = settingsRepository.settings.value
        onStatus("Checking URL...")
        val probed = runCatching { probe.probe(clean, headers) }.getOrNull()

        // 1. Direct HLS playlist URL (.m3u8)
        if (probed?.isHls == true || HttpProbe.isHlsResource(clean, probed?.mimeType)) {
            onStatus("Parsing HLS stream qualities...")
            val variants = fetchHlsVariants(probed?.finalUrl ?: clean, headers)
            val info = probeHlsInfo(probed?.finalUrl ?: clean, headers)
            return@withContext UrlInspectOutcome.HlsStream(
                url = probed?.finalUrl ?: clean,
                title = probed?.fileName ?: FormatUtils.inferFileName(clean),
                variants = variants,
                durationSec = info?.durationSec,
                estimatedSize = info?.estimatedBytes ?: -1L
            )
        }

        // 2. HTML webpage -> parse ALL videos, audio, and downloadable files on the page!
        val mimeLower = probed?.mimeType.orEmpty().lowercase()
        val looksHtml = mimeLower.contains("text/html") || mimeLower.contains("application/xhtml")
        if (looksHtml) {
            onStatus("Scanning webpage HTML for videos & files...")
            val pageParser = PageMediaParser(client, probe)
            val staticResult = pageParser.fetchAndParse(
                pageUrl = probed?.finalUrl ?: clean,
                headers = headers,
                checkAdBlock = settings.adBlockEnabled,
                allowlist = settings.adBlockAllowlist,
                enrichTopItems = true
            )

            if (staticResult.items.isNotEmpty()) {
                return@withContext UrlInspectOutcome.PageMediaList(
                    pageUrl = staticResult.pageUrl,
                    pageTitle = staticResult.pageTitle,
                    items = staticResult.items,
                    hint = staticResult.hint
                )
            }

            // Pass 2: Lightweight headless WebView scan for dynamic JS SPAs.
            onStatus("Scanning dynamic JavaScript players...")
            val jsFound = runCatching {
                HeadlessPageScanner.scan(context, probed?.finalUrl ?: clean, settings, timeoutMs = 7500L)
            }.getOrDefault(emptyList())

            if (jsFound.isNotEmpty()) {
                // Enrich discovered items with MB sizes / HLS metadata.
                val enriched = jsFound.take(12).map { item ->
                    if (item.estimatedSize > 0L) return@map item
                    val isHls = item.mediaType == MediaType.HLS_MASTER || item.mediaType == MediaType.HLS_MEDIA
                    if (isHls) {
                        val info = probeHlsInfo(item.url, item.headers)
                        item.copy(
                            estimatedSize = info?.estimatedBytes ?: -1L,
                            resolution = info?.resolution,
                            durationSec = info?.durationSec
                        )
                    } else {
                        val p = runCatching { probe.probe(item.url, item.headers) }.getOrNull()
                        if (p != null) {
                            item.copy(
                                estimatedSize = if (p.contentLength > 0L) p.contentLength else -1L,
                                mimeType = p.mimeType.ifBlank { item.mimeType }
                            )
                        } else item
                    }
                }
                return@withContext UrlInspectOutcome.PageMediaList(
                    pageUrl = staticResult.pageUrl,
                    pageTitle = staticResult.pageTitle,
                    items = enriched,
                    hint = null
                )
            }

            return@withContext UrlInspectOutcome.PageMediaList(
                pageUrl = staticResult.pageUrl,
                pageTitle = staticResult.pageTitle,
                items = emptyList(),
                hint = staticResult.hint
            )
        }

        // 3. Direct downloadable file (MP4/MP3/ZIP/APK/EXE/PDF/etc.)
        if (probed != null) {
            return@withContext UrlInspectOutcome.DirectFile(probed)
        }

        return@withContext UrlInspectOutcome.Error("Could not reach URL (you can still try downloading or open in Browser).")
    }

    suspend fun fetchHlsVariants(url: String, headers: Map<String, String> = emptyMap()): List<HlsVariant> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(url)
                headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
                }
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string() ?: return@use emptyList()
                    when (val parsed = HlsParser.parse(body, resp.request.url.toString())) {
                        is HlsPlaylist.Master -> parsed.variants
                        is HlsPlaylist.Media -> emptyList()
                    }
                }
            }.getOrDefault(emptyList())
        }

    fun recordDetectedMedia(media: DetectedMedia) {
        val current = _detectedMedia.value
        if (current.any { it.url == media.url }) return
        val shouldProbe = media.estimatedSize <= 0L && probedMediaUrls.add(media.url)
        val initial = if (shouldProbe) media.copy(sizeChecking = true) else media
        _detectedMedia.value = (listOf(initial) + current).take(60)
        if (shouldProbe) {
            scope.launch { enrichDetectedMedia(initial) }
        }
    }

    fun clearDetectedMedia() {
        _detectedMedia.value = emptyList()
        probedMediaUrls.clear()
    }

    private fun updateDetectedMedia(url: String, transform: (DetectedMedia) -> DetectedMedia) {
        _detectedMedia.value = _detectedMedia.value.map {
            if (it.url == url) transform(it) else it
        }
    }

    /**
     * Fetches exact file size (MBs), server filename, and (for HLS streams) duration + resolution
     * + estimated size in the background so the grabber displays specific video info.
     */
    private suspend fun enrichDetectedMedia(media: DetectedMedia) {
        try {
            val isHls = media.mediaType == MediaType.HLS_MASTER ||
                media.mediaType == MediaType.HLS_MEDIA ||
                HttpProbe.isHlsResource(media.url, media.mimeType)

            if (isHls) {
                val info = probeHlsInfo(media.url, media.headers)
                updateDetectedMedia(media.url) { cur ->
                    val resSuffix = info?.resolution?.substringAfter('x')?.takeIf { it.isNotBlank() }?.let { "_${it}p" }.orEmpty()
                    val baseName = cur.fileName.substringBeforeLast('.')
                    val nextName = if (resSuffix.isNotEmpty() && !baseName.endsWith(resSuffix)) {
                        FormatUtils.sanitizeFileName("$baseName$resSuffix.mp4")
                    } else {
                        cur.fileName
                    }
                    cur.copy(
                        estimatedSize = info?.estimatedBytes ?: cur.estimatedSize,
                        resolution = info?.resolution ?: cur.resolution,
                        durationSec = info?.durationSec ?: cur.durationSec,
                        fileName = nextName,
                        sizeChecking = false
                    )
                }
            } else {
                val probed = runCatching { probe.probe(media.url, media.headers) }.getOrNull()
                if (probed != null) {
                    val mime = probed.mimeType.lowercase()
                    val isObviouslyNotDownloadable = mime.startsWith("text/html") ||
                        mime.startsWith("text/css") ||
                        mime.startsWith("image/") ||
                        mime.contains("javascript")
                    if (isObviouslyNotDownloadable && media.url.substringBefore('?').substringAfterLast('/').none { it == '.' }) {
                        _detectedMedia.value = _detectedMedia.value.filterNot { it.url == media.url }
                        return
                    }
                    if (probed.isHls) {
                        val info = probeHlsInfo(probed.finalUrl, media.headers)
                        updateDetectedMedia(media.url) { cur ->
                            cur.copy(
                                mediaType = MediaType.HLS_MASTER,
                                mimeType = "application/vnd.apple.mpegurl",
                                estimatedSize = info?.estimatedBytes ?: cur.estimatedSize,
                                resolution = info?.resolution ?: cur.resolution,
                                durationSec = info?.durationSec ?: cur.durationSec,
                                sizeChecking = false
                            )
                        }
                        return
                    }
                }
                updateDetectedMedia(media.url) { cur ->
                    if (probed == null) {
                        cur.copy(sizeChecking = false)
                    } else {
                        val serverName = probed.fileName.takeIf {
                            it.isNotBlank() && !it.startsWith("file_") && !it.endsWith(".bin")
                        }
                        val preferredName = when {
                            cur.fileName.startsWith("file_") && serverName != null -> serverName
                            serverName != null && serverName.length > cur.fileName.length -> serverName
                            else -> cur.fileName
                        }
                        cur.copy(
                            estimatedSize = if (probed.contentLength > 0L) probed.contentLength else cur.estimatedSize,
                            mimeType = probed.mimeType.ifBlank { cur.mimeType },
                            fileName = preferredName,
                            sizeChecking = false
                        )
                    }
                }
            }
        } catch (_: Exception) {
            updateDetectedMedia(media.url) { it.copy(sizeChecking = false) }
        }
    }

    private data class HlsInfo(
        val estimatedBytes: Long,
        val resolution: String?,
        val durationSec: Double
    )

    private fun probeHlsInfo(url: String, headers: Map<String, String>): HlsInfo? {
        fun fetchText(u: String): String? = runCatching {
            val b = Request.Builder().url(u)
            headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) b.header(k, v) }
            client.newCall(b.build()).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()
            }
        }.getOrNull()

        var targetUrl = url
        var bandwidth = 0L
        var resolution: String? = null
        val rootText = fetchText(targetUrl) ?: return null
        var parsed = HlsParser.parse(rootText, targetUrl)

        if (parsed is HlsPlaylist.Master) {
            val best = parsed.variants.firstOrNull() ?: return null
            targetUrl = best.url
            bandwidth = best.bandwidth
            resolution = best.resolution
            val subText = fetchText(targetUrl) ?: return null
            parsed = HlsParser.parse(subText, targetUrl)
        }

        val media = parsed as? HlsPlaylist.Media ?: return null
        if (media.segments.isEmpty()) return null
        val totalDuration = media.segments.sumOf { it.durationSec }

        var estimatedBytes = if (bandwidth > 0L && totalDuration > 0.0) {
            ((bandwidth.toDouble() * totalDuration) / 8.0).toLong()
        } else {
            -1L
        }

        // If master bandwidth wasn't declared, sample a single segment to estimate total MBs.
        if (estimatedBytes <= 0L) {
            val sampleSeg = media.segments[media.segments.size / 2]
            val sampleSize = runCatching { probe.probe(sampleSeg.url, headers).contentLength }.getOrDefault(-1L)
            if (sampleSize > 0L) {
                estimatedBytes = sampleSize * media.segments.size
            }
        }

        return HlsInfo(
            estimatedBytes = estimatedBytes,
            resolution = resolution,
            durationSec = totalDuration
        )
    }

    fun enqueue(
        url: String,
        fileName: String? = null,
        maxConnections: Int? = null,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        knownSize: Long = -1L,
        isHls: Boolean = false,
        startImmediately: Boolean = true
    ): DownloadTask {
        val saveDir = MediaStoreExporter.getWorkingDownloadDir(context).absolutePath
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val inferred = fileName?.takeIf { it.isNotBlank() }
            ?.let { FormatUtils.sanitizeFileName(it) }
            ?: FormatUtils.inferFileName(url, mimeType = resolvedMime)
        val uniqueName = SegmentedDownloadEngine.uniqueFileName(File(saveDir), inferred)
        val hlsDetected = isHls || HttpProbe.isHlsResource(url, resolvedMime)
        val conns = (maxConnections ?: settingsRepository.settings.value.defaultConnections).coerceIn(1, 16)

        val defaultHeaders = headers.toMutableMap()
        if (defaultHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            defaultHeaders["User-Agent"] = settingsRepository.settings.value.defaultUserAgent
        }

        val task = DownloadTask(
            url = url.trim(),
            finalUrl = url.trim(),
            fileName = uniqueName,
            saveDir = saveDir,
            category = FormatUtils.classifyCategory(uniqueName, resolvedMime),
            mimeType = resolvedMime,
            totalBytes = knownSize,
            maxConnections = conns,
            status = if (startImmediately) DownloadStatus.QUEUED else DownloadStatus.PAUSED,
            isHls = hlsDetected,
            headers = defaultHeaders
        )

        synchronized(listLock) {
            _tasks.value = listOf(task) + _tasks.value
            persistNow()
        }

        if (startImmediately) {
            schedulePending()
        }
        return task
    }

    fun startOrResume(taskId: String) {
        updateTask(taskId, forcePersist = true) {
            if (it.status == DownloadStatus.COMPLETED) return@updateTask it
            it.copy(status = DownloadStatus.QUEUED, errorMessage = null, speedBytesPerSec = 0L)
        }
        schedulePending()
    }

    fun pause(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        updateTask(taskId, forcePersist = true) { task ->
            if (task.status == DownloadStatus.COMPLETED) return@updateTask task
            task.copy(
                status = DownloadStatus.PAUSED,
                speedBytesPerSec = 0L,
                segments = task.segments.map { seg ->
                    if (seg.status == SegmentStatus.RECEIVING || seg.status == SegmentStatus.CONNECTING) {
                        seg.copy(status = SegmentStatus.PAUSED, statusMessage = "Paused", speedBytesPerSec = 0L)
                    } else seg
                }
            )
        }
        recomputeTotalSpeed()
        schedulePending()
    }

    fun pauseAll() {
        val ids = _tasks.value
            .filter {
                it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.PROBING ||
                    it.status == DownloadStatus.QUEUED
            }
            .map { it.id }
        ids.forEach { pause(it) }
    }

    fun resumeAll() {
        synchronized(listLock) {
            _tasks.value = _tasks.value.map { task ->
                if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
                    task.copy(status = DownloadStatus.QUEUED, errorMessage = null)
                } else task
            }
            persistNow()
        }
        schedulePending()
    }

    fun setTaskSpeedLimit(taskId: String, limitKbps: Int) {
        updateTask(taskId, forcePersist = true) { it.copy(speedLimitKbps = limitKbps.coerceAtLeast(0)) }
    }

    fun removeTask(taskId: String, deleteFile: Boolean) {
        activeJobs.remove(taskId)?.cancel()
        var removed: DownloadTask? = null
        synchronized(listLock) {
            removed = _tasks.value.firstOrNull { it.id == taskId }
            _tasks.value = _tasks.value.filterNot { it.id == taskId }
            persistNow()
        }
        if (deleteFile && removed != null) {
            val target = removed!!
            scope.launch {
                MediaStoreExporter.deleteExportedFile(context, target)
            }
        }
        recomputeTotalSpeed()
        schedulePending()
    }

    fun clearCompleted() {
        synchronized(listLock) {
            _tasks.value = _tasks.value.filterNot { it.status == DownloadStatus.COMPLETED }
            persistNow()
        }
    }

    private fun schedulePending() {
        val settings = settingsRepository.settings.value
        if (settings.wifiOnly && !isOnWifi()) {
            return
        }
        val maxConcurrent = settings.maxConcurrentDownloads.coerceIn(1, 5)
        val availableSlots = (maxConcurrent - activeJobs.size).coerceAtLeast(0)
        if (availableSlots == 0) return

        val candidates = _tasks.value
            .filter { it.status == DownloadStatus.QUEUED && !activeJobs.containsKey(it.id) }
            .take(availableSlots)

        if (candidates.isNotEmpty()) {
            DownloadForegroundService.start(context)
        }

        candidates.forEach { task ->
            val job = scope.launch {
                runTask(task)
            }
            activeJobs[task.id] = job
            job.invokeOnCompletion {
                activeJobs.remove(task.id)
                recomputeTotalSpeed()
                schedulePending()
            }
        }
    }

    private suspend fun runTask(task: DownloadTask) {
        try {
            val onEngineProgress: (DownloadTask) -> Unit = { updated ->
                if (updated.status == DownloadStatus.COMPLETED && updated.exportedUri == null) {
                    applyProgress(updated.copy(status = DownloadStatus.MERGING, mergeProgress = 0))
                } else {
                    applyProgress(updated)
                }
            }
            val result = if (task.isHls) {
                hlsEngine.download(task, globalSpeedLimiter, onEngineProgress)
            } else {
                segmentedEngine.download(task, globalSpeedLimiter, onEngineProgress)
            }

            if (result.status == DownloadStatus.COMPLETED) {
                val finalTask = if (result.exportedUri != null) {
                    result.copy(mergeProgress = 100, mergeStage = null)
                } else {
                    var lastPct = -1
                    applyProgress(
                        result.copy(
                            status = DownloadStatus.MERGING,
                            speedBytesPerSec = 0L,
                            mergeProgress = 0,
                            mergeStage = "Saving to Downloads"
                        )
                    )
                    val exportedUri = runCatching {
                        MediaStoreExporter.exportToPublicDownloads(context, result) { pct ->
                            if (pct != lastPct) {
                                lastPct = pct
                                applyProgress(
                                    result.copy(
                                        status = DownloadStatus.MERGING,
                                        speedBytesPerSec = 0L,
                                        mergeProgress = pct,
                                        mergeStage = "Saving to Downloads"
                                    )
                                )
                            }
                        }
                    }.getOrNull()
                    if (exportedUri != null) {
                        result.copy(exportedUri = exportedUri, mergeProgress = 100, mergeStage = null)
                    } else {
                        result.copy(mergeProgress = 100, mergeStage = null)
                    }
                }
                applyProgress(finalTask, forcePersist = true)
                DownloadForegroundService.notifyCompleted(context, finalTask)
            }
        } catch (_: CancellationException) {
            // Already handled as PAUSED
        } catch (t: Throwable) {
            applyProgress(
                task.copy(
                    status = DownloadStatus.FAILED,
                    speedBytesPerSec = 0L,
                    errorMessage = t.message ?: "Unexpected download error"
                ),
                forcePersist = true
            )
        }
    }

    private fun applyProgress(updated: DownloadTask, forcePersist: Boolean = false) {
        val shouldPersist = forcePersist ||
            updated.status == DownloadStatus.COMPLETED ||
            updated.status == DownloadStatus.FAILED ||
            updated.status == DownloadStatus.PAUSED ||
            updated.status == DownloadStatus.PROBING ||
            shouldThrottlePersist(updated.id)

        synchronized(listLock) {
            if (_tasks.value.none { it.id == updated.id }) return
            _tasks.value = _tasks.value.map { if (it.id == updated.id) updated else it }
            if (shouldPersist) {
                persistNow()
            }
        }
        recomputeTotalSpeed()
    }

    private fun updateTask(
        taskId: String,
        forcePersist: Boolean = false,
        transform: (DownloadTask) -> DownloadTask
    ) {
        synchronized(listLock) {
            _tasks.value = _tasks.value.map { if (it.id == taskId) transform(it) else it }
            if (forcePersist) persistNow()
        }
    }

    private fun shouldThrottlePersist(taskId: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastPersistMap[taskId] ?: 0L
        return if (now - prev >= 1500L) {
            lastPersistMap[taskId] = now
            true
        } else false
    }

    private fun persistNow() {
        taskRepository.saveAll(_tasks.value)
    }

    private fun recomputeTotalSpeed() {
        _totalSpeedBytesPerSec.value = _tasks.value
            .filter { it.status == DownloadStatus.DOWNLOADING }
            .sumOf { it.speedBytesPerSec }
    }

    private fun isOnWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
