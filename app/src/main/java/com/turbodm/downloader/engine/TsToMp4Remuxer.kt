package com.turbodm.downloader.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Losslessly remuxes downloaded MPEG-TS (.ts) videos into standard seek-indexed MP4 (.mp4)
 * containers using Android's built-in MediaExtractor + MediaMuxer (no re-encoding, zero FFmpeg bloat).
 *
 * Fixes the classic Android HLS playback bug where forwarding +5s / +10s jumps back to 0:00
 * due to missing MP4 moov/stss seek tables or non-monotonic PTS timestamps across HLS chunks.
 */
object TsToMp4Remuxer {

    private const val MIN_BUFFER_SIZE = 512 * 1024 // 512 KB

    fun remux(inputFile: File, outputMp4: File): Boolean {
        if (!inputFile.exists() || inputFile.length() == 0L) return false

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            extractor.setDataSource(inputFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            // Collect compatible video/audio tracks (H.264, HEVC, AAC, etc.).
            val selectedTracks = mutableListOf<Pair<Int, MediaFormat>>()
            var maxBufSize = MIN_BUFFER_SIZE
            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufSize) maxBufSize = size
                    }
                    selectedTracks.add(i to format)
                }
            }

            if (selectedTracks.isEmpty()) return false
            val hasVideo = selectedTracks.any { it.second.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            if (!hasVideo) return false

            if (outputMp4.exists()) outputMp4.delete()
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = mutableMapOf<Int, Int>() // extractorTrackIdx -> muxerTrackIdx
            val firstPtsUs = mutableMapOf<Int, Long>()
            val lastOutPtsUs = mutableMapOf<Int, Long>()
            val trackOffsetUs = mutableMapOf<Int, Long>()
            val isVideoTrack = mutableMapOf<Int, Boolean>()

            for ((srcIdx, format) in selectedTracks) {
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val dstIdx = muxer.addTrack(format)
                trackMap[srcIdx] = dstIdx
                isVideoTrack[srcIdx] = mime.startsWith("video/")
                extractor.selectTrack(srcIdx)
            }

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(maxBufSize.coerceAtMost(4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            var writtenSamples = 0L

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

                val rawPts = extractor.sampleTime.coerceAtLeast(0L)

                // Normalize timestamps per track to start near 0 and stay strictly monotonic
                // even across HLS #EXT-X-DISCONTINUITY timestamp resets.
                val basePts = firstPtsUs.getOrPut(srcTrack) { rawPts }
                var offset = trackOffsetUs.getOrDefault(srcTrack, 0L)
                var candidatePts = (rawPts - basePts) + offset

                val prevPts = lastOutPtsUs[srcTrack]
                if (prevPts != null && candidatePts <= prevPts) {
                    // Backward jump or discontinuity detected: shift forward smoothly.
                    val stepUs = if (isVideoTrack[srcTrack] == true) 33_333L else 21_333L
                    val adjustment = (prevPts + stepUs) - candidatePts
                    offset += adjustment
                    trackOffsetUs[srcTrack] = offset
                    candidatePts = prevPts + stepUs
                }
                lastOutPtsUs[srcTrack] = candidatePts

                val flags = extractor.sampleFlags
                var codecFlags = 0
                if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                if ((flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                }

                info.set(0, sampleSize, candidatePts, codecFlags)
                muxer.writeSampleData(dstTrack, buffer, info)
                writtenSamples++
                extractor.advance()
            }

            if (writtenSamples == 0L) {
                return false
            }

            muxer.stop()
            muxerStarted = false
            muxer.release()
            muxer = null

            outputMp4.exists() && outputMp4.length() > 1024L
        } catch (_: Throwable) {
            runCatching { outputMp4.delete() }
            false
        } finally {
            runCatching { extractor.release() }
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }
}
