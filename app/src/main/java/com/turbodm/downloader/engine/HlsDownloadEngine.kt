package com.turbodm.downloader.engine

import com.turbodm.downloader.data.DownloadCategory
import com.turbodm.downloader.data.DownloadSegment
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.SegmentStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Multi-threaded HLS (.m3u8) stream downloader:
 * - Resolves master playlists to the best variant if not already chosen
 * - Downloads `.ts` / `.m4s` segments concurrently with resume checkpoints
 * - Supports AES-128 encrypted HLS playlists and fMP4 `#EXT-X-MAP` init segments
 * - Merges cleanly into a single playable video file
 */
class HlsDownloadEngine(
    private val client: OkHttpClient,
    private val remuxer: ((inputFile: File, outputMp4: File) -> Boolean)? = null
) {

    suspend fun download(
        initialTask: DownloadTask,
        globalSpeedLimiter: SpeedLimiter? = null,
        onProgress: (DownloadTask) -> Unit
    ): DownloadTask = coroutineScope {
        val dir = File(initialTask.saveDir)
        if (!dir.exists()) dir.mkdirs()

        val tempDir = File(dir, ".turbodm_hls_${initialTask.id}")
        if (!tempDir.exists()) tempDir.mkdirs()

        var task = initialTask.copy(
            status = DownloadStatus.PROBING,
            isHls = true,
            category = DownloadCategory.VIDEO,
            errorMessage = null
        )
        onProgress(task)

        try {
            var playlistUrl = task.finalUrl
            var playlistText = fetchText(playlistUrl, task.headers)
            var parsed = HlsParser.parse(playlistText, playlistUrl)

            if (parsed is HlsPlaylist.Master) {
                val best = parsed.variants.firstOrNull()
                    ?: throw IOException("HLS master playlist contains no video streams")
                playlistUrl = best.url
                playlistText = fetchText(playlistUrl, task.headers)
                parsed = HlsParser.parse(playlistText, playlistUrl)
            }

            val media = parsed as? HlsPlaylist.Media
                ?: throw IOException("Invalid HLS media playlist")

            if (media.isEncryptedUnsupported) {
                throw IOException("This stream uses DRM/unsupported encryption (only unencrypted and AES-128 streams are supported)")
            }
            if (media.segments.isEmpty()) {
                throw IOException("HLS playlist contains no media segments")
            }

            val outputExt = if (media.initMapUrl != null) "mp4" else "ts"
            val currentName = task.fileName
            val fixedName = when {
                currentName.endsWith(".m3u8", ignoreCase = true) ->
                    currentName.substringBeforeLast('.') + ".$outputExt"
                !currentName.contains('.') -> "$currentName.$outputExt"
                else -> currentName
            }

            val totalSegments = media.segments.size
            val workerCount = task.maxConnections.coerceIn(1, 16).coerceAtMost(totalSegments)
            val initFile = if (media.initMapUrl != null) File(tempDir, "init.mp4") else null
            if (initFile != null && !initFile.exists()) {
                initFile.writeBytes(fetchBytes(media.initMapUrl!!, task.headers))
            }

            val keyCache = ConcurrentHashMap<String, ByteArray>()
            val queue = ConcurrentLinkedQueue(media.segments)
            val completedCount = AtomicInteger(0)
            val totalDownloadedBytes = AtomicLong(0L)

            // Account for previously downloaded segments on resume.
            media.segments.forEach { seg ->
                val f = segmentFile(tempDir, seg.index)
                if (f.exists() && f.length() > 0L) {
                    completedCount.incrementAndGet()
                    totalDownloadedBytes.addAndGet(f.length())
                }
            }

            val workerStates = (1..workerCount).map { idx ->
                DownloadSegment(
                    id = idx,
                    startByte = 0L,
                    endByte = 0L,
                    status = SegmentStatus.CONNECTING,
                    statusMessage = "Starting..."
                )
            }.toMutableList()
            val workerLock = Any()

            task = task.copy(
                finalUrl = playlistUrl,
                fileName = FormatUtils.sanitizeFileName(fixedName),
                mimeType = if (outputExt == "mp4") "video/mp4" else "video/mp2t",
                resumable = true,
                status = DownloadStatus.DOWNLOADING,
                hlsTotalSegments = totalSegments,
                hlsCompletedSegments = completedCount.get(),
                downloadedBytes = totalDownloadedBytes.get(),
                segments = synchronized(workerLock) { workerStates.toList() }
            )
            onProgress(task)

            val taskLimiter = SpeedLimiter(task.speedLimitKbps)
            val fatalError = AtomicReference<Throwable?>(null)

            val reporterJob = launch(Dispatchers.IO) {
                var lastBytes = totalDownloadedBytes.get()
                var lastTime = System.nanoTime()
                var ewmaSpeed = 0.0
                while (isActive) {
                    delay(250L)
                    val now = System.nanoTime()
                    val curBytes = totalDownloadedBytes.get()
                    val dt = (now - lastTime) / 1_000_000_000.0
                    if (dt > 0.05) {
                        val instant = ((curBytes - lastBytes).coerceAtLeast(0L)) / dt
                        ewmaSpeed = if (ewmaSpeed <= 0.0) instant else ewmaSpeed * 0.65 + instant * 0.35
                        lastBytes = curBytes
                        lastTime = now
                    }
                    task = task.copy(
                        downloadedBytes = curBytes,
                        hlsCompletedSegments = completedCount.get(),
                        speedBytesPerSec = ewmaSpeed.toLong().coerceAtLeast(0L),
                        segments = synchronized(workerLock) { workerStates.toList() },
                        status = DownloadStatus.DOWNLOADING
                    )
                    onProgress(task)
                }
            }

            try {
                val jobs = (0 until workerCount).map { workerIdx ->
                    async(Dispatchers.IO) {
                        while (isActive && fatalError.get() == null) {
                            val seg = queue.poll() ?: break
                            val outFile = segmentFile(tempDir, seg.index)
                            if (outFile.exists() && outFile.length() > 0L) {
                                continue
                            }

                            synchronized(workerLock) {
                                workerStates[workerIdx] = workerStates[workerIdx].copy(
                                    status = SegmentStatus.RECEIVING,
                                    statusMessage = "Chunk ${seg.index + 1}/$totalSegments"
                                )
                            }

                            try {
                                val data = fetchHlsSegmentWithRetry(seg, task.headers, keyCache)
                                val tmp = File(tempDir, "${outFile.name}.tmp")
                                tmp.writeBytes(data)
                                if (!tmp.renameTo(outFile)) {
                                    outFile.writeBytes(data)
                                    tmp.delete()
                                }
                                totalDownloadedBytes.addAndGet(data.size.toLong())
                                completedCount.incrementAndGet()
                                synchronized(workerLock) {
                                    workerStates[workerIdx] = workerStates[workerIdx].copy(
                                        downloadedBytes = workerStates[workerIdx].downloadedBytes + data.size.toLong(),
                                        status = SegmentStatus.RECEIVING,
                                        statusMessage = "Done chunk ${seg.index + 1}"
                                    )
                                }
                                taskLimiter.acquire(data.size)
                                globalSpeedLimiter?.acquire(data.size)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                synchronized(workerLock) {
                                    workerStates[workerIdx] = workerStates[workerIdx].copy(
                                        status = SegmentStatus.ERROR,
                                        statusMessage = t.message ?: "Error"
                                    )
                                }
                                fatalError.compareAndSet(null, t)
                            }
                        }
                        synchronized(workerLock) {
                            if (workerStates[workerIdx].status != SegmentStatus.ERROR) {
                                workerStates[workerIdx] = workerStates[workerIdx].copy(
                                    status = SegmentStatus.COMPLETED,
                                    statusMessage = "Completed",
                                    speedBytesPerSec = 0L
                                )
                            }
                        }
                    }
                }
                jobs.awaitAll()
            } finally {
                reporterJob.cancel()
            }

            val err = fatalError.get()
            if (err != null) {
                val failed = task.copy(
                    status = DownloadStatus.FAILED,
                    downloadedBytes = totalDownloadedBytes.get(),
                    hlsCompletedSegments = completedCount.get(),
                    speedBytesPerSec = 0L,
                    errorMessage = err.message ?: "HLS download failed",
                    segments = synchronized(workerLock) { workerStates.toList() }
                )
                onProgress(failed)
                return@coroutineScope failed
            }

            // Merge chunks sequentially into the final video file.
            task = task.copy(
                status = DownloadStatus.MERGING,
                speedBytesPerSec = 0L,
                hlsCompletedSegments = totalSegments
            )
            onProgress(task)

            val outputName = SegmentedDownloadEngine.uniqueFileName(dir, task.fileName)
            val outputFile = File(dir, outputName)
            BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024).use { out ->
                if (initFile != null && initFile.exists()) {
                    initFile.inputStream().use { it.copyTo(out) }
                }
                for (seg in media.segments) {
                    val f = segmentFile(tempDir, seg.index)
                    if (!f.exists()) throw IOException("Missing HLS segment #${seg.index + 1}")
                    f.inputStream().use { it.copyTo(out) }
                }
            }

            var finalFile = outputFile
            var finalName = outputName
            var finalMime = task.mimeType

            // Remux concatenated MPEG-TS into a seek-indexed MP4 container so +5s/+10s seeking works cleanly.
            if (remuxer != null && outputExt == "ts") {
                val mp4CandidateName = SegmentedDownloadEngine.uniqueFileName(
                    dir,
                    outputName.substringBeforeLast('.') + ".mp4"
                )
                val mp4File = File(dir, mp4CandidateName)
                val ok = runCatching { remuxer.invoke(outputFile, mp4File) }.getOrDefault(false)
                if (ok && mp4File.exists() && mp4File.length() > 1024L) {
                    runCatching { outputFile.delete() }
                    finalFile = mp4File
                    finalName = mp4CandidateName
                    finalMime = "video/mp4"
                } else {
                    runCatching { mp4File.delete() }
                }
            }

            // Clean up temp chunk directory.
            tempDir.deleteRecursively()

            val finalSize = finalFile.length()
            val completed = task.copy(
                fileName = finalName,
                mimeType = finalMime,
                totalBytes = finalSize,
                downloadedBytes = finalSize,
                hlsCompletedSegments = totalSegments,
                status = DownloadStatus.COMPLETED,
                speedBytesPerSec = 0L,
                errorMessage = null,
                completedAt = System.currentTimeMillis(),
                segments = synchronized(workerLock) {
                    workerStates.map {
                        it.copy(status = SegmentStatus.COMPLETED, statusMessage = "Merged", speedBytesPerSec = 0L)
                    }
                }
            )
            onProgress(completed)
            return@coroutineScope completed
        } catch (ce: CancellationException) {
            val paused = task.copy(
                status = DownloadStatus.PAUSED,
                speedBytesPerSec = 0L,
                segments = task.segments.map {
                    if (it.status == SegmentStatus.RECEIVING || it.status == SegmentStatus.CONNECTING) {
                        it.copy(status = SegmentStatus.PAUSED, statusMessage = "Paused", speedBytesPerSec = 0L)
                    } else it
                }
            )
            onProgress(paused)
            throw ce
        } catch (t: Throwable) {
            val failed = task.copy(
                status = DownloadStatus.FAILED,
                speedBytesPerSec = 0L,
                errorMessage = t.message ?: "HLS download failed"
            )
            onProgress(failed)
            return@coroutineScope failed
        }
    }

    private suspend fun fetchHlsSegmentWithRetry(
        segment: HlsMediaSegment,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>
    ): ByteArray {
        var lastError: Throwable? = null
        for (attempt in 1..4) {
            try {
                val raw = fetchBytes(segment.url, headers)
                val key = segment.key
                if (key != null && key.method == "AES-128" && !key.uri.isNullOrBlank()) {
                    val keyBytes = keyCache.getOrPut(key.uri) {
                        fetchBytes(key.uri, headers)
                    }
                    return HlsParser.decryptAes128(raw, keyBytes, key.ivHex, segment.sequenceNumber)
                }
                return raw
            } catch (t: Throwable) {
                lastError = t
                if (attempt < 4) delay(600L * attempt)
            }
        }
        throw lastError ?: IOException("Failed to fetch HLS segment #${segment.index}")
    }

    private fun fetchText(url: String, headers: Map<String, String>): String {
        val req = buildRequest(url, headers)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} loading playlist")
            return res.body?.string() ?: throw IOException("Empty playlist response")
        }
    }

    private fun fetchBytes(url: String, headers: Map<String, String>): ByteArray {
        val req = buildRequest(url, headers)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} downloading segment")
            return res.body?.bytes() ?: throw IOException("Empty segment response")
        }
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                builder.header(k, v)
            }
        }
        return builder.build()
    }

    private fun segmentFile(tempDir: File, index: Int): File =
        File(tempDir, String.format("seg_%06d.chunk", index))
}
