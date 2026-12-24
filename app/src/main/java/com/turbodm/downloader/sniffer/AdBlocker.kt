package com.turbodm.downloader.sniffer

import android.webkit.WebResourceResponse
import com.turbodm.downloader.adblock.AdBlockEngine
import com.turbodm.downloader.adblock.AdBlockScriptlets
import com.turbodm.downloader.adblock.FilterListParser
import com.turbodm.downloader.adblock.ResourceType
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Facade delegating ad, tracker, pop-under, and cosmetic filtering to the compiled
 * EasyList / EasyPrivacy / uBlock Origin Lite inspired [AdBlockEngine].
 */
object AdBlocker {

    private val defaultSeedRules = """
        ||popads.net^${'$'}popup
        ||popads.net^
        ||popcash.net^${'$'}popup
        ||popcash.net^
        ||propellerads.com^${'$'}popup
        ||propellerads.com^
        ||propellerclick.com^${'$'}popup
        ||propellerclick.com^
        ||adsterra.com^${'$'}popup
        ||adsterra.com^
        ||exoclick.com^${'$'}popup
        ||exoclick.com^
        ||exosrv.com^
        ||juicyads.com^${'$'}popup
        ||juicyads.com^
        ||trafficjunky.com^
        ||hilltopads.com^${'$'}popup
        ||hilltopads.com^
        ||clickadu.com^${'$'}popup
        ||clickadu.com^
        ||onclickads.net^
        ||admaven.com^${'$'}popup
        ||admaven.com^
        ||monetag.com^${'$'}popup
        ||monetag.com^
        ||adcash.com^${'$'}popup
        ||adcash.com^
        ||doubleclick.net^
        ||googlesyndication.com^
        ||googleadservices.com^
        ||googletagservices.com^
        ||googletagmanager.com^
        ||google-analytics.com^
        ||pagead2.googlesyndication.com^
        ||amazon-adsystem.com^
        ||adnxs.com^
        ||taboola.com^
        ||outbrain.com^
        ||mgid.com^
        ||ouo.io^${'$'}popup
        ||adf.ly^${'$'}popup
        ||shorte.st^${'$'}popup
        /pagead/
        /popunder
        /vast.xml
        /vpaid
        /ima3.js
        /prebid.js
        /adsbygoogle.js
    """.trimIndent()

    @Volatile
    private var activeEngine: AdBlockEngine = run {
        val parsed = FilterListParser.parse(defaultSeedRules)
        AdBlockEngine(parsed.networkRules, parsed.cosmeticRules)
    }

    private val BLOCKED_SCHEMES = setOf("intent", "market", "itms", "itms-apps", "bitcoin", "tg", "whatsapp")

    fun installEngine(engine: AdBlockEngine) {
        activeEngine = engine
    }

    fun engine(): AdBlockEngine = activeEngine

    fun extractHost(url: String?): String? = AdBlockEngine.extractHost(url)

    fun isAllowlisted(pageUrl: String?, allowlist: Set<String>): Boolean {
        val host = extractHost(pageUrl) ?: return false
        return allowlist.any { raw ->
            val clean = raw.trim().lowercase(Locale.US).removePrefix("www.")
            clean.isNotEmpty() && (host == clean || host.endsWith(".$clean"))
        }
    }

    fun shouldBlockRequest(
        requestUrl: String,
        pageUrl: String? = null,
        enabled: Boolean = true,
        allowlist: Set<String> = emptySet(),
        customBlockedDomains: Set<String> = emptySet(),
        resourceType: ResourceType = ResourceType.OTHER
    ): Boolean {
        if (!enabled) return false
        return activeEngine.shouldBlock(
            requestUrl = requestUrl,
            pageUrl = pageUrl,
            resourceType = resourceType,
            allowlist = allowlist,
            customBlockedDomains = customBlockedDomains
        ).blocked
    }

    fun shouldBlockPopupNavigation(
        targetUrl: String,
        sourcePageUrl: String?,
        popupBlockEnabled: Boolean = true,
        adBlockEnabled: Boolean = true,
        allowlist: Set<String> = emptySet(),
        customBlockedDomains: Set<String> = emptySet()
    ): Boolean {
        if (!popupBlockEnabled && !adBlockEnabled) return false
        if (sourcePageUrl != null && isAllowlisted(sourcePageUrl, allowlist)) return false

        val scheme = targetUrl.substringBefore(':', "").lowercase(Locale.US)
        if (scheme in BLOCKED_SCHEMES) return true

        val decision = activeEngine.shouldBlock(
            requestUrl = targetUrl,
            pageUrl = sourcePageUrl,
            resourceType = ResourceType.POPUP,
            allowlist = allowlist,
            customBlockedDomains = customBlockedDomains
        )
        if (decision.blocked) return true

        if (!popupBlockEnabled) return false

        // Block unexpected cross-origin pop-under tabs unless clearly a direct file download.
        val srcHost = extractHost(sourcePageUrl)
        val dstHost = extractHost(targetUrl)
        if (!srcHost.isNullOrBlank() && !dstHost.isNullOrBlank() &&
            !AdBlockEngine.sameRegistrableDomain(srcHost, dstHost)
        ) {
            val isDirectFile = MediaSniffer.inspect(targetUrl) != null
            if (!isDirectFile) return true
        }
        return false
    }

    fun cosmeticCssFor(pageUrl: String?): String = activeEngine.cosmeticCssFor(pageUrl)

    fun emptyBlockedResponse(requestUrl: String): WebResourceResponse {
        val lower = requestUrl.substringBefore('?').lowercase(Locale.US)
        val mime = when {
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            else -> "text/plain"
        }
        return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    const val INJECTED_ADBLOCK_JS = AdBlockScriptlets.DOCUMENT_START_JS
}
