package com.turbodm.downloader.sniffer

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale

/**
 * Multi-layer ad, tracker, pop-under, and click-hijack blocker tailored for video/download sites:
 * 1. Fast host & URL pattern network blocking (`shouldBlockRequest`)
 * 2. Popup & cross-site click-redirect blocking (`shouldBlockPopupNavigation`)
 * 3. Injected JS removing invisible full-screen click-trap overlays, neutralizing `window.open`
 *    pop-unders, and hiding sticky/banner ad slots (`INJECTED_ADBLOCK_JS`).
 */
object AdBlocker {

    private val BLOCKED_DOMAIN_SUFFIXES = setOf(
        // Major ad & video ad servers
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "imasdk.googleapis.com",
        "moatads.com",
        "amazon-adsystem.com",
        "advertising.com",
        "adnxs.com",
        "adsrvr.org",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "criteo.com",
        "criteo.net",
        "casalemedia.com",
        "media.net",
        "bidswitch.net",
        "outbrain.com",
        "taboola.com",
        "mgid.com",
        "revcontent.com",
        "zergnet.com",
        "scorecardresearch.com",
        "quantserve.com",
        "hotjar.com",
        "facebook.net",
        "ads-twitter.com",
        "analytics.tiktok.com",
        "adroll.com",
        "yieldmo.com",
        "smartadserver.com",
        "teads.tv",
        "spotxchange.com",
        "spotx.tv",
        "springserve.com",
        "jwpltx.com",
        "branch.io",
        "app.link",
        "adjust.com",
        "appsflyer.com",
        // Notorious pop-under / click-ad / redirect networks on video & download sites
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propellerclick.com",
        "adsterra.com",
        "highperformanceformat.com",
        "highcpmgate.com",
        "profitabledisplaynetwork.com",
        "profitablecpmrate.com",
        "topcreativeformat.com",
        "effectivegatecpm.com",
        "exoclick.com",
        "exosrv.com",
        "exdynsrv.com",
        "juicyads.com",
        "trafficjunky.com",
        "trafficjunky.net",
        "trafficfactory.biz",
        "hilltopads.com",
        "hilltopads.net",
        "clickadu.com",
        "clickaine.com",
        "onclkds.com",
        "onclickads.net",
        "onclickmega.com",
        "onclickmax.com",
        "onclickalgo.com",
        "realsrv.com",
        "syndication.realsrv.com",
        "a-ads.com",
        "admaven.com",
        "ad-maven.com",
        "dolohen.com",
        "pushwhy.com",
        "pushame.com",
        "notifpush.com",
        "izooto.com",
        "onesignal.com",
        "monetag.com",
        "alwingulla.com",
        "jads.co",
        "ero-advertising.com",
        "plugrush.com",
        "traffichaus.com",
        "adcash.com",
        "acint.net",
        "adskeeper.com",
        "adskeeper.co.uk",
        "tsyndicate.com",
        "magsrv.com",
        "pemsrv.com",
        "bidgear.com",
        "galaksion.com",
        "evadav.com",
        "richpush.co",
        "richads.com",
        "kadam.net",
        "bidvertiser.com",
        "infolinks.com",
        "viglink.com",
        "skimresources.com",
        "linkshrink.net",
        "ouo.io",
        "ouo.press",
        "adf.ly",
        "shorte.st",
        "bc.vc",
        "coinzilla.com",
        "cointraffic.io",
        "a.magsrv.com",
        "go.oclasrv.com",
        "oclasrv.com",
        "s.opoxv.com",
        "opoxv.com",
        "deloton.com",
        "whos.amung.us",
        "histats.com",
        "statcounter.com"
    )

    private val BLOCKED_URL_PATTERNS = listOf(
        Regex("(?i)/pagead/"),
        Regex("(?i)/adserver"),
        Regex("(?i)/ad[-_]?delivery"),
        Regex("(?i)/ad[-_]?banner"),
        Regex("(?i)/popunder"),
        Regex("(?i)/pop[-_]?ads?\\."),
        Regex("(?i)/pop\\.js(\\?|$)"),
        Regex("(?i)/pu\\.js(\\?|$)"),
        Regex("(?i)/clickunder"),
        Regex("(?i)/prebid(\\.min)?\\.js"),
        Regex("(?i)/ima3\\.js"),
        Regex("(?i)/vast(\\d|_)?(\\.xml|\\.js|/|$)"),
        Regex("(?i)/vpaid"),
        Regex("(?i)/gpt\\.js"),
        Regex("(?i)/adsbygoogle\\.js"),
        Regex("(?i)/banner_ads?"),
        Regex("(?i)[?&]ad_type="),
        Regex("(?i)[?&]adunit="),
        Regex("(?i)[?&]zoneid=\\d+.*(click|pop)"),
        Regex("(?i)/tracking/pixel"),
        Regex("(?i)/analytics(\\.min)?\\.js"),
        Regex("(?i)/telemetry/"),
        Regex("(?i)show_ads\\.js")
    )

    private val BLOCKED_SCHEMES = setOf("intent", "market", "itms", "itms-apps", "bitcoin", "tg", "whatsapp")

    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching {
            URI(url.trim()).host?.lowercase(Locale.US)?.removePrefix("www.")
        }.getOrNull()
    }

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
        customBlockedDomains: Set<String> = emptySet()
    ): Boolean {
        if (!enabled) return false
        if (pageUrl != null && isAllowlisted(pageUrl, allowlist)) return false

        val trimmed = requestUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }

        val host = extractHost(trimmed) ?: return false

        if (matchesDomainSet(host, customBlockedDomains)) return true
        if (matchesDomainSet(host, BLOCKED_DOMAIN_SUFFIXES)) return true

        // Never block direct video/audio/document/installer downloads matching user intent.
        val pathLower = trimmed.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (pathLower.endsWith(".mp4") || pathLower.endsWith(".mkv") || pathLower.endsWith(".webm") ||
            pathLower.endsWith(".m3u8") || pathLower.endsWith(".mpd") || pathLower.endsWith(".mp3") ||
            pathLower.endsWith(".flac") || pathLower.endsWith(".pdf") || pathLower.endsWith(".zip") ||
            pathLower.endsWith(".apk") || pathLower.endsWith(".exe")
        ) {
            return false
        }

        return BLOCKED_URL_PATTERNS.any { it.containsMatchIn(trimmed) }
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

        if (shouldBlockRequest(targetUrl, sourcePageUrl, adBlockEnabled, allowlist, customBlockedDomains)) {
            return true
        }

        if (!popupBlockEnabled) return false

        // Block unexpected cross-origin pop-under tabs unless it's clearly a direct downloadable file.
        val srcHost = extractHost(sourcePageUrl)
        val dstHost = extractHost(targetUrl)
        if (!srcHost.isNullOrBlank() && !dstHost.isNullOrBlank() && !sameRegistrableDomain(srcHost, dstHost)) {
            val isDirectFile = MediaSniffer.inspect(targetUrl) != null
            if (!isDirectFile) {
                return true
            }
        }
        return false
    }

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

    private fun matchesDomainSet(host: String, domains: Set<String>): Boolean {
        if (domains.isEmpty()) return false
        for (raw in domains) {
            val d = raw.trim().lowercase(Locale.US).removePrefix("www.")
            if (d.isNotEmpty() && (host == d || host.endsWith(".$d"))) {
                return true
            }
        }
        return false
    }

    private fun sameRegistrableDomain(a: String, b: String): Boolean {
        if (a == b) return true
        val partsA = a.split('.')
        val partsB = b.split('.')
        val tailA = if (partsA.size >= 2) partsA.takeLast(2).joinToString(".") else a
        val tailB = if (partsB.size >= 2) partsB.takeLast(2).joinToString(".") else b
        return tailA == tailB
    }

    /**
     * Injected script providing:
     * - Cosmetic hiding of banner/sticky/popup ad containers
     * - Removal of transparent full-screen click-hijack overlays (common on video sites)
     * - Neutralization of `window.open` pop-unders with safe stub return
     * - Click-ad tracking reported back to Android via TurboDMBridge.onAdBlocked
     */
    const val INJECTED_ADBLOCK_JS = """
        (function() {
            if (window.__turboDmAdBlockInstalled) {
                if (window.__turboDmCleanOverlays) window.__turboDmCleanOverlays();
                return;
            }
            window.__turboDmAdBlockInstalled = true;

            function notifyBlocked(reason, detail) {
                try {
                    if (window.TurboDMBridge && window.TurboDMBridge.onAdBlocked) {
                        window.TurboDMBridge.onAdBlocked(reason || 'popup', detail || '');
                    }
                } catch (e) {}
            }

            // 1. Cosmetic CSS to hide common ad frames, banners, sticky bars, and push prompts.
            try {
                var style = document.createElement('style');
                style.id = '__turbodm_cosmetic_css';
                style.textContent = [
                    'ins.adsbygoogle',
                    '[id^="google_ads_iframe"]',
                    '[id^="div-gpt-ad"]',
                    '[class*="adsbygoogle"]',
                    '[class*="popunder"]',
                    '[class*="pop-under"]',
                    '[id*="popunder"]',
                    'iframe[src*="doubleclick.net"]',
                    'iframe[src*="googlesyndication.com"]',
                    'iframe[src*="exoclick.com"]',
                    'iframe[src*="juicyads.com"]',
                    'iframe[src*="trafficjunky"]',
                    'iframe[src*="adsterra"]',
                    'iframe[src*="magsrv.com"]',
                    'iframe[src*="popads"]',
                    'iframe[src*="propellerads"]',
                    'iframe[src*="clickadu"]',
                    '.ad-banner', '.ad-container', '.ad-wrapper', '.adsbox',
                    '.mgid-widget', '.taboola-widget', '.OUTBRAIN',
                    '#onesignal-slidedown-container', '.onesignal-slidedown-dialog'
                ].join(',') + ' { display: none !important; visibility: hidden !important; pointer-events: none !important; height: 0 !important; width: 0 !important; }';
                (document.head || document.documentElement).appendChild(style);
            } catch (e) {}

            // 2. Neutralize window.open pop-under hijacks (returns harmless stub so players don't crash).
            var badHostRe = /(popads|popcash|propeller|adsterra|exoclick|exosrv|juicyads|trafficjunky|hilltopads|clickadu|clickaine|onclk|onclick|realsrv|admaven|monetag|adcash|magsrv|pemsrv|oclasrv|highperformanceformat|effectivegatecpm|profitablecpmrate|doubleclick|googlesyndication|adnxs|ouo\.io|adf\.ly|shorte\.st)/i;
            var fileRe = /\.(mp4|mkv|webm|mov|m3u8|mpd|mp3|m4a|flac|wav|ogg|apk|xapk|exe|msi|dmg|deb|rpm|pdf|docx?|xlsx?|pptx?|epub|zip|rar|7z|iso)(\?|#|$)/i;

            function makeWindowStub() {
                return {
                    closed: false,
                    close: function() { this.closed = true; },
                    focus: function() {},
                    blur: function() {},
                    postMessage: function() {},
                    location: { href: '', assign: function() {}, replace: function() {} },
                    document: { write: function() {}, close: function() {} }
                };
            }

            var origOpen = window.open;
            window.open = function(url, name, specs) {
                try {
                    if (!url || typeof url !== 'string' || url === 'about:blank') {
                        notifyBlocked('popup', String(url || 'about:blank'));
                        return makeWindowStub();
                    }
                    var abs = new URL(url, window.location.href);
                    var isAd = badHostRe.test(abs.hostname);
                    var isDifferentOrigin = abs.hostname !== window.location.hostname;
                    var isDownload = fileRe.test(abs.pathname);
                    if (isAd || (isDifferentOrigin && !isDownload)) {
                        notifyBlocked('popup', abs.href);
                        return makeWindowStub();
                    }
                } catch (e) {
                    notifyBlocked('popup', '');
                    return makeWindowStub();
                }
                return origOpen ? origOpen.apply(this, arguments) : makeWindowStub();
            };

            // 3. Remove transparent full-screen click-trap overlays placed over video players.
            window.__turboDmCleanOverlays = function() {
                try {
                    var vw = window.innerWidth || 360;
                    var vh = window.innerHeight || 640;
                    var nodes = document.querySelectorAll('div, a, section, span');
                    for (var i = 0; i < nodes.length; i++) {
                        var el = nodes[i];
                        if (el.querySelector && el.querySelector('video, audio, input, textarea, form')) continue;
                        var cs = window.getComputedStyle(el);
                        if (cs.position !== 'fixed' && cs.position !== 'absolute') continue;
                        var z = parseInt(cs.zIndex, 10);
                        if (isNaN(z) || z < 999) continue;
                        var rect = el.getBoundingClientRect();
                        var coversMost = rect.width >= vw * 0.75 && rect.height >= vh * 0.5;
                        if (!coversMost) continue;
                        var op = parseFloat(cs.opacity);
                        var transparentBg = cs.backgroundColor === 'rgba(0, 0, 0, 0)' || cs.backgroundColor === 'transparent' || op < 0.08;
                        var hasText = (el.textContent || '').trim().length > 20;
                        if (transparentBg && !hasText) {
                            el.style.setProperty('display', 'none', 'important');
                            el.style.setProperty('pointer-events', 'none', 'important');
                            notifyBlocked('overlay', el.tagName);
                        }
                    }
                } catch (e) {}
            };

            // 4. Capture-phase click guard stopping hijacked target="_blank" redirects to ad domains.
            document.addEventListener('click', function(ev) {
                try {
                    var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                    if (!a) return;
                    var href = a.href || '';
                    if (!href) return;
                    var abs = new URL(href, window.location.href);
                    if (badHostRe.test(abs.hostname)) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        ev.stopImmediatePropagation();
                        notifyBlocked('click-ad', abs.href);
                        return false;
                    }
                    if (a.target === '_blank' && abs.hostname !== window.location.hostname && !fileRe.test(abs.pathname)) {
                        // Neutralize pop-under target="_blank" traps on video players while letting links inside text work?
                        var rel = (a.getAttribute('rel') || '').toLowerCase();
                        if (rel.indexOf('sponsored') >= 0 || a.querySelector('img') && (a.textContent || '').trim().length === 0) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            notifyBlocked('click-ad', abs.href);
                            return false;
                        }
                    }
                } catch (e) {}
            }, true);

            window.__turboDmCleanOverlays();
            setInterval(window.__turboDmCleanOverlays, 1800);
        })();
    """
}
