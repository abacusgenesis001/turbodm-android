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
        assertEquals(DownloadCategory.DOCUMENT, FormatUtils.classifyCategory("report.docx"))
        assertEquals(DownloadCategory.PROGRAM, FormatUtils.classifyCategory("app.apk"))
        assertEquals(DownloadCategory.PROGRAM, FormatUtils.classifyCategory("installer.exe"))
        assertEquals(DownloadCategory.COMPRESSED, FormatUtils.classifyCategory("archive.zip"))
    }

    @Test
    fun extractFirstUrl_findsCleanUrl() {
        val url = FormatUtils.extractFirstUrl("Check this out: https://example.com/file.mp4?token=abc, thanks!")
        assertEquals("https://example.com/file.mp4?token=abc", url)
    }

    @Test
    fun mediaSniffer_detectsVideosAudioExecutablesDocumentsArchivesAndIgnoresNoise() {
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
        assertTrue(hls!!.fileName.endsWith(".mp4"))

        assertEquals(MediaType.AUDIO, MediaSniffer.inspect("https://audio.example.org/track.mp3")?.mediaType)
        assertEquals(MediaType.AUDIO, MediaSniffer.inspect("https://audio.example.org/lossless.flac")?.mediaType)

        assertEquals(MediaType.PROGRAM, MediaSniffer.inspect("https://dl.example.org/app-v2.apk")?.mediaType)
        assertEquals(MediaType.PROGRAM, MediaSniffer.inspect("https://dl.example.org/setup.exe")?.mediaType)
        assertEquals(MediaType.PROGRAM, MediaSniffer.inspect("https://dl.example.org/tool.msi")?.mediaType)
        assertEquals(MediaType.PROGRAM, MediaSniffer.inspect("https://dl.example.org/pkg.deb")?.mediaType)
        assertEquals(MediaType.PROGRAM, MediaSniffer.inspect("https://dl.example.org/mac.dmg")?.mediaType)
        assertEquals(
            MediaType.PROGRAM,
            MediaSniffer.inspect(
                url = "https://dl.example.org/download?id=55",
                mimeType = "application/x-msdownload"
            )?.mediaType
        )

        assertEquals(MediaType.DOCUMENT, MediaSniffer.inspect("https://docs.example.org/guide.pdf")?.mediaType)
        assertEquals(MediaType.DOCUMENT, MediaSniffer.inspect("https://docs.example.org/sheet.xlsx")?.mediaType)
        assertEquals(MediaType.DOCUMENT, MediaSniffer.inspect("https://docs.example.org/book.epub")?.mediaType)

        assertEquals(MediaType.ARCHIVE, MediaSniffer.inspect("https://files.example.org/pack.zip")?.mediaType)
        assertEquals(MediaType.ARCHIVE, MediaSniffer.inspect("https://files.example.org/backup.7z")?.mediaType)
        assertEquals(MediaType.ARCHIVE, MediaSniffer.inspect("https://files.example.org/linux.iso")?.mediaType)

        // Ignored noise & ad servers
        assertNull(MediaSniffer.inspect("https://cdn.example.org/assets/thumb.jpg"))
        assertNull(MediaSniffer.inspect("https://cdn.example.org/js/player.js"))
        assertNull(MediaSniffer.inspect("https://doubleclick.net/ad/video.mp4"))
        assertNull(MediaSniffer.inspect("https://popads.net/pop.mp4"))
        assertNull(MediaSniffer.inspect("https://cdn.example.org/hls/seg_00012.ts"))
    }

    @Test
    fun mediaSniffer_detectsDisguisedHlsAndHonorsAllowlist() {
        // Disguised HLS manifest served as .jpg or .txt or extensionless URL
        val disguisedJpg = MediaSniffer.inspect(
            url = "https://stream.example.org/hls/master.jpg?token=abc",
            mimeType = "application/vnd.apple.mpegurl",
            pageTitle = "Movie Night",
            allowDisguised = true
        )
        assertNotNull(disguisedJpg)
        assertEquals(MediaType.HLS_MASTER, disguisedJpg?.mediaType)
        assertEquals("Movie Night.mp4", disguisedJpg?.fileName)

        val extensionless = MediaSniffer.inspect(
            url = "https://player.example.org/playback?id=991",
            mimeType = "video/mp4",
            pageTitle = "Documentary HD",
            allowDisguised = true
        )
        assertNotNull(extensionless)
        assertEquals(MediaType.VIDEO, extensionless?.mediaType)
        assertEquals("Documentary HD.mp4", extensionless?.fileName)

        // When AdBlock is disabled or site is allowlisted, sniffer must NOT silently drop the stream.
        assertNotNull(
            MediaSniffer.inspect(
                url = "https://doubleclick.net/ad/video.mp4",
                checkAdBlock = false
            )
        )
        assertNotNull(
            MediaSniffer.inspect(
                url = "https://popads.net/movie.mp4",
                sourcePageUrl = "https://trusted.example/watch/1",
                checkAdBlock = true,
                allowlist = setOf("trusted.example")
            )
        )
    }

    @Test
    fun extractOrigin_handlesStandardCustomPortsAndInvalidInputs() {
        assertEquals(
            "https://player.example.org",
            MediaSniffer.extractOrigin("https://player.example.org/embed/123?token=abc#start")
        )
        assertEquals(
            "https://player.example.org",
            MediaSniffer.extractOrigin("https://player.example.org:443/watch")
        )
        assertEquals(
            "http://stream.local",
            MediaSniffer.extractOrigin("http://stream.local:80/live/index")
        )
        assertEquals(
            "https://cdn.example.org:8443",
            MediaSniffer.extractOrigin("https://cdn.example.org:8443/hls/master")
        )
        assertEquals(
            "http://127.0.0.1:8080",
            MediaSniffer.extractOrigin("http://127.0.0.1:8080/video")
        )
        assertNull(MediaSniffer.extractOrigin(null))
        assertNull(MediaSniffer.extractOrigin(""))
        assertNull(MediaSniffer.extractOrigin("blob:https://example.org/abc"))
        assertNull(MediaSniffer.extractOrigin("about:blank"))
        assertNull(MediaSniffer.extractOrigin("not a url"))
    }

    @Test
    fun injectedSnifferJs_usesBoundedStreamingPeekWithoutContentLengthGate() {
        val js = MediaSniffer.INJECTED_SNIFFER_JS
        assertTrue(js.contains("getReader"))
        assertTrue(js.contains("reader.cancel()"))
        assertTrue(js.contains("new Uint8Array(64)"))
        assertTrue(js.contains("#EXTM3U"))
        assertTrue(js.contains("setTimeout(stop, 1500)"))
        assertTrue(!js.contains("cl > 0 && cl < 524288"))
        assertTrue(!js.contains("resp.clone().text()"))
    }

    @Test
    fun stripVideoExtension_removesDoubleExtensionsCleanly() {
        assertEquals("Movie_HD", FormatUtils.stripVideoExtension("Movie_HD.mp4.ts"))
        assertEquals("Show_Ep1", FormatUtils.stripVideoExtension("Show_Ep1.m3u8.mp4"))
        assertEquals("Clip", FormatUtils.stripVideoExtension("Clip.ts"))
        assertEquals("Lecture", FormatUtils.stripVideoExtension("Lecture.mp4"))
        assertEquals("plain_title", FormatUtils.stripVideoExtension("plain_title"))
    }
}
