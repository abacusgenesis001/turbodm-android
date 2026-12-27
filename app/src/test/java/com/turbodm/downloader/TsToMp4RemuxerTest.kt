package com.turbodm.downloader

import com.turbodm.downloader.engine.ConcatenatedFileReader
import com.turbodm.downloader.engine.TimestampNormalizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TsToMp4RemuxerTest {

    @Test
    fun timestampNormalizer_preservesBFrameOrderWithoutSlowMotionDrift() {
        val normalizer = TimestampNormalizer()
        val videoTrack = 0
        val audioTrack = 1
        normalizer.registerTrack(videoTrack, isVideo = true)
        normalizer.registerTrack(audioTrack, isVideo = false)

        // Typical 30fps MPEG-TS decode order with B-frames (frameStep = 33_333 us):
        // GOP base: I(0), P(+4), B(+1), B(+2), B(+3)
        val step = 33_333L
        val gopPattern = longArrayOf(0L, 4L, 1L, 2L, 3L)
        val startPts = 10_000_000L
        normalizer.initializeBasePts(startPts)

        val videoOut = mutableListOf<Long>()
        val audioOut = mutableListOf<Long>()

        // Simulate 10 GOPs (~1.67 seconds) of B-frame video + monotonic AAC audio.
        for (gop in 0 until 10) {
            val gopBase = startPts + gop * 5L * step
            for (idx in gopPattern) {
                val raw = gopBase + idx * step
                videoOut.add(normalizer.mapTimestampUs(videoTrack, raw, isVideo = true))
            }
        }
        // Final audio sample lands at the same 1.67s wall-clock end.
        for (i in 0 until 80) {
            audioOut.add(normalizer.mapTimestampUs(audioTrack, startPts + i * 21_333L, isVideo = false))
        }

        // Video B-frame pattern must stay exact relative to startPts (zero cumulative drift!).
        assertEquals(0L, videoOut[0])
        assertEquals(4L * step, videoOut[1]) // P frame ahead
        assertEquals(1L * step, videoOut[2]) // B frame back in display order (NOT pushed forward!)
        assertEquals(2L * step, videoOut[3])
        assertEquals(3L * step, videoOut[4])

        // Last GOP's highest video frame must match ~1.63s (49 * step), NOT 3+ seconds!
        val maxVideoPts = videoOut.maxOrNull()!!
        assertEquals(49L * step, maxVideoPts)
        val maxAudioPts = audioOut.last()
        assertTrue("Video ($maxVideoPts) and audio ($maxAudioPts) must stay locked", kotlin.math.abs(maxVideoPts - maxAudioPts) < 100_000L)
    }

    @Test
    fun timestampNormalizer_preservesInitialAudioVideoOffset() {
        val normalizer = TimestampNormalizer()
        val videoTrack = 0
        val audioTrack = 1
        normalizer.registerTrack(videoTrack, isVideo = true)
        normalizer.registerTrack(audioTrack, isVideo = false)

        // Audio starts 60ms earlier than video in original MPEG-TS.
        normalizer.initializeBasePts(1_340_000L)
        val v0 = normalizer.mapTimestampUs(videoTrack, 1_400_000L, isVideo = true)
        val a0 = normalizer.mapTimestampUs(audioTrack, 1_340_000L, isVideo = false)

        assertEquals(60_000L, v0)
        assertEquals(0L, a0)
    }

    @Test
    fun timestampNormalizer_handlesDiscontinuityWithSharedEpochAcrossTracks() {
        val normalizer = TimestampNormalizer()
        val videoTrack = 0
        val audioTrack = 1
        normalizer.registerTrack(videoTrack, isVideo = true)
        normalizer.registerTrack(audioTrack, isVideo = false)
        normalizer.initializeBasePts(0L)

        // Epoch 0 runs smoothly from 0s up to 120s (normal step < 10s forward threshold).
        for (t in 0L..120_000_000L step 5_000_000L) {
            normalizer.mapTimestampUs(videoTrack, t, isVideo = true)
            if (t < 120_000_000L) {
                normalizer.mapTimestampUs(audioTrack, t, isVideo = false)
            }
        }
        val aEnd0 = normalizer.mapTimestampUs(audioTrack, 119_980_000L, isVideo = false)
        assertEquals(119_980_000L, aEnd0)

        // #EXT-X-DISCONTINUITY resets raw timestamps back near 0.
        // Video arrives first at 0.033s; audio still ends Epoch 0 at 120.000s, then enters Epoch 1 at 0.000s.
        val vStart1 = normalizer.mapTimestampUs(videoTrack, 33_333L, isVideo = true)
        val aTail0 = normalizer.mapTimestampUs(audioTrack, 120_000_000L, isVideo = false)
        val aStart1 = normalizer.mapTimestampUs(audioTrack, 0L, isVideo = false)

        // Video continues right after 120s; audio stays locked right beside video in Epoch 1.
        assertEquals(120_033_333L, vStart1)
        assertEquals(120_000_000L, aTail0)
        assertEquals(120_000_001L, aStart1) // Clamped 1us past aTail0 without shifting Epoch 1 offset!

        // Subsequent Epoch 1 audio & video samples remain in exact lockstep.
        val vNext = normalizer.mapTimestampUs(videoTrack, 1_033_333L, isVideo = true)
        val aNext = normalizer.mapTimestampUs(audioTrack, 1_000_000L, isVideo = false)
        assertEquals(121_033_333L, vNext)
        assertEquals(121_000_000L, aNext)
    }

    @Test
    fun timestampNormalizer_clampsAudioJitterWithoutAccumulatingDrift() {
        val normalizer = TimestampNormalizer()
        val audioTrack = 1
        normalizer.registerTrack(audioTrack, isVideo = false)
        normalizer.initializeBasePts(0L)

        assertEquals(0L, normalizer.mapTimestampUs(audioTrack, 0L, isVideo = false))
        assertEquals(21_333L, normalizer.mapTimestampUs(audioTrack, 21_333L, isVideo = false))
        // Tiny backward glitch (20_000 < 21_333) clamped locally to 21_334.
        assertEquals(21_334L, normalizer.mapTimestampUs(audioTrack, 20_000L, isVideo = false))
        // Next normal sample stays right at 42_666 (zero permanent drift!).
        assertEquals(42_666L, normalizer.mapTimestampUs(audioTrack, 42_666L, isVideo = false))
    }

    @Test
    fun concatenatedFileReader_readsAcrossChunksSeeksAndHandlesEof() {
        val dir = Files.createTempDirectory("turbodm_concat_test").toFile()
        try {
            val f1 = File(dir, "seg_000000.chunk").apply { writeBytes("ABCDE".toByteArray()) }
            val empty = File(dir, "seg_empty.chunk").apply { writeBytes(ByteArray(0)) }
            val missing = File(dir, "seg_missing.chunk")
            val f2 = File(dir, "seg_000001.chunk").apply { writeBytes("FGHI".toByteArray()) }
            val f3 = File(dir, "seg_000002.chunk").apply { writeBytes("JKLMNO".toByteArray()) }

            ConcatenatedFileReader(listOf(f1, empty, missing, f2, f3)).use { reader ->
                assertEquals(15L, reader.totalSize)

                val all = ByteArray(20)
                val readAll = reader.readAt(0L, all, 0, all.size)
                assertEquals(15, readAll)
                assertEquals("ABCDEFGHIJKLMNO", String(all, 0, readAll))

                // Read spanning boundary of f1 -> f2 -> f3
                val span = ByteArray(8)
                val readSpan = reader.readAt(3L, span, 0, span.size)
                assertEquals(8, readSpan)
                assertEquals("DEFGHIJK", String(span, 0, readSpan))

                // Random backward seek back into f1
                val back = ByteArray(3)
                assertEquals(3, reader.readAt(1L, back, 0, 3))
                assertArrayEquals("BCD".toByteArray(), back)

                // Exact EOF and past EOF return -1
                assertEquals(-1, reader.readAt(15L, back, 0, 3))
                assertEquals(-1, reader.readAt(99L, back, 0, 3))

                // Zero-size read returns 0
                assertEquals(0, reader.readAt(0L, back, 0, 0))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun concatenatedFileReader_servesSmallSequentialReadsAndLargeBypassReadsFromCache() {
        val dir = Files.createTempDirectory("turbodm_cache_test").toFile()
        try {
            val expected = ByteArray(10_000) { idx -> (idx * 31 + 7).toByte() }
            val chunk1 = File(dir, "seg_0.chunk").apply { writeBytes(expected.copyOfRange(0, 3_333)) }
            val chunk2 = File(dir, "seg_1.chunk").apply { writeBytes(expected.copyOfRange(3_333, 7_111)) }
            val chunk3 = File(dir, "seg_2.chunk").apply { writeBytes(expected.copyOfRange(7_111, 10_000)) }

            ConcatenatedFileReader(listOf(chunk1, chunk2, chunk3), readAheadBytes = 4096).use { reader ->
                assertEquals(10_000L, reader.totalSize)

                // Simulate MediaExtractor reading 188-byte MPEG-TS packets sequentially.
                val reconstructed = ByteArray(10_000)
                val packet = ByteArray(188)
                var pos = 0
                while (pos < expected.size) {
                    val n = reader.readAt(pos.toLong(), packet, 0, packet.size)
                    assertTrue(n > 0)
                    System.arraycopy(packet, 0, reconstructed, pos, n)
                    pos += n
                }
                assertArrayEquals(expected, reconstructed)

                // Backward seek inside current cache window
                val small = ByteArray(256)
                assertEquals(256, reader.readAt(9_200L, small, 0, 256))
                assertArrayEquals(expected.copyOfRange(9_200, 9_456), small)

                // Large read exceeding readAheadBytes (bypasses cache)
                val big = ByteArray(6_000)
                assertEquals(6_000, reader.readAt(1_500L, big, 0, 6_000))
                assertArrayEquals(expected.copyOfRange(1_500, 7_500), big)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun remuxValidator_rejectsTruncatedSizeAndDurationAndAcceptsCompleteOutputs() {
        val threeGb = 3_000_000_000L
        val twoPointFiveHoursUs = 9_000_000_000L

        // Exact reported bug: 1.35 MB / 12 seconds out of 3 GB / 2.5 hours MUST be rejected!
        org.junit.Assert.assertFalse(
            com.turbodm.downloader.engine.RemuxValidator.isOutputComplete(
                outputBytes = 1_350_000L,
                inputBytes = threeGb,
                outputDurationUs = 12_000_000L,
                expectedDurationUs = twoPointFiveHoursUs
            )
        )
        // Truncated by size even if duration unknown
        org.junit.Assert.assertFalse(
            com.turbodm.downloader.engine.RemuxValidator.isOutputComplete(
                outputBytes = 1_500_000_000L,
                inputBytes = threeGb
            )
        )
        // Truncated by duration even if size looks plausible
        org.junit.Assert.assertFalse(
            com.turbodm.downloader.engine.RemuxValidator.isOutputComplete(
                outputBytes = 2_700_000_000L,
                inputBytes = threeGb,
                outputDurationUs = 1_200_000_000L,
                expectedDurationUs = twoPointFiveHoursUs
            )
        )
        // Normal TS -> MP4 remux (~90% size, ~99% duration) MUST pass!
        assertTrue(
            com.turbodm.downloader.engine.RemuxValidator.isOutputComplete(
                outputBytes = 2_700_000_000L,
                inputBytes = threeGb,
                outputDurationUs = 8_950_000_000L,
                expectedDurationUs = twoPointFiveHoursUs
            )
        )
        // Tiny/empty output rejected
        org.junit.Assert.assertFalse(
            com.turbodm.downloader.engine.RemuxValidator.isOutputComplete(
                outputBytes = 512L,
                inputBytes = 500L
            )
        )
    }
}
