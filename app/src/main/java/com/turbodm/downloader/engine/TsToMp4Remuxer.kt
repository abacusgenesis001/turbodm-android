package com.turbodm.downloader.engine

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Pure Kotlin timestamp normalizer for MPEG-TS -> MP4 remuxing:
 *
 * - Keeps a **shared** initial timestamp baseline across all tracks so legitimate initial A/V
 *   offsets (e.g. audio starting 40ms before/after video) are preserved.
 * - Preserves **video B-frame PTS reordering** (small backward steps inside a GOP, <= 2s)
 *   instead of treating them as timeline resets! (Previously, shifting `trackOffsetUs` on every
 *   B-frame steadily pushed video into slow-motion stuttering while audio played at normal speed.)
 * - Detects genuine `#EXT-X-DISCONTINUITY` resets (large backward jump > 2s or forward jump > 10s)
 *   and shifts all tracks into a **shared** new epoch so A/V stay locked together across splices.
 * - Clamps tiny single-sample backward jitter on audio tracks (<= 2s) to `lastAudioPts + 1us`
 *   without accumulating permanent drift, keeping Android's `MPEG4Writer` happy.
 */
class TimestampNormalizer(
    private val discontinuityBackThresholdUs: Long = 2_000_000L,
    private val discontinuityForwardThresholdUs: Long = 10_000_000L
) {
    private class TrackState(val isVideo: Boolean) {
        var epoch: Int = 0
        var lastRawPtsUs: Long? = null
        var lastOutPtsUs: Long? = null
    }

    private val trackStates = mutableMapOf<Int, TrackState>()
    private val epochOffsets = mutableListOf<Long>()
    private var basePtsUs: Long? = null
    private var maxGlobalOutPtsUs: Long = 0L

    fun initializeBasePts(minFirstPtsUs: Long) {
        if (basePtsUs == null) {
            basePtsUs = minFirstPtsUs.coerceAtLeast(0L)
            if (epochOffsets.isEmpty()) epochOffsets.add(0L)
        }
    }

    fun registerTrack(trackId: Int, isVideo: Boolean) {
        trackStates.putIfAbsent(trackId, TrackState(isVideo))
    }

    fun mapTimestampUs(trackId: Int, rawPtsUs: Long, isVideo: Boolean): Long {
        val safeRaw = rawPtsUs.coerceAtLeast(0L)
        val base = basePtsUs ?: safeRaw.also {
            basePtsUs = it
            if (epochOffsets.isEmpty()) epochOffsets.add(0L)
        }
        val state = trackStates.getOrPut(trackId) { TrackState(isVideo) }

        val prevRaw = state.lastRawPtsUs
        if (prevRaw != null) {
            val deltaRaw = safeRaw - prevRaw
            val isDiscontinuity =
                deltaRaw < -discontinuityBackThresholdUs || deltaRaw > discontinuityForwardThresholdUs
            if (isDiscontinuity) {
                val nextEpoch = state.epoch + 1
                if (nextEpoch >= epochOffsets.size) {
                    val stepUs = if (state.isVideo) 33_333L else 21_333L
                    val anchorOut = maxGlobalOutPtsUs + stepUs
                    val newOffset = anchorOut - (safeRaw - base)
                    epochOffsets.add(newOffset)
                }
                state.epoch = nextEpoch
            }
        }
        state.lastRawPtsUs = safeRaw

        val epochOffset = epochOffsets.getOrElse(state.epoch) { epochOffsets.lastOrNull() ?: 0L }
        var outPts = (safeRaw - base) + epochOffset
        if (outPts < 0L) outPts = 0L

        if (!state.isVideo) {
            // Audio (AAC/MP3) has no B-frames; MPEG4Writer rejects strictly decreasing audio PTS.
            // Clamp only this single sample locally — NEVER accumulate a permanent drift offset.
            val prevAudioOut = state.lastOutPtsUs
            if (prevAudioOut != null && outPts <= prevAudioOut) {
                outPts = prevAudioOut + 1L
            }
        }

        state.lastOutPtsUs = outPts
        if (outPts > maxGlobalOutPtsUs) maxGlobalOutPtsUs = outPts
        return outPts
    }
}

/**
 * Pure Kotlin read-only virtual stream presenting an ordered list of HLS `.chunk` files as one
 * contiguous seekable byte range with a sliding read-ahead cache, eliminating hundreds of
 * thousands of unbuffered `seek` + `read` syscalls when Android's `MediaExtractor` reads small
 * MPEG-TS packets.
 */
class ConcatenatedFileReader(
    files: List<File>,
    readAheadBytes: Int = DEFAULT_READ_AHEAD_BYTES
) : Closeable {

    private val validFiles: List<File> = files.filter { it.exists() && it.length() > 0L }
    private val prefixSums: LongArray
    val totalSize: Long

    private val cache = ByteArray(readAheadBytes.coerceAtLeast(4096))
    private var cacheStart: Long = -1L
    private var cacheLen: Int = 0

    private var openIndex: Int = -1
    private var openRaf: RandomAccessFile? = null

    init {
        prefixSums = LongArray(validFiles.size + 1)
        var acc = 0L
        for (i in validFiles.indices) {
            prefixSums[i] = acc
            acc += validFiles[i].length()
        }
        prefixSums[validFiles.size] = acc
        totalSize = acc
    }

    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        if (position < 0L || position >= totalSize) return -1

        val clamped = minOf(size.toLong(), totalSize - position).toInt()
        // Large reads (>= cache size) bypass cache to avoid redundant double-copying.
        if (clamped >= cache.size) {
            return readRawAt(position, buffer, offset, clamped)
        }

        var curPos = position
        var dstOffset = offset
        var remaining = clamped
        var totalRead = 0

        while (remaining > 0) {
            val cacheEnd = cacheStart + cacheLen
            if (cacheStart >= 0L && curPos >= cacheStart && curPos < cacheEnd) {
                val srcOff = (curPos - cacheStart).toInt()
                val avail = (cacheEnd - curPos).toInt().coerceAtMost(remaining)
                System.arraycopy(cache, srcOff, buffer, dstOffset, avail)
                curPos += avail
                dstOffset += avail
                remaining -= avail
                totalRead += avail
            } else {
                val filled = readRawAt(curPos, cache, 0, cache.size)
                if (filled <= 0) break
                cacheStart = curPos
                cacheLen = filled
            }
        }

        return if (totalRead == 0) -1 else totalRead
    }

    private fun readRawAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        var curPos = position
        var remaining = minOf(size.toLong(), totalSize - position).toInt()
        var dstOffset = offset
        var totalRead = 0

        var fileIdx = findFileIndex(curPos)
        while (remaining > 0 && fileIdx < validFiles.size) {
            val fileStart = prefixSums[fileIdx]
            val fileEnd = prefixSums[fileIdx + 1]
            val localPos = curPos - fileStart
            val available = minOf(fileEnd - curPos, remaining.toLong()).toInt()
            val raf = ensureOpen(fileIdx)
            raf.seek(localPos)
            val n = raf.read(buffer, dstOffset, available)
            if (n <= 0) break
            totalRead += n
            dstOffset += n
            curPos += n
            remaining -= n
            if (curPos >= fileEnd) fileIdx++
        }

        return if (totalRead == 0) -1 else totalRead
    }

    private fun findFileIndex(position: Long): Int {
        var lo = 0
        var hi = validFiles.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (position < prefixSums[mid]) {
                hi = mid - 1
            } else if (position >= prefixSums[mid + 1]) {
                lo = mid + 1
            } else {
                return mid
            }
        }
        return lo.coerceIn(0, (validFiles.size - 1).coerceAtLeast(0))
    }

    private fun ensureOpen(index: Int): RandomAccessFile {
        if (openIndex == index && openRaf != null) return openRaf!!
        runCatching { openRaf?.close() }
        val raf = RandomAccessFile(validFiles[index], "r")
        openRaf = raf
        openIndex = index
        return raf
    }

    @Synchronized
    override fun close() {
        runCatching { openRaf?.close() }
        openRaf = null
        openIndex = -1
        cacheStart = -1L
        cacheLen = 0
    }

    companion object {
        const val DEFAULT_READ_AHEAD_BYTES = 1024 * 1024 // 1 MB
    }
}

private class ChunkedMediaDataSource(
    private val reader: ConcatenatedFileReader
) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        reader.readAt(position, buffer, offset, size)

    override fun getSize(): Long = reader.totalSize

    override fun close() = reader.close()
}

/**
 * Pure Kotlin completeness guard preventing truncated remuxes (e.g., `MediaExtractor` stopping
 * early at 12 seconds / 1.35 MB on a 3 GB HLS stream) from being accepted and causing chunk deletion.
 */
object RemuxValidator {
    const val MIN_OUTPUT_BYTES = 1024L
    const val MIN_SIZE_RATIO_PERCENT = 75L // MPEG-TS container overhead is normally 5-18%
    const val MIN_DURATION_RATIO_PERCENT = 90L

    fun isOutputComplete(
        outputBytes: Long,
        inputBytes: Long,
        outputDurationUs: Long = 0L,
        expectedDurationUs: Long = 0L
    ): Boolean {
        if (outputBytes <= MIN_OUTPUT_BYTES) return false
        if (inputBytes > 0L && outputBytes * 100L < inputBytes * MIN_SIZE_RATIO_PERCENT) {
            return false
        }
        if (expectedDurationUs > 0L && outputDurationUs > 0L &&
            outputDurationUs * 100L < expectedDurationUs * MIN_DURATION_RATIO_PERCENT
        ) {
            return false
        }
        return true
    }
}

enum class RemuxOutcome {
    OK,
    TRUNCATED,
    FAILED
}

/**
 * Losslessly remuxes downloaded MPEG-TS (.ts) videos into standard seek-indexed MP4 (.mp4)
 * containers using Android's built-in MediaExtractor + MediaMuxer (no re-encoding, zero FFmpeg bloat).
 *
 * Key properties:
 * - Preserves video B-frame PTS ordering (no slow-motion stuttering or A/V drift!)
 * - Preserves initial A/V offset and handles HLS `#EXT-X-DISCONTINUITY` via shared epochs
 * - Supports reading directly from HLS `.chunk` files via [MediaDataSource] and writing directly
 *   to a `MediaStore` [FileDescriptor] to eliminate redundant multi-gigabyte disk copies.
 * - Strictly validates output duration and size so a truncated remux never deletes source chunks.
 */
object TsToMp4Remuxer {

    private const val MIN_BUFFER_SIZE = 1024 * 1024 // 1 MB
    private const val MAX_BUFFER_SIZE = 4 * 1024 * 1024 // 4 MB
    private const val MAX_INITIAL_PEEK_SAMPLES = 64
    private const val PROGRESS_INTERVAL_MS = 200L

    private data class PendingSample(
        val srcTrack: Int,
        val rawPtsUs: Long,
        val flags: Int,
        val data: ByteArray
    )

    fun remux(
        inputFile: File,
        outputMp4: File,
        estimatedDurationUs: Long = 0L,
        onProgress: ((Int) -> Unit)? = null
    ): Boolean {
        val inputSize = inputFile.length()
        if (!inputFile.exists() || inputSize == 0L) return false
        if (outputMp4.exists()) outputMp4.delete()
        return remuxInternal(
            configureExtractor = { it.setDataSource(inputFile.absolutePath) },
            createMuxer = { MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) },
            inputBytes = inputSize,
            estimatedDurationUs = estimatedDurationUs,
            onProgress = onProgress,
            onFailure = { runCatching { outputMp4.delete() } },
            outputSizeProvider = { if (outputMp4.exists()) outputMp4.length() else 0L }
        ) == RemuxOutcome.OK
    }

    fun remuxChunks(
        chunkFiles: List<File>,
        outputMp4: File,
        estimatedDurationUs: Long = 0L,
        onProgress: ((Int) -> Unit)? = null
    ): Boolean {
        val reader = ConcatenatedFileReader(chunkFiles)
        val inputSize = reader.totalSize
        if (inputSize == 0L) {
            reader.close()
            return false
        }
        if (outputMp4.exists()) outputMp4.delete()
        val dataSource = ChunkedMediaDataSource(reader)
        return try {
            remuxInternal(
                configureExtractor = { it.setDataSource(dataSource) },
                createMuxer = { MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) },
                inputBytes = inputSize,
                estimatedDurationUs = estimatedDurationUs,
                onProgress = onProgress,
                onFailure = { runCatching { outputMp4.delete() } },
                outputSizeProvider = { if (outputMp4.exists()) outputMp4.length() else 0L }
            ) == RemuxOutcome.OK
        } finally {
            runCatching { dataSource.close() }
        }
    }

    fun remuxChunksToFd(
        chunkFiles: List<File>,
        outputFd: FileDescriptor,
        estimatedDurationUs: Long = 0L,
        onProgress: ((Int) -> Unit)? = null
    ): RemuxOutcome {
        val reader = ConcatenatedFileReader(chunkFiles)
        val inputSize = reader.totalSize
        if (inputSize == 0L) {
            reader.close()
            return RemuxOutcome.FAILED
        }
        val dataSource = ChunkedMediaDataSource(reader)
        return try {
            remuxInternal(
                configureExtractor = { it.setDataSource(dataSource) },
                createMuxer = { MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) },
                inputBytes = inputSize,
                estimatedDurationUs = estimatedDurationUs,
                onProgress = onProgress,
                onFailure = {},
                outputSizeProvider = {
                    runCatching { android.system.Os.fstat(outputFd).st_size }.getOrDefault(-1L)
                }
            )
        } finally {
            runCatching { dataSource.close() }
        }
    }

    private fun remuxInternal(
        configureExtractor: (MediaExtractor) -> Unit,
        createMuxer: () -> MediaMuxer,
        inputBytes: Long,
        estimatedDurationUs: Long,
        onProgress: ((Int) -> Unit)?,
        onFailure: () -> Unit,
        outputSizeProvider: () -> Long
    ): RemuxOutcome {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            configureExtractor(extractor)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return RemuxOutcome.FAILED

            val selectedTracks = mutableListOf<Pair<Int, MediaFormat>>()
            var maxBufSize = MIN_BUFFER_SIZE
            var detectedDurationUs = estimatedDurationUs

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufSize) maxBufSize = size
                    }
                    if (detectedDurationUs <= 0L && format.containsKey(MediaFormat.KEY_DURATION)) {
                        val dur = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                        if (dur > detectedDurationUs) detectedDurationUs = dur
                    }
                    selectedTracks.add(i to format)
                }
            }

            if (selectedTracks.isEmpty()) return RemuxOutcome.FAILED
            val hasVideo = selectedTracks.any {
                it.second.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            }
            if (!hasVideo) return RemuxOutcome.FAILED

            val activeMuxer = createMuxer()
            muxer = activeMuxer

            val trackMap = mutableMapOf<Int, Int>()
            val isVideoTrack = mutableMapOf<Int, Boolean>()
            val normalizer = TimestampNormalizer()

            for ((srcIdx, format) in selectedTracks) {
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val isVideo = mime.startsWith("video/")
                if (isVideo && format.containsKey(MediaFormat.KEY_ROTATION)) {
                    runCatching { activeMuxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION)) }
                }
                val dstIdx = activeMuxer.addTrack(format)
                trackMap[srcIdx] = dstIdx
                isVideoTrack[srcIdx] = isVideo
                normalizer.registerTrack(srcIdx, isVideo)
                extractor.selectTrack(srcIdx)
            }

            activeMuxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocateDirect(maxBufSize.coerceAtMost(MAX_BUFFER_SIZE))
            val info = MediaCodec.BufferInfo()
            var writtenSamples = 0L
            var maxWrittenPtsUs = 0L
            var seenFirstVideoKeyframe = false
            var skippedNonSyncVideoFrames = 0

            // Buffer the opening handful of samples until every selected track has appeared once,
            // so shared basePtsUs preserves any legitimate initial A/V offset without seeking.
            val pending = mutableListOf<PendingSample>()
            val seenTracks = mutableSetOf<Int>()
            while (seenTracks.size < selectedTracks.size && pending.size < MAX_INITIAL_PEEK_SAMPLES) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val srcTrack = extractor.sampleTrackIndex
                if (srcTrack !in trackMap) {
                    extractor.advance()
                    continue
                }
                val isVideo = isVideoTrack[srcTrack] == true
                val flags = extractor.sampleFlags
                if (isVideo && !seenFirstVideoKeyframe) {
                    if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0 && skippedNonSyncVideoFrames < 120) {
                        skippedNonSyncVideoFrames++
                        extractor.advance()
                        continue
                    }
                    seenFirstVideoKeyframe = true
                }
                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                val copy = ByteArray(sampleSize)
                buffer.position(0)
                buffer.get(copy, 0, sampleSize)
                pending.add(PendingSample(srcTrack, rawPts, flags, copy))
                seenTracks.add(srcTrack)
                extractor.advance()
            }

            if (pending.isNotEmpty()) {
                val minFirstPts = pending.minOf { it.rawPtsUs }
                normalizer.initializeBasePts(minFirstPts)
                for (sample in pending) {
                    val dstTrack = trackMap[sample.srcTrack] ?: continue
                    val isVideo = isVideoTrack[sample.srcTrack] == true
                    val ptsUs = normalizer.mapTimestampUs(sample.srcTrack, sample.rawPtsUs, isVideo)
                    if (ptsUs > maxWrittenPtsUs) maxWrittenPtsUs = ptsUs
                    val codecFlags = mapFlags(sample.flags)
                    info.set(0, sample.data.size, ptsUs, codecFlags)
                    activeMuxer.writeSampleData(dstTrack, ByteBuffer.wrap(sample.data), info)
                    writtenSamples++
                }
                pending.clear()
            }

            var lastProgressEmitMs = System.currentTimeMillis()
            var lastReportedPct = -1

            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }

                val isVideo = isVideoTrack[srcTrack] == true
                val flags = extractor.sampleFlags
                if (isVideo && !seenFirstVideoKeyframe) {
                    if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0 && skippedNonSyncVideoFrames < 120) {
                        skippedNonSyncVideoFrames++
                        extractor.advance()
                        continue
                    }
                    seenFirstVideoKeyframe = true
                }

                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                val ptsUs = normalizer.mapTimestampUs(srcTrack, rawPts, isVideo)
                if (ptsUs > maxWrittenPtsUs) maxWrittenPtsUs = ptsUs
                val codecFlags = mapFlags(flags)

                info.set(0, sampleSize, ptsUs, codecFlags)
                activeMuxer.writeSampleData(dstTrack, buffer, info)
                writtenSamples++

                if (onProgress != null && detectedDurationUs > 0L && (writtenSamples and 127L) == 0L) {
                    val now = System.currentTimeMillis()
                    if (now - lastProgressEmitMs >= PROGRESS_INTERVAL_MS) {
                        lastProgressEmitMs = now
                        val pct = ((ptsUs * 100L) / detectedDurationUs).toInt().coerceIn(0, 99)
                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            onProgress(pct)
                        }
                    }
                }

                extractor.advance()
            }

            if (writtenSamples == 0L) {
                onFailure()
                return RemuxOutcome.FAILED
            }

            // Check duration BEFORE stopping/accepting so an early MediaExtractor EOF (e.g. 12s
            // out of 2.5h) is rejected immediately without wasting time finalizing a broken MP4.
            if (estimatedDurationUs > 0L &&
                maxWrittenPtsUs * 100L < estimatedDurationUs * RemuxValidator.MIN_DURATION_RATIO_PERCENT
            ) {
                onFailure()
                return RemuxOutcome.TRUNCATED
            }

            onProgress?.invoke(99)
            activeMuxer.stop()
            muxerStarted = false
            activeMuxer.release()
            muxer = null

            val outBytes = outputSizeProvider()
            val complete = if (outBytes >= 0L) {
                RemuxValidator.isOutputComplete(
                    outputBytes = outBytes,
                    inputBytes = inputBytes,
                    outputDurationUs = maxWrittenPtsUs,
                    expectedDurationUs = estimatedDurationUs
                )
            } else {
                // If fstat isn't available on a quirky fd, caller MUST verify final MediaStore size.
                true
            }
            if (!complete) {
                onFailure()
                RemuxOutcome.TRUNCATED
            } else {
                RemuxOutcome.OK
            }
        } catch (_: Throwable) {
            onFailure()
            RemuxOutcome.FAILED
        } finally {
            runCatching { extractor.release() }
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }

    private fun mapFlags(extractorFlags: Int): Int {
        var codecFlags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }
}

