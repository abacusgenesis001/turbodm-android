package com.turbodm.downloader.adblock

/**
 * Lightweight, router-safe Opera / uBlock Origin Lite inspired document-start scriptlets:
 * Runs BEFORE page scripts execute without breaking SPA routers (React Router, Next.js, Vite),
 * video players, or browser navigation.
 */
object AdBlockScriptlets {

    const val DOCUMENT_START_JS = """
        (function() {
            if (window.__turboDmScriptletsActive) return;
            window.__turboDmScriptletsActive = true;

            function reportBlocked(kind, detail) {
                try {
                    if (window.TurboDMBridge && window.TurboDMBridge.onAdBlocked) {
                        window.TurboDMBridge.onAdBlocked(kind || 'popup', String(detail || '').slice(0, 120));
                    }
                } catch (e) {}
            }

            var badHostRe = /(popads|popcash|propeller|adsterra|exoclick|exosrv|exdynsrv|juicyads|trafficjunky|trafficfactory|hilltopads|clickadu|clickaine|onclk|onclick|realsrv|admaven|ad-maven|monetag|alwingulla|dolohen|adcash|acint|adskeeper|tsyndicate|magsrv|pemsrv|oclasrv|opoxv|deloton|bidgear|galaksion|evadav|richpush|richads|kadam|highperformanceformat|highcpmgate|profitabledisplaynetwork|profitablecpmrate|topcreativeformat|effectivegatecpm|doubleclick|googlesyndication|googleadservices|adnxs|mgid|taboola|outbrain|ouo\.io|ouo\.press|adf\.ly|shorte\.st|bc\.vc|coinzilla|cointraffic|jads\.co|plugrush|traffichaus)/i;
            var fileRe = /\.(mp4|mkv|webm|mov|avi|flv|m3u8|mpd|mp3|m4a|flac|wav|ogg|apk|xapk|apks|exe|msi|dmg|deb|rpm|appimage|pdf|docx?|xlsx?|pptx?|epub|zip|rar|7z|iso)(\?|#|$)/i;

            function isBlockedUrl(rawUrl) {
                if (!rawUrl || typeof rawUrl !== 'string') return false;
                if (rawUrl === 'about:blank' || rawUrl.indexOf('javascript:') === 0) return false;
                try {
                    var parsed = new URL(rawUrl, window.location.href);
                    if (fileRe.test(parsed.pathname)) return false;
                    if (badHostRe.test(parsed.hostname)) return true;
                } catch (e) {}
                return false;
            }

            function isCrossSitePopup(rawUrl) {
                if (!rawUrl || typeof rawUrl !== 'string' || rawUrl === 'about:blank') return true;
                try {
                    var parsed = new URL(rawUrl, window.location.href);
                    if (fileRe.test(parsed.pathname)) return false;
                    if (badHostRe.test(parsed.hostname)) return true;
                    return parsed.hostname !== window.location.hostname;
                } catch (e) {
                    return true;
                }
            }

            function makeWindowStub() {
                return {
                    closed: false,
                    opener: null,
                    name: '',
                    close: function() { this.closed = true; },
                    focus: function() {},
                    blur: function() {},
                    postMessage: function() {},
                    print: function() {},
                    addEventListener: function() {},
                    removeEventListener: function() {},
                    location: {
                        href: '',
                        assign: function() {},
                        replace: function() {},
                        reload: function() {}
                    },
                    document: {
                        open: function() {},
                        write: function() {},
                        writeln: function() {},
                        close: function() {},
                        body: {},
                        head: {}
                    }
                };
            }

            // 1. Safe window.open pop-under blocker (keeps property configurable so WebView won't throw).
            var origOpen = window.open;
            var safeOpen = function(url, name, specs) {
                if (isBlockedUrl(url) || isCrossSitePopup(url)) {
                    reportBlocked('popup', url || 'about:blank');
                    return makeWindowStub();
                }
                if (origOpen) {
                    try { return origOpen.apply(window, arguments); } catch (e) {}
                }
                return makeWindowStub();
            };
            try {
                Object.defineProperty(window, 'open', {
                    value: safeOpen,
                    writable: true,
                    configurable: true
                });
            } catch (e) {
                try { window.open = safeOpen; } catch (_) {}
            }

            // 2. Intercept synthetic `<a target="_blank">.click()` pop-unders to ad domains.
            try {
                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    var href = this.getAttribute('href') || this.href || '';
                    if (isBlockedUrl(href)) {
                        reportBlocked('synthetic-popup', href);
                        return;
                    }
                    return origAnchorClick.apply(this, arguments);
                };
            } catch (e) {}

            // 3. uBO-style anti-adblock bait neutralization.
            try {
                if (typeof window.canRunAds === 'undefined') window.canRunAds = true;
                if (typeof window.isAdBlockActive === 'undefined') window.isAdBlockActive = false;
                if (!window.adsbygoogle) {
                    window.adsbygoogle = { loaded: true, push: function() {} };
                }
            } catch (e) {}

            // 4. Capture-phase click guard blocking links pointing to known ad/pop-under networks.
            document.addEventListener('click', function(ev) {
                try {
                    var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                    if (!a) return;
                    var href = a.href || a.getAttribute('href') || '';
                    if (isBlockedUrl(href)) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        ev.stopImmediatePropagation();
                        reportBlocked('click-ad', href);
                        return false;
                    }
                } catch (e) {}
            }, true);

            // 5. Helper invoked from Kotlin to inject compiled Opera/uBOL per-site cosmetic CSS.
            window.__turboDmApplyCosmeticCss = function(cssText) {
                if (!cssText) return;
                try {
                    var id = '__turbodm_cosmetic_rules';
                    var existing = document.getElementById(id);
                    if (!existing) {
                        existing = document.createElement('style');
                        existing.id = id;
                        (document.head || document.documentElement).appendChild(existing);
                    }
                    existing.textContent = cssText;
                } catch (e) {}
            };

            // 6. Lightweight overlay & ad-iframe cleaner (debounced, top frame friendly).
            window.__turboDmCleanOverlays = function() {
                try {
                    var frames = document.querySelectorAll('iframe[src]');
                    for (var f = 0; f < frames.length; f++) {
                        var src = frames[f].getAttribute('src') || '';
                        if (isBlockedUrl(src)) {
                            frames[f].remove();
                            reportBlocked('ad-iframe', src);
                        }
                    }
                    if (window !== window.top) return;
                    var vw = window.innerWidth || 360;
                    var vh = window.innerHeight || 640;
                    var nodes = document.querySelectorAll('div[style*="z-index"], a[style*="z-index"]');
                    for (var i = 0; i < nodes.length && i < 120; i++) {
                        var el = nodes[i];
                        if (el.querySelector && el.querySelector('video, audio, input, textarea, form')) continue;
                        var cs = window.getComputedStyle(el);
                        if (cs.position !== 'fixed' && cs.position !== 'absolute') continue;
                        var z = parseInt(cs.zIndex, 10);
                        if (isNaN(z) || z < 999) continue;
                        var rect = el.getBoundingClientRect();
                        if (rect.width >= vw * 0.75 && rect.height >= vh * 0.5) {
                            var op = parseFloat(cs.opacity);
                            var bg = cs.backgroundColor || '';
                            var transparent = bg === 'rgba(0, 0, 0, 0)' || bg === 'transparent' || op < 0.08;
                            if (transparent && (el.textContent || '').trim().length < 20) {
                                el.style.setProperty('display', 'none', 'important');
                                el.style.setProperty('pointer-events', 'none', 'important');
                                reportBlocked('overlay', el.tagName);
                            }
                        }
                    }
                } catch (e) {}
            };

            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', window.__turboDmCleanOverlays);
            } else {
                window.__turboDmCleanOverlays();
            }
            setInterval(window.__turboDmCleanOverlays, 3000);
        })();
    """
}
