package com.turbodm.downloader

import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.engine.PageMediaParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageMediaParserTest {

    @Test
    fun parseHtml_extractsVideosHlsAudioDocsArchivesAndIframesWhileSkippingAds() {
        val html = """
            <!doctype html>
            <html>
            <head>
                <meta property="og:title" content="Awesome Nature Film" />
                <meta property="og:video" content="https://cdn.example.org/og/trailer.mp4" />
                <script type="application/ld+json">
                    { "contentUrl": "https:\/\/cdn.example.org\/hls\/main\/master.m3u8" }
                </script>
            </head>
            <body>
                <video controls>
                    <source src="/media/clip_1080p.mp4" type="video/mp4" />
                </video>
                <audio src="https://cdn.example.org/audio/soundtrack.mp3"></audio>
                <a href="/files/brochure.pdf">Download PDF Guide</a>
                <a href="https://cdn.example.org/releases/app.apk">Install App APK</a>
                <a href="https://cdn.example.org/packs/extras.zip">Extras Archive</a>
                <script>
                    var stream = "https://cdn.example.org/alt/backup.m3u8?token=xyz";
                    var ad = "https://popads.net/pop.mp4";
                </script>
                <iframe src="https://player.example.org/embed/123"></iframe>
                <iframe src="https://doubleclick.net/ads/frame"></iframe>
            </body>
            </html>
        """.trimIndent()

        val result = PageMediaParser.parseHtml(html, "https://site.example.org/watch/film")
        assertEquals("Awesome Nature Film", result.pageTitle)

        val urls = result.items.map { it.url }.toSet()
        assertTrue(urls.contains("https://cdn.example.org/og/trailer.mp4"))
        assertTrue(urls.contains("https://cdn.example.org/hls/main/master.m3u8"))
        assertTrue(urls.contains("https://site.example.org/media/clip_1080p.mp4"))
        assertTrue(urls.contains("https://cdn.example.org/audio/soundtrack.mp3"))
        assertTrue(urls.contains("https://site.example.org/files/brochure.pdf"))
        assertTrue(urls.contains("https://cdn.example.org/releases/app.apk"))
        assertTrue(urls.contains("https://cdn.example.org/packs/extras.zip"))
        assertTrue(urls.contains("https://cdn.example.org/alt/backup.m3u8?token=xyz"))

        // Ad video & ad iframe must be excluded.
        assertFalse(urls.any { it.contains("popads.net") })
        assertEquals(listOf("https://player.example.org/embed/123"), result.iframeUrls)

        // Videos/HLS should be sorted before audio/docs/archives.
        assertTrue(result.items.first().mediaType in setOf(MediaType.VIDEO, MediaType.HLS_MASTER))

        // Extracted items must carry both Referer and Origin for CORS/hotlink-protected CDNs.
        val firstHeaders = result.items.first().headers
        assertEquals("https://site.example.org/watch/film", firstHeaders["Referer"])
        assertEquals("https://site.example.org", firstHeaders["Origin"])
    }
}
