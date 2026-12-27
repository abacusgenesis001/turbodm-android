package com.turbodm.downloader.engine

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
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe positioned-write target backed by an OS file descriptor (e.g. a pending
 * `MediaStore` download on Android 10+ using `Os.pwrite`). Eliminates the slow multi-gigabyte
 * post-download copy from app-private storage into public `Downloads/TurboDM/`.
 */
interface DirectDownloadOutput : Closeable {
    val uriString: String
    val fileName: String
    fun preallocate(totalBytes: Long)
    fun truncateToZero()
    fun writeAt(offset: Long, buffer: ByteArray, length: Int)
    fun currentSize(): Long
}

interface DirectOutputProvider {
    fun exists(uriString: String): Boolean
    fun create(fileName: String, mimeType: String, totalBytes: Long): DirectDownloadOutput?
    fun open(uriString: String, fileName: String): DirectDownloadOutput?
    fun finalize(uriString: String): Long
    fun abort(uriString: String)
}

/**
 * IDM-style multi-part HTTP download engine:
 * - Probes server for Content-Length & byte-range support
 * - Splits file into N parallel segments (1..16)
 * - Writes disjoint byte ranges directly into the final `MediaStore` file via `Os.pwrite`
 *   (Android 10+, instant finalization!) or a `.turbodm.part` file via `RandomAccessFile`
 * - Dynamically splits the largest remaining segment when a worker finishes early
 * - Supports safe pause/resume, ETag/Last-Modified validation, retries, and speed limiting
 */
class SegmentedDownloadEngine(
    private val client: OkHttpClient,
    private val probe: HttpProbe = HttpProbe(client),
    private val directOutputProvider: DirectOutputProvider? = null
) {

    suspend fun download(
        initialTask: DownloadTask,
        globalSpeedLimiter: SpeedLimiter? = null,
        onProgress: (DownloadTask) -> Unit
    ): DownloadTask = coroutineScope {
        val dir = File(initialTask.saveDir)
        if (!dir.exists()) dir.mkdirs()

        var task = initialTask
        val partFile = File(dir, "${task.fileName}.turbodm.part")
        var directOutput: DirectDownloadOutput? = null

        try {
            // Probe server metadata if first start or missing file info.
            val existingDirectUri = task.exportedUri?.takeIf {
                directOutputProvider != null && directOutputProvider.exists(it)
            }
            val isFreshStart = task.segments.isEmpty() || (existingDirectUri == null && !partFile.exists())
            if (isFreshStart || task.totalBytes <= 0L) {
                task = task.copy(status = DownloadStatus.PROBING, speedBytesPerSec = 0L, errorMessage = null)
                onProgress(task)

                val probed = probe.probe(task.url, task.headers)
                val targetName = if (task.fileName.isBlank() || task.fileName == "download.bin") {
                    uniqueFileName(dir, probed.fileName)
                } else {
                    task.fileName
                }
                val newCategory = FormatUtils.classifyCategory(targetName, probed.mimeType)

                val canResume = probed.supportsRanges && probed.contentLength > 0L
                val segments = SegmentPlanner.planInitialSegments(
                    totalBytes = probed.contentLength,
                    maxConnections = task.maxConnections,
                    supportsRanges = canResume
                )
                task = task.copy(
                    finalUrl = probed.finalUrl,
                    fileName = targetName,
                    category = newCategory,
                    mimeType = probed.mimeType,
                    totalBytes = probed.contentLength,
                    downloadedBytes = 0L,
                    resumable = canResume,
                    etag = probed.etag,
                    lastModified = probed.lastModified,
                    segments = segments,
                    exportedUri = null,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = null
                )
                onProgress(task)
            } else {
                // Verify ETag/Last-Modified hasn't changed on remote server before resuming.
                val probed = runCatching { probe.probe(task.finalUrl, task.headers) }.getOrNull()
                if (probed != null) {
                    val etagChanged = task.etag != null && probed.etag != null && task.etag != probed.etag
                    val modChanged = task.lastModified != null && probed.lastModified != null &&
                        task.lastModified != probed.lastModified
                    if (etagChanged || modChanged || !probed.supportsRanges) {
                        val freshSegments = SegmentPlanner.planInitialSegments(
                            totalBytes = probed.contentLength,
                            maxConnections = task.maxConnections,
                            supportsRanges = probed.supportsRanges
                        )
                        existingDirectUri?.let { runCatching { directOutputProvider?.abort(it) } }
                        partFile.delete()
                        task = task.copy(
                            finalUrl = probed.finalUrl,
                            totalBytes = probed.contentLength,
                            downloadedBytes = 0L,
                            resumable = probed.supportsRanges,
                            etag = probed.etag,
                            lastModified = probed.lastModified,
                            segments = freshSegments,
                            exportedUri = null,
                            status = DownloadStatus.DOWNLOADING,
                            errorMessage = null
                        )
                    } else {
                        task = task.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
                    }
                } else {
                    task = task.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
                }
                onProgress(task)
            }

            // Prefer writing straight into the final public MediaStore download (Android 10+)
            // so completing a 1.78+ GB 8-part file takes milliseconds instead of minutes!
            if (directOutputProvider != null && task.resumable && task.totalBytes > 0L) {
                val resumeUri = task.exportedUri
                val opened = if (resumeUri != null && directOutputProvider.exists(resumeUri)) {
                    runCatching { directOutputProvider.open(resumeUri, task.fileName) }.getOrNull()
                } else {
                    runCatching {
                        directOutputProvider.create(task.fileName, task.mimeType, task.totalBytes)
                    }.getOrNull()
                }
                if (opened != null) {
                    val preallocOk = runCatching {
                        if (resumeUri == null || opened.currentSize() != task.totalBytes) {
                            opened.preallocate(task.totalBytes)
                        }
                    }.isSuccess
                    if (preallocOk) {
                        directOutput = opened
                        if (task.exportedUri != opened.uriString || task.fileName != opened.fileName) {
                            task = task.copy(
                                fileName = opened.fileName,
                                exportedUri = opened.uriString
                            )
                            onProgress(task)
                        }
                    } else {
                        runCatching { opened.close() }
                        if (resumeUri == null) {
                            runCatching { directOutputProvider.abort(opened.uriString) }
                        }
                    }
                }
            }

            val actualPartFile = File(dir, "${task.fileName}.turbodm.part")
            val actualFinalFile = File(dir, task.fileName)

            // Fallback local pre-allocation when not writing directly to MediaStore.
            if (directOutput == null && task.resumable && task.totalBytes > 0L) {
                if (!actualPartFile.exists() || actualPartFile.length() != task.totalBytes) {
                    RandomAccessFile(actualPartFile, "rw").use { raf ->
                        raf.setLength(task.totalBytes)
                    }
                }
            }

            val coordinator = SegmentCoordinator(task.segments)
            val taskLimiter = SpeedLimiter(task.speedLimitKbps)
            val rangeRejected = AtomicBoolean(false)
            val fatalError = AtomicReference<Throwable?>(null)
            val activeWorkers = java.util.concurrent.atomic.AtomicInteger(0)
            val directTruncateLock = java.util.concurrent.locks.ReentrantReadWriteLock()

            // Snapshot & EWMA speed reporter coroutine.
            val reporterJob = launch(Dispatchers.IO) {
                var lastBytes = coordinator.totalDownloaded()
                var lastTime = System.nanoTime()
                var ewmaSpeed = 0.0
                while (isActive) {
                    delay(PROGRESS_INTERVAL_MS)
                    val now = System.nanoTime()
                    val currentBytes = coordinator.totalDownloaded()
                    val dt = (now - lastTime) / 1_000_000_000.0
                    if (dt > 0.05) {
                        val instant = ((currentBytes - lastBytes).coerceAtLeast(0L)) / dt
                        ewmaSpeed = if (ewmaSpeed <= 0.0) instant else ewmaSpeed * 0.65 + instant * 0.35
                        lastBytes = currentBytes
                        lastTime = now
                    }
                    task = task.copy(
                        downloadedBytes = currentBytes,
                        segments = coordinator.snapshot(),
                        speedBytesPerSec = ewmaSpeed.toLong().coerceAtLeast(0L),
                        status = DownloadStatus.DOWNLOADING
                    )
                    onProgress(task)
                }
            }

            // Pick initial unfinished segments, plus fill up to maxConnections via dynamic splitting if resuming.
            val workerSlots = if (task.resumable) task.maxConnections.coerceIn(1, 16) else 1
            val pendingQueue = java.util.concurrent.ConcurrentLinkedQueue<DownloadSegment>()
            coordinator.snapshot()
                .filter { it.status != SegmentStatus.COMPLETED && (it.endByte < it.startByte || it.remainingBytes > 0L) }
                .forEach { pendingQueue.add(it) }

            val activeDirectOutput = directOutput
            try {
                val jobs = (0 until workerSlots).map {
                    async(Dispatchers.IO) {
                        activeWorkers.incrementAndGet()
                        try {
                            while (isActive && fatalError.get() == null) {
                                val segment = pendingQueue.poll()
                                    ?: if (task.resumable && !rangeRejected.get()) {
                                        coordinator.tryStealWork()
                                    } else {
                                        null
                                    }
                                    ?: break

                                val downloaded = downloadSegmentWithRetry(
                                    url = task.finalUrl,
                                    headers = task.headers,
                                    segment = segment,
                                    partFile = actualPartFile,
                                    directOutput = activeDirectOutput,
                                    directTruncateLock = directTruncateLock,
                                    coordinator = coordinator,
                                    taskLimiter = taskLimiter,
                                    globalLimiter = globalSpeedLimiter,
                                    supportsRange = task.resumable && !rangeRejected.get(),
                                    isRangeRejected = { rangeRejected.get() },
                                    onRangeRejected = {
                                        val wl = directTruncateLock.writeLock()
                                        wl.lock()
                                        try {
                                            if (rangeRejected.compareAndSet(false, true)) {
                                                val single = coordinator.resetToSingleStream(task.totalBytes)
                                                pendingQueue.clear()
                                                task = task.copy(resumable = false)
                                                if (activeDirectOutput != null) {
                                                    runCatching { activeDirectOutput.truncateToZero() }
                                                } else {
                                                    actualPartFile.delete()
                                                }
                                                pendingQueue.add(single)
                                            }
                                        } finally {
                                            wl.unlock()
                                        }
                                    }
                                )
                                if (!downloaded && rangeRejected.get()) {
                                    // Restart loop cleanly on single-stream fallback
                                    continue
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            fatalError.compareAndSet(null, t)
                        } finally {
                            activeWorkers.decrementAndGet()
                        }
                    }
                }
                jobs.awaitAll()
            } finally {
                reporterJob.cancel()
                runCatching { directOutput?.close() }
                directOutput = null
            }

            val err = fatalError.get()
            if (err != null) {
                coordinator.markUnfinishedAs(SegmentStatus.ERROR, err.message ?: "Network error")
                val failed = task.copy(
                    status = DownloadStatus.FAILED,
                    downloadedBytes = coordinator.totalDownloaded(),
                    segments = coordinator.snapshot(),
                    speedBytesPerSec = 0L,
                    errorMessage = err.message ?: "Download failed"
                )
                onProgress(failed)
                return@coroutineScope failed
            }

            // Finalize:
            // - Direct MediaStore path: simply flips IS_PENDING = 0 (~10ms, zero bytes copied!)
            // - Local path: atomically moves .turbodm.part -> final filename.
            val finalExportedUri: String?
            val finalSize: Long
            if (activeDirectOutput != null && directOutputProvider != null) {
                task = task.copy(
                    status = DownloadStatus.MERGING,
                    speedBytesPerSec = 0L,
                    mergeProgress = 99,
                    mergeStage = "Finalizing"
                )
                onProgress(task)
                finalExportedUri = activeDirectOutput.uriString
                val statSize = directOutputProvider.finalize(finalExportedUri)
                finalSize = if (statSize > 0L) statSize else coordinator.totalDownloaded()
            } else {
                task = task.copy(
                    status = DownloadStatus.MERGING,
                    speedBytesPerSec = 0L,
                    mergeProgress = 0,
                    mergeStage = "Finalizing"
                )
                onProgress(task)

                val outputFile = if (actualFinalFile.exists() && actualFinalFile.absolutePath != actualPartFile.absolutePath) {
                    val safeName = uniqueFileName(dir, task.fileName)
                    task = task.copy(fileName = safeName)
                    File(dir, safeName)
                } else {
                    actualFinalFile
                }
                if (!actualPartFile.renameTo(outputFile)) {
                    actualPartFile.copyTo(outputFile, overwrite = true)
                    actualPartFile.delete()
                }
                finalExportedUri = null
                finalSize = outputFile.length()
            }

            val completed = task.copy(
                totalBytes = if (task.totalBytes > 0L) task.totalBytes else finalSize,
                downloadedBytes = finalSize,
                exportedUri = finalExportedUri,
                mergeProgress = 100,
                mergeStage = null,
                segments = coordinator.snapshot().map {
                    it.copy(
                        status = SegmentStatus.COMPLETED,
                        statusMessage = "Completed",
                        speedBytesPerSec = 0L
                    )
                },
                status = DownloadStatus.COMPLETED,
                speedBytesPerSec = 0L,
                errorMessage = null,
                completedAt = System.currentTimeMillis()
            )
            onProgress(completed)
            return@coroutineScope completed
        } catch (ce: CancellationException) {
            val pausedSegments = task.segments.map { seg ->
                if (seg.status == SegmentStatus.RECEIVING || seg.status == SegmentStatus.CONNECTING) {
                    seg.copy(status = SegmentStatus.PAUSED, statusMessage = "Paused", speedBytesPerSec = 0L)
                } else {
                    seg
                }
            }
            val paused = task.copy(
                status = DownloadStatus.PAUSED,
                segments = pausedSegments,
                speedBytesPerSec = 0L
            )
            onProgress(paused)
            throw ce
        } catch (t: Throwable) {
            val failed = task.copy(
                status = DownloadStatus.FAILED,
                speedBytesPerSec = 0L,
                errorMessage = t.message ?: "Download failed"
            )
            onProgress(failed)
            return@coroutineScope failed
        } finally {
            runCatching { directOutput?.close() }
        }
    }

    private suspend fun downloadSegmentWithRetry(
        url: String,
        headers: Map<String, String>,
        segment: DownloadSegment,
        partFile: File,
        directOutput: DirectDownloadOutput?,
        directTruncateLock: java.util.concurrent.locks.ReentrantReadWriteLock,
        coordinator: SegmentCoordinator,
        taskLimiter: SpeedLimiter,
        globalLimiter: SpeedLimiter?,
        supportsRange: Boolean,
        isRangeRejected: () -> Boolean,
        onRangeRejected: () -> Unit
    ): Boolean = coroutineScope {
        var attempt = 0
        var lastError: Throwable? = null

        while (attempt < MAX_RETRIES && isActive) {
            val liveSeg = coordinator.getSegment(segment.id) ?: return@coroutineScope true
            if (liveSeg.endByte >= liveSeg.startByte && liveSeg.currentOffset > liveSeg.endByte) {
                coordinator.updateStatus(liveSeg.id, SegmentStatus.COMPLETED, "Completed", 0L)
                return@coroutineScope true
            }

            try {
                attempt++
                coordinator.updateStatus(
                    liveSeg.id,
                    SegmentStatus.CONNECTING,
                    if (attempt == 1) "Connecting..." else "Retrying ($attempt/$MAX_RETRIES)..."
                )

                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity")
                headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank() &&
                        !k.equals("Range", ignoreCase = true) &&
                        !k.equals("Accept-Encoding", ignoreCase = true)
                    ) {
                        reqBuilder.header(k, v)
                    }
                }
                if (supportsRange && liveSeg.endByte >= liveSeg.startByte) {
                    reqBuilder.header("Range", "bytes=${liveSeg.currentOffset}-${liveSeg.endByte}")
                }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (supportsRange && liveSeg.currentOffset > 0L && response.code == 200) {
                        // Server ignored Range header and sent full body; trigger clean fallback.
                        onRangeRejected()
                        return@coroutineScope false
                    }
                    if (!response.isSuccessful && response.code != 206) {
                        throw IOException("HTTP ${response.code}: ${response.message}")
                    }
                    val body = response.body ?: throw IOException("Empty response body")

                    val buffer = ByteArray(BUFFER_SIZE)
                    var windowBytes = 0L
                    var windowStart = System.nanoTime()
                    var segSpeed = 0L

                    val localRaf = if (directOutput == null) RandomAccessFile(partFile, "rw") else null
                    try {
                        body.byteStream().use { input ->
                            while (isActive) {
                                if (supportsRange && isRangeRejected()) return@coroutineScope false
                                val read = input.read(buffer)
                                if (read == -1) break
                                if (read == 0) continue

                                val rl = directTruncateLock.readLock()
                                rl.lock()
                                val reservation = try {
                                    if (supportsRange && isRangeRejected()) {
                                        return@coroutineScope false
                                    }
                                    val res = coordinator.reserveWrite(liveSeg.id, read, segSpeed)
                                        ?: break
                                    try {
                                        if (directOutput != null) {
                                            directOutput.writeAt(res.offset, buffer, res.length)
                                        } else {
                                            localRaf!!.seek(res.offset)
                                            localRaf.write(buffer, 0, res.length)
                                        }
                                    } catch (io: IOException) {
                                        coordinator.rollbackWrite(liveSeg.id, res.length)
                                        throw io
                                    }
                                    res
                                } finally {
                                    rl.unlock()
                                }

                                windowBytes += reservation.length
                                val elapsedSec = (System.nanoTime() - windowStart) / 1_000_000_000.0
                                if (elapsedSec >= 0.25) {
                                    segSpeed = (windowBytes / elapsedSec).toLong()
                                    windowBytes = 0L
                                    windowStart = System.nanoTime()
                                }

                                taskLimiter.acquire(reservation.length)
                                globalLimiter?.acquire(reservation.length)

                                if (reservation.reachedEnd) break
                            }
                        }
                    } finally {
                        runCatching { localRaf?.close() }
                    }
                }

                // If not already marked COMPLETED (open-ended stream reached EOF), mark it now.
                val after = coordinator.getSegment(liveSeg.id)
                if (after != null && (after.endByte < after.startByte || after.currentOffset > after.endByte)) {
                    coordinator.updateStatus(liveSeg.id, SegmentStatus.COMPLETED, "Completed", 0L)
                }
                return@coroutineScope true
            } catch (ce: CancellationException) {
                coordinator.updateStatus(liveSeg.id, SegmentStatus.PAUSED, "Paused", 0L)
                throw ce
            } catch (t: Throwable) {
                lastError = t
                if (attempt >= MAX_RETRIES) {
                    coordinator.updateStatus(liveSeg.id, SegmentStatus.ERROR, t.message ?: "Error", 0L)
                    throw t
                }
                coordinator.updateStatus(
                    liveSeg.id,
                    SegmentStatus.CONNECTING,
                    "Retry in ${attempt}s: ${t.message ?: "IO error"}",
                    0L
                )
                delay(1000L * attempt)
            }
        }

        if (lastError != null) throw lastError
        return@coroutineScope false
    }

    companion object {
        private const val BUFFER_SIZE = 128 * 1024 // 128 KB (4x fewer syscalls on large downloads)
        private const val MAX_RETRIES = 4
        private const val PROGRESS_INTERVAL_MS = 220L

        fun uniqueFileName(dir: File, desired: String): String {
            val sanitized = FormatUtils.sanitizeFileName(desired)
            var candidate = sanitized
            var index = 1
            val dot = sanitized.lastIndexOf('.')
            val base = if (dot > 0) sanitized.substring(0, dot) else sanitized
            val ext = if (dot > 0) sanitized.substring(dot) else ""
            while (File(dir, candidate).exists()) {
                candidate = "${base}_($index)$ext"
                index++
            }
            return candidate
        }
    }
}
