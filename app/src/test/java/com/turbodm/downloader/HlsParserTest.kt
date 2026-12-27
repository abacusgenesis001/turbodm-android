package com.turbodm.downloader

import com.turbodm.downloader.engine.HlsParser
import com.turbodm.downloader.engine.HlsPlaylist
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsParserTest {

    @Test
    fun parseMasterPlaylist_sortsByBandwidthDescending() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            high/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            https://other.cdn.example/mid/playlist.m3u8
        """.trimIndent()

        val parsed = HlsParser.parse(m3u8, "https://video.example/hls/master.m3u8")
        assertTrue(parsed is HlsPlaylist.Master)
        val master = parsed as HlsPlaylist.Master
        assertEquals(3, master.variants.size)
        assertEquals("https://video.example/hls/high/playlist.m3u8", master.variants[0].url)
        assertEquals("1920x1080", master.variants[0].resolution)
        assertEquals("https://other.cdn.example/mid/playlist.m3u8", master.variants[1].url)
        assertEquals("https://video.example/hls/low/playlist.m3u8", master.variants[2].url)
    }

    @Test
    fun parseMediaPlaylist_extractsSequenceKeyAndInitMap() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x0000000000000000000000000000000A
            #EXTINF:6.0,
            chunk_0.m4s
            #EXTINF:5.5,
            chunk_1.m4s
        """.trimIndent()

        val parsed = HlsParser.parse(m3u8, "https://video.example/stream/prog.m3u8")
        assertTrue(parsed is HlsPlaylist.Media)
        val media = parsed as HlsPlaylist.Media
        assertFalse(media.isEncryptedUnsupported)
        assertEquals("https://video.example/stream/init.mp4", media.initMapUrl)
        assertEquals(2, media.segments.size)
        assertEquals(10L, media.segments[0].sequenceNumber)
        assertEquals(11L, media.segments[1].sequenceNumber)
        assertEquals("https://video.example/stream/key.bin", media.segments[0].key?.uri)
        assertEquals("https://video.example/stream/chunk_1.m4s", media.segments[1].url)
    }

    @Test
    fun decryptAes128_roundTripsBothSequenceAndExplicitIv() {
        val key = ByteArray(16) { (it + 7).toByte() }
        val plain = "Hello TurboDM encrypted HLS segment payload!".toByteArray(Charsets.UTF_8)

        // Sequence number IV
        val seq = 42L
        val seqIv = ByteBuffer.allocate(16).putLong(0L).putLong(seq).array()
        val encCipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(seqIv))
        val encrypted = encCipher.doFinal(plain)
        val decrypted = HlsParser.decryptAes128(encrypted, key, ivHex = null, sequenceNumber = seq)
        assertArrayEquals(plain, decrypted)

        // Explicit hex IV
        val hexIv = "0x0102030405060708090a0b0c0d0e0f10"
        val ivBytes = ByteArray(16) { (it + 1).toByte() }
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
        val enc2 = encCipher.doFinal(plain)
        val dec2 = HlsParser.decryptAes128(enc2, key, ivHex = hexIv, sequenceNumber = 0L)
        assertArrayEquals(plain, dec2)
    }

    @Test
    fun parseMediaPlaylist_handlesExplicitAndSequentialByteRanges() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:1000@200
            stream.ts
            #EXTINF:6.0,
            #EXT-X-BYTERANGE:500
            stream.ts
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:300@50
            other.ts
        """.trimIndent()

        val media = HlsParser.parse(m3u8, "https://video.example/hls/list.m3u8") as HlsPlaylist.Media
        assertEquals(3, media.segments.size)
        assertEquals(200L, media.segments[0].byteRangeStart)
        assertEquals(1199L, media.segments[0].byteRangeEnd)
        assertEquals(1200L, media.segments[1].byteRangeStart)
        assertEquals(1699L, media.segments[1].byteRangeEnd)
        assertEquals(50L, media.segments[2].byteRangeStart)
        assertEquals(349L, media.segments[2].byteRangeEnd)
    }

    @Test
    fun segmentSanitizer_stripsFakePrefixPreservesMp4AndRejectsErrorHtml() {
        // Fake PNG header prepended before 3 real 188-byte MPEG-TS packets starting with 0x47
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01, 0x02, 0x03)
        val tsPayload = ByteArray(188 * 3) { idx ->
            if (idx % 188 == 0) 0x47 else (idx % 251).toByte()
        }
        val disguised = fakePng + tsPayload
        assertFalse(com.turbodm.downloader.engine.HlsSegmentSanitizer.isMp4BoxStart(disguised))
        val stripped = com.turbodm.downloader.engine.HlsSegmentSanitizer.stripNonTsPrefix(disguised)
        assertArrayEquals(tsPayload, stripped)

        // Valid fMP4 box must NOT be altered
        val fmp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(40)
        assertTrue(com.turbodm.downloader.engine.HlsSegmentSanitizer.isMp4BoxStart(fmp4))
        assertArrayEquals(fmp4, com.turbodm.downloader.engine.HlsSegmentSanitizer.stripNonTsPrefix(fmp4))

        // Non-media error bodies rejected; real TS/MP4 accepted
        assertTrue(com.turbodm.downloader.engine.HlsSegmentSanitizer.isNonMediaErrorBody("<!DOCTYPE html><html>403</html>".toByteArray()))
        assertTrue(com.turbodm.downloader.engine.HlsSegmentSanitizer.isNonMediaErrorBody("#EXTM3U\n#EXT-X-VERSION:3".toByteArray()))
        assertTrue(com.turbodm.downloader.engine.HlsSegmentSanitizer.isNonMediaErrorBody("{\"error\":\"expired\"}".toByteArray()))
        assertFalse(com.turbodm.downloader.engine.HlsSegmentSanitizer.isNonMediaErrorBody(tsPayload))
        assertFalse(com.turbodm.downloader.engine.HlsSegmentSanitizer.isNonMediaErrorBody(fmp4))
    }

    @Test
    fun parseMediaPlaylist_tracksPerSegmentInitMapUrls() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="intro_init.mp4"
            #EXTINF:6.0,
            intro_0.m4s
            #EXT-X-MAP:URI="main_init.mp4"
            #EXTINF:6.0,
            main_0.m4s
            #EXTINF:6.0,
            main_1.m4s
        """.trimIndent()

        val media = HlsParser.parse(m3u8, "https://video.example/hls/list.m3u8") as HlsPlaylist.Media
        assertEquals("https://video.example/hls/intro_init.mp4", media.initMapUrl)
        assertEquals("https://video.example/hls/intro_init.mp4", media.segments[0].initMapUrl)
        assertEquals("https://video.example/hls/main_init.mp4", media.segments[1].initMapUrl)
        assertEquals("https://video.example/hls/main_init.mp4", media.segments[2].initMapUrl)
    }
}
