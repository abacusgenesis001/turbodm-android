package com.turbodm.downloader

import com.turbodm.downloader.sniffer.AdBlocker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockerTest {

    @Test
    fun shouldBlockRequest_blocksKnownAdAndPopunderHosts() {
        assertTrue(AdBlocker.shouldBlockRequest("https://popads.net/pop.js"))
        assertTrue(AdBlocker.shouldBlockRequest("https://syndication.exoclick.com/splash.php?id=123"))
        assertTrue(AdBlocker.shouldBlockRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js"))
        assertTrue(AdBlocker.shouldBlockRequest("https://cdn.adsterra.com/banner.js"))
        assertTrue(AdBlocker.shouldBlockRequest("https://onclickads.net/afu.php?zoneid=99"))
        assertTrue(AdBlocker.shouldBlockRequest("https://example.com/scripts/popunder.min.js"))
        assertTrue(AdBlocker.shouldBlockRequest("https://example.com/ads/vast.xml"))
    }

    @Test
    fun shouldBlockRequest_neverBlocksLegitimateDirectDownloadsOrSites() {
        assertFalse(AdBlocker.shouldBlockRequest("https://cdn.example.org/videos/movie.mp4"))
        assertFalse(AdBlocker.shouldBlockRequest("https://archive.org/download/demo/setup.exe"))
        assertFalse(AdBlocker.shouldBlockRequest("https://docs.example.org/files/report.pdf"))
        assertFalse(AdBlocker.shouldBlockRequest("https://releases.example.org/app-release.apk"))
        assertFalse(AdBlocker.shouldBlockRequest("https://archive.org/details/movies"))
    }

    @Test
    fun shouldBlockRequest_respectsAllowlistAndCustomBlockedDomains() {
        assertFalse(
            AdBlocker.shouldBlockRequest(
                requestUrl = "https://popads.net/pop.js",
                pageUrl = "https://trusted-video-site.example/watch/1",
                allowlist = setOf("trusted-video-site.example")
            )
        )
        assertTrue(
            AdBlocker.shouldBlockRequest(
                requestUrl = "https://sub.annoyingsite.test/script.js",
                customBlockedDomains = setOf("annoyingsite.test")
            )
        )
    }

    @Test
    fun shouldBlockPopupNavigation_stopsCrossSitePopupsButAllowsDirectFiles() {
        assertTrue(
            AdBlocker.shouldBlockPopupNavigation(
                targetUrl = "https://random-ad-redirect.net/landing",
                sourcePageUrl = "https://moviesite.example/watch/42",
                popupBlockEnabled = true
            )
        )
        assertTrue(
            AdBlocker.shouldBlockPopupNavigation(
                targetUrl = "intent://promo/#Intent;scheme=app;end",
                sourcePageUrl = "https://moviesite.example/watch/42"
            )
        )
        assertFalse(
            AdBlocker.shouldBlockPopupNavigation(
                targetUrl = "https://cdn-other.example/videos/episode1.mp4",
                sourcePageUrl = "https://moviesite.example/watch/42",
                popupBlockEnabled = true
            )
        )
        assertFalse(
            AdBlocker.shouldBlockPopupNavigation(
                targetUrl = "https://moviesite.example/watch/43",
                sourcePageUrl = "https://moviesite.example/watch/42",
                popupBlockEnabled = true
            )
        )
    }
}
