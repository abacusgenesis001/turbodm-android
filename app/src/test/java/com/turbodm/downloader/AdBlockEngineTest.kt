package com.turbodm.downloader

import com.turbodm.downloader.adblock.AdBlockEngine
import com.turbodm.downloader.adblock.FilterListParser
import com.turbodm.downloader.adblock.ResourceType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdBlockEngineTest {

    @Test
    fun parseAndMatch_supportsEasyListDomainsExceptionsThirdPartyAndResourceTypes() {
        val rules = """
            ! Sample EasyList / uBO rules
            ||ads.example.com^
            @@||cdn.ads.example.com^
            ||tracker.net^${'$'}third-party
            ||scripts.org/pop.js${'$'}script
            ||badpop.io^${'$'}popup
            0.0.0.0 telemetry.badhost.org
            /adserver/*${'$'}subdocument,domain=movies.test|~safe.movies.test
            ##.global-ad-banner
            movies.test##.video-overlay-ad
            movies.test#@#.global-ad-banner
        """.trimIndent()

        val parsed = FilterListParser.parse(rules)
        val engine = AdBlockEngine(parsed.networkRules, parsed.cosmeticRules)

        // Plain domain block + exception precedence
        assertTrue(engine.shouldBlock("https://ads.example.com/banner.png").blocked)
        assertTrue(engine.shouldBlock("https://sub.ads.example.com/x.js").blocked)
        assertFalse(engine.shouldBlock("https://cdn.ads.example.com/asset.js").blocked)

        // Third-party only rule
        assertTrue(
            engine.shouldBlock(
                requestUrl = "https://tracker.net/pixel.gif",
                pageUrl = "https://news.example/article"
            ).blocked
        )
        assertFalse(
            engine.shouldBlock(
                requestUrl = "https://tracker.net/pixel.gif",
                pageUrl = "https://tracker.net/home"
            ).blocked
        )

        // ResourceType specific rule
        assertTrue(
            engine.shouldBlock(
                requestUrl = "https://scripts.org/pop.js",
                resourceType = ResourceType.SCRIPT
            ).blocked
        )
        assertFalse(
            engine.shouldBlock(
                requestUrl = "https://scripts.org/pop.js",
                resourceType = ResourceType.IMAGE
            ).blocked
        )

        // Popup rule
        assertTrue(
            engine.shouldBlock(
                requestUrl = "https://badpop.io/landing",
                pageUrl = "https://movies.test/watch",
                resourceType = ResourceType.POPUP
            ).blocked
        )

        // Hosts-file rule
        assertTrue(engine.shouldBlock("https://telemetry.badhost.org/ping").blocked)

        // Domain-scoped subdocument path rule with negated domain
        assertTrue(
            engine.shouldBlock(
                requestUrl = "https://cdn.other.test/adserver/frame.html",
                pageUrl = "https://movies.test/watch/1",
                resourceType = ResourceType.SUBDOCUMENT
            ).blocked
        )
        assertFalse(
            engine.shouldBlock(
                requestUrl = "https://cdn.other.test/adserver/frame.html",
                pageUrl = "https://safe.movies.test/watch/1",
                resourceType = ResourceType.SUBDOCUMENT
            ).blocked
        )

        // Cosmetic CSS builder respects #@# exception rules
        val cssMovies = engine.cosmeticCssFor("https://movies.test/watch")
        assertTrue(cssMovies.contains(".video-overlay-ad"))
        assertFalse(cssMovies.contains(".global-ad-banner"))

        val cssOther = engine.cosmeticCssFor("https://other.test/")
        assertTrue(cssOther.contains(".global-ad-banner"))
        assertFalse(cssOther.contains(".video-overlay-ad"))
    }

    @Test
    fun bundledAssets_parseThousandsOfRealRulesAndMatchFast() {
        val assetDir = File("src/main/assets/adblock")
        val combined = listOf("peter_lowe.txt", "ubo_quick_fixes.txt", "popups_cosmetic.txt")
            .map { File(assetDir, it) }
            .filter { it.exists() }
            .joinToString("\n") { it.readText(Charsets.UTF_8) }

        val parsed = FilterListParser.parse(combined)
        val engine = AdBlockEngine(parsed.networkRules, parsed.cosmeticRules)

        assertTrue("Expected > 3000 bundled rules, got ${engine.totalRules}", engine.totalRules > 3000)
        assertTrue(engine.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js").blocked)
        assertTrue(engine.shouldBlock("https://popads.net/pop.js", resourceType = ResourceType.POPUP).blocked)
        assertFalse(engine.shouldBlock("https://archive.org/download/sample/video.mp4").blocked)
        assertFalse(engine.shouldBlock("https://en.wikipedia.org/wiki/Main_Page").blocked)
    }
}
