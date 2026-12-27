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
data class HlsRemuxResult(
    val fileName: String,
    val fileSize: Long,
    val mimeType: String = "video/mp4",
    val exportedUri: String? = null
)

class HlsDownloadEngine(
    private val client: OkHttpClient,
    private val remuxer: ((inputFile: File, outputMp4: File) -> Boolean)? = null,
    private val chunkRemuxer: ((
        chunkFiles: List<File>,
        dir: File,
        desiredMp4Name: String,
        estimatedDurationUs: Long,
        onProgress: (Int) -> Unit
    ) -> HlsRemuxResult?)? = null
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
            val uniqueInitUrls = media.segments.mapNotNull { it.initMapUrl }
                .ifEmpty { listOfNotNull(media.initMapUrl) }
                .distinct()
            val initFilesByUrl = linkedMapOf<String, File>()
            uniqueInitUrls.forEachIndexed { idx, mapUrl ->
                val f = File(tempDir, if (idx == 0) "init.mp4" else "init_$idx.mp4")
                if (!f.exists() || f.length() == 0L) {
                    f.writeBytes(fetchBytes(mapUrl, task.headers))
                }
                initFilesByUrl[mapUrl] = f
            }

            val keyCache = ConcurrentHashMap<String, ByteArray>()
            val completedCount = AtomicInteger(0)
            val totalDownloadedBytes = AtomicLong(0L)

            // Account for previously downloaded valid segments on resume; delete corrupt HTML/error chunks.
            val validChunkFlags = BooleanArray(totalSegments)
            media.segments.forEach { seg ->
                val f = segmentFile(tempDir, seg.index)
                if (isValidExistingChunk(f)) {
                    validChunkFlags[seg.index] = true
                    completedCount.incrementAndGet()
                    totalDownloadedBytes.addAndGet(f.length())
                } else if (f.exists()) {
                    runCatching { f.delete() }
                }
            }

            // Partition chunks into N contiguous ranges (Part 1 = chunks 0..k, Part 2 = k..2k, ..., Part N)
            // so all parts download simultaneously side-by-side just like Windows IDM!
            val partLock = Any()
            data class HlsPart(
                val id: Int,
                val startChunk: Int,
                var endChunk: Int, // inclusive; may shrink when an idle worker steals tail chunks
                var nextChunk: Int,
                var completedInPart: Int = 0,
                var bytesInPart: Long = 0L,
                var speedBytesPerSec: Long = 0L,
                var status: SegmentStatus = SegmentStatus.CONNECTING,
                var message: String = "Connecting..."
            ) {
                fun toSegment(): DownloadSegment {
                    val span = (endChunk - startChunk + 1).coerceAtLeast(1)
                    val pct = if (status == SegmentStatus.COMPLETED) 1f
                    else (completedInPart.toFloat() / span.toFloat()).coerceIn(0f, 1f)
                    return DownloadSegment(
                        id = id,
                        startByte = startChunk.toLong(),
                        endByte = endChunk.toLong(),
                        downloadedBytes = bytesInPart,
                        status = status,
                        statusMessage = message,
                        speedBytesPerSec = speedBytesPerSec,
                        progressOverride = pct
                    )
                }
            }

            val chunksPerPart = totalSegments / workerCount
            val parts = (0 until workerCount).map { idx ->
                val start = idx * chunksPerPart
                val end = if (idx == workerCount - 1) totalSegments - 1 else start + chunksPerPart - 1
                var doneHere = 0
                var bytesHere = 0L
                for (c in start..end) {
                    if (validChunkFlags[c]) {
                        val f = segmentFile(tempDir, c)
                        doneHere++
                        bytesHere += f.length()
                    }
                }
                HlsPart(
                    id = idx + 1,
                    startChunk = start,
                    endChunk = end,
                    nextChunk = start,
                    completedInPart = doneHere,
                    bytesInPart = bytesHere,
                    status = if (doneHere >= (end - start + 1)) SegmentStatus.COMPLETED else SegmentStatus.CONNECTING,
                    message = if (doneHere >= (end - start + 1)) "Completed" else "Connecting..."
                )
            }.toMutableList()

            fun snapshotSegments(): List<DownloadSegment> = synchronized(partLock) {
                parts.map { it.toSegment() }
            }

            fun claimNextChunk(part: HlsPart): Int? = synchronized(partLock) {
                // First take next unfinished chunk from this worker's own range.
                while (part.nextChunk <= part.endChunk) {
                    val candidate = part.nextChunk++
                    if (!validChunkFlags[candidate]) {
                        return@synchronized candidate
                    }
                }
                // Work stealing: split the largest remaining unfinished range in half!
                val donor = parts
                    .filter { it.id != part.id && (it.endChunk - it.nextChunk + 1) >= 2 }
                    .maxByOrNull { it.endChunk - it.nextChunk + 1 }
                    ?: return@synchronized null

                val remaining = donor.endChunk - donor.nextChunk + 1
                val newDonorEnd = donor.nextChunk + (remaining / 2) - 1
                val stolenStart = newDonorEnd + 1
                val stolenEnd = donor.endChunk
                donor.endChunk = newDonorEnd

                part.nextChunk = stolenStart + 1
                part.endChunk = stolenEnd
                return@synchronized stolenStart
            }

            task = task.copy(
                finalUrl = playlistUrl,
                fileName = FormatUtils.sanitizeFileName(fixedName),
                mimeType = if (outputExt == "mp4") "video/mp4" else "video/mp2t",
                resumable = true,
                status = DownloadStatus.DOWNLOADING,
                hlsTotalSegments = totalSegments,
                hlsCompletedSegments = completedCount.get(),
                downloadedBytes = totalDownloadedBytes.get(),
                segments = snapshotSegments()
            )
            onProgress(task)

            val taskLimiter = SpeedLimiter(task.speedLimitKbps)
            val fatalError = AtomicReference<Throwable?>(null)

            val reporterJob = launch(Dispatchers.IO) {
                var lastBytes = totalDownloadedBytes.get()
                var lastTime = System.nanoTime()
                var ewmaSpeed = 0.0
                while (isActive) {
                    delay(220L)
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
                        segments = snapshotSegments(),
                        status = DownloadStatus.DOWNLOADING
                    )
                    onProgress(task)
                }
            }

            try {
                val jobs = parts.map { part ->
                    async(Dispatchers.IO) {
                        var windowBytes = 0L
                        var windowStart = System.nanoTime()
                        while (isActive && fatalError.get() == null) {
                            val chunkIdx = claimNextChunk(part) ?: break
                            val seg = media.segments[chunkIdx]
                            val outFile = segmentFile(tempDir, seg.index)
                            if (outFile.exists() && outFile.length() > 0L) continue

                            synchronized(partLock) {
                                part.status = SegmentStatus.RECEIVING
                                part.message = "Chunk ${chunkIdx + 1}/$totalSegments"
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
                                windowBytes += data.size.toLong()
                                val dt = (System.nanoTime() - windowStart) / 1_000_000_000.0
                                synchronized(partLock) {
                                    validChunkFlags[chunkIdx] = true
                                    part.bytesInPart += data.size.toLong()
                                    part.completedInPart++
                                    if (dt >= 0.25) {
                                        part.speedBytesPerSec = (windowBytes / dt).toLong()
                                        windowBytes = 0L
                                        windowStart = System.nanoTime()
                                    }
                                    part.status = SegmentStatus.RECEIVING
                                    part.message = "Part #${part.id}: chunk ${chunkIdx + 1}/$totalSegments"
                                }
                                taskLimiter.acquire(data.size)
                                globalSpeedLimiter?.acquire(data.size)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                synchronized(partLock) {
                                    part.status = SegmentStatus.ERROR
                                    part.message = t.message ?: "Error"
                                    part.speedBytesPerSec = 0L
                                }
                                fatalError.compareAndSet(null, t)
                            }
                        }
                        synchronized(partLock) {
                            if (part.status != SegmentStatus.ERROR) {
                                part.status = SegmentStatus.COMPLETED
                                part.message = "Completed"
                                part.speedBytesPerSec = 0L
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
                    segments = snapshotSegments()
                )
                onProgress(failed)
                return@coroutineScope failed
            }

            // Finalize downloaded chunks into a single playable video file.
            task = task.copy(
                status = DownloadStatus.MERGING,
                speedBytesPerSec = 0L,
                hlsCompletedSegments = totalSegments,
                mergeProgress = 0
            )
            onProgress(task)

            val orderedChunks = media.segments.map { seg ->
                val f = segmentFile(tempDir, seg.index)
                if (!f.exists()) throw IOException("Missing HLS segment #${seg.index + 1}")
                f
            }
            val totalChunkBytes = orderedChunks.sumOf { it.length() }
            val firstChunkHead = runCatching {
                val first = orderedChunks.first()
                val buf = ByteArray(minOf(16L, first.length()).toInt())
                if (buf.isNotEmpty()) {
                    first.inputStream().use { it.read(buf) }
                }
                buf
            }.getOrDefault(ByteArray(0))
            val isDetectedMp4 = outputExt == "mp4" || HlsSegmentSanitizer.isMp4BoxStart(firstChunkHead)
            val effectiveExt = if (isDetectedMp4) "mp4" else "ts"

            val estimatedDurationUs = (media.segments.sumOf { it.durationSec } * 1_000_000.0).toLong()
            val desiredBase = FormatUtils.stripVideoExtension(task.fileName)
            val desiredMp4Name = FormatUtils.sanitizeFileName("$desiredBase.mp4")

            var finalName = FormatUtils.sanitizeFileName("$desiredBase.$effectiveExt")
            var finalMime = if (isDetectedMp4) "video/mp4" else "video/mp2t"
            var finalSize = 0L
            var finalExportedUri: String? = null
            var remuxedDirectly = false
            var remuxedLegacy = false

            // Fast path: 1-pass direct chunk -> MP4 remux (skips intermediate .ts concatenation AND
            // writes directly into public Downloads/TurboDM via MediaStore fd on Android 10+).
            if (chunkRemuxer != null && effectiveExt == "ts") {
                task = task.copy(status = DownloadStatus.MERGING, mergeProgress = 0, mergeStage = "Remuxing MP4")
                onProgress(task)
                var lastPct = -1
                val remuxResult = runCatching {
                    chunkRemuxer.invoke(
                        orderedChunks,
                        dir,
                        desiredMp4Name,
                        estimatedDurationUs
                    ) { pct ->
                        val clamped = pct.coerceIn(0, 99)
                        if (clamped != lastPct) {
                            lastPct = clamped
                            task = task.copy(
                                status = DownloadStatus.MERGING,
                                mergeProgress = clamped,
                                mergeStage = "Remuxing MP4"
                            )
                            onProgress(task)
                        }
                    }
                }.getOrNull()

                if (remuxResult != null &&
                    RemuxValidator.isOutputComplete(
                        outputBytes = remuxResult.fileSize,
                        inputBytes = totalChunkBytes
                    )
                ) {
                    remuxedDirectly = true
                    finalName = remuxResult.fileName
                    finalSize = remuxResult.fileSize
                    finalMime = remuxResult.mimeType
                    finalExportedUri = remuxResult.exportedUri
                }
            }

            if (!remuxedDirectly) {
                // Concatenate chunks using a 256 KB buffer (used for fMP4 HLS or rare TS remux fallback).
                // ALWAYS pair filename extension with the real container MIME so Android MediaStore
                // never creates double extensions like `.mp4.ts`!
                task = task.copy(status = DownloadStatus.MERGING, mergeProgress = 0, mergeStage = "Joining chunks")
                onProgress(task)
                val desiredRawName = FormatUtils.sanitizeFileName("$desiredBase.$effectiveExt")
                val outputName = SegmentedDownloadEngine.uniqueFileName(dir, desiredRawName)
                val outputFile = File(dir, outputName)
                val copyBuf = ByteArray(256 * 1024)
                val totalSegCount = orderedChunks.size.coerceAtLeast(1)
                var lastPct = -1
                var lastInitUrl: String? = null
                BufferedOutputStream(FileOutputStream(outputFile), 256 * 1024).use { out ->
                    media.segments.forEachIndexed { idx, seg ->
                        val segInitUrl = seg.initMapUrl ?: media.initMapUrl
                        if (segInitUrl != null && segInitUrl != lastInitUrl) {
                            val initFile = initFilesByUrl[segInitUrl]
                            if (initFile != null && initFile.exists()) {
                                initFile.inputStream().use { input ->
                                    while (true) {
                                        val r = input.read(copyBuf)
                                        if (r <= 0) break
                                        out.write(copyBuf, 0, r)
                                    }
                                }
                            }
                            lastInitUrl = segInitUrl
                        }
                        val f = orderedChunks[idx]
                        f.inputStream().use { input ->
                            while (true) {
                                val r = input.read(copyBuf)
                                if (r <= 0) break
                                out.write(copyBuf, 0, r)
                            }
                        }
                        val pct = (((idx + 1) * 100L) / totalSegCount).toInt().coerceIn(0, 99)
                        if (pct != lastPct) {
                            lastPct = pct
                            task = task.copy(
                                status = DownloadStatus.MERGING,
                                mergeProgress = pct,
                                mergeStage = "Joining chunks"
                            )
                            onProgress(task)
                        }
                    }
                }

                var finalFile = outputFile
                finalName = outputName
                finalMime = if (effectiveExt == "mp4") "video/mp4" else "video/mp2t"

                // Legacy file-based remux fallback (used when only `remuxer` lambda is supplied).
                if (remuxer != null && effectiveExt == "ts") {
                    val mp4CandidateName = SegmentedDownloadEngine.uniqueFileName(dir, desiredMp4Name)
                    val mp4File = File(dir, mp4CandidateName)
                    val ok = runCatching { remuxer.invoke(outputFile, mp4File) }.getOrDefault(false)
                    if (ok && mp4File.exists() &&
                        RemuxValidator.isOutputComplete(
                            outputBytes = mp4File.length(),
                            inputBytes = totalChunkBytes
                        )
                    ) {
                        runCatching { outputFile.delete() }
                        finalFile = mp4File
                        finalName = mp4CandidateName
                        finalMime = "video/mp4"
                        remuxedLegacy = true
                    } else {
                        runCatching { mp4File.delete() }
                    }
                }
                finalSize = finalFile.length()
            }

            // HARD DATA-LOSS GUARD: never delete downloaded .chunk files if the final output is
            // unexpectedly smaller than the downloaded chunks (e.g., 1.35 MB out of 3 GB!).
            val outputSafeToClean = if (remuxedDirectly || remuxedLegacy) {
                RemuxValidator.isOutputComplete(outputBytes = finalSize, inputBytes = totalChunkBytes)
            } else {
                finalSize >= totalChunkBytes && finalSize > 0L
            }
            if (!outputSafeToClean) {
                throw IOException(
                    "Finalized file ($finalSize bytes) was incomplete compared to downloaded chunks ($totalChunkBytes bytes); kept temporary chunks safe."
                )
            }

            // Clean up temp chunk directory only AFTER output completeness is verified.
            tempDir.deleteRecursively()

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
                exportedUri = finalExportedUri,
                mergeProgress = 100,
                segments = snapshotSegments().map {
                    it.copy(
                        status = SegmentStatus.COMPLETED,
                        statusMessage = "Merged",
                        speedBytesPerSec = 0L,
                        progressOverride = 1f
                    )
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
        val rangeHeader = if (segment.byteRangeStart != null && segment.byteRangeEnd != null) {
            "bytes=${segment.byteRangeStart}-${segment.byteRangeEnd}"
        } else {
            null
        }
        for (attempt in 1..4) {
            try {
                val raw = fetchBytes(segment.url, headers, rangeHeader)
                val key = segment.key
                val payload = if (key != null && key.method == "AES-128" && !key.uri.isNullOrBlank()) {
                    val keyBytes = keyCache.getOrPut(key.uri) {
                        fetchBytes(key.uri, headers)
                    }
                    HlsParser.decryptAes128(raw, keyBytes, key.ivHex, segment.sequenceNumber)
                } else {
                    raw
                }
                if (HlsSegmentSanitizer.isNonMediaErrorBody(payload)) {
                    throw IOException("Server returned non-media response for HLS segment #${segment.index + 1}")
                }
                return HlsSegmentSanitizer.stripNonTsPrefix(payload)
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

    private fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String? = null
    ): ByteArray {
        val req = buildRequest(url, headers, rangeHeader)
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful && res.code != 206) {
                throw IOException("HTTP ${res.code} downloading segment")
            }
            return res.body?.bytes() ?: throw IOException("Empty segment response")
        }
    }

    private fun buildRequest(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String? = null
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                builder.header(k, v)
            }
        }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        return builder.build()
    }

    private fun segmentFile(tempDir: File, index: Int): File =
        File(tempDir, String.format("seg_%06d.chunk", index))

    companion object {
        fun isValidExistingChunk(file: File): Boolean {
            if (!file.exists()) return false
            val len = file.length()
            if (len <= 0L) return false
            // Large chunks (> 64 KB) are skipped fast without reading disk; small chunks get checked
            // for leftover HTML/JSON/#EXTM3U error pages from earlier downloads.
            if (len > 64L * 1024L) return true
            return runCatching {
                val sampleSize = minOf(len, 256L).toInt()
                val head = ByteArray(sampleSize)
                file.inputStream().use { input ->
                    var off = 0
                    while (off < sampleSize) {
                        val n = input.read(head, off, sampleSize - off)
                        if (n <= 0) break
                        off += n
                    }
                    !HlsSegmentSanitizer.isNonMediaErrorBody(if (off == sampleSize) head else head.copyOf(off))
                }
            }.getOrDefault(false)
        }
    }
}
