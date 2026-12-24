package com.turbodm.downloader

import com.turbodm.downloader.data.DownloadCategory
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.sniffer.MediaSniffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatAndSnifferTest {

    @Test
    fun parseContentDisposition_handlesStandardAndRfc5987() {
        assertEquals(
            "movie_hd.mp4",
            FormatUtils.parseContentDispositionFileName("attachment; filename=\"movie_hd.mp4\"")
        )
        assertEquals(
            "my sample video.mp4",
            FormatUtils.parseContentDispositionFileName("attachment; filename*=UTF-8''my%20sample%20video.mp4")
        )
        assertEquals(
            "ubuntu.iso",
            FormatUtils.parseContentDispositionFileName("attachment; filename=ubuntu.iso")
        )
    }

    @Test
    fun classifyCategory_matchesIdmCategories() {
        assertEquals(DownloadCategory.VIDEO, FormatUtils.classifyCategory("clip.mp4"))
        assertEquals(DownloadCategory.VIDEO, FormatUtils.classifyCategory("stream.m3u8"))
        assertEquals(DownloadCategory.MUSIC, FormatUtils.classifyCategory("song.flac"))
        assertEquals(DownloadCategory.DOCUMENT, FormatUtils.classifyCategory("manual.pdf"))
        assertEquals(DownloadCategory.PROGRAM, FormatUtils.classifyCategory("app.apk"))
        assertEquals(DownloadCategory.COMPRESSED, FormatUtils.classifyCategory("archive.zip"))
    }

    @Test
    fun extractFirstUrl_findsCleanUrl() {
        val url = FormatUtils.extractFirstUrl("Check this out: https://example.com/file.mp4?token=abc, thanks!")
        assertEquals("https://example.com/file.mp4?token=abc", url)
    }

    @Test
    fun mediaSniffer_detectsStreamsAndIgnoresNoise() {
        val mp4 = MediaSniffer.inspect(
            url = "https://cdn.example.org/videos/demo.mp4?exp=123",
            pageTitle = "Demo Clip"
        )
        assertNotNull(mp4)
        assertEquals(MediaType.VIDEO, mp4?.mediaType)

        val hls = MediaSniffer.inspect(
            url = "https://stream.example.org/live/master.m3u8",
            pageTitle = "Live Broadcast"
        )
        assertNotNull(hls)
        assertEquals(MediaType.HLS_MASTER, hls?.mediaType)
        assertTrue(hls!!.fileName.endsWith(".ts"))

        val mp3 = MediaSniffer.inspect(
            url = "https://audio.example.org/track.mp3"
        )
        assertEquals(MediaType.AUDIO, mp3?.mediaType)

        assertNull(MediaSniffer.inspect("https://cdn.example.org/assets/thumb.jpg"))
        assertNull(MediaSniffer.inspect("https://cdn.example.org/js/player.js"))
        assertNull(MediaSniffer.inspect("https://doubleclick.net/ad/video.mp4"))
        assertNull(MediaSniffer.inspect("https://cdn.example.org/hls/seg_00012.ts"))
    }
}
