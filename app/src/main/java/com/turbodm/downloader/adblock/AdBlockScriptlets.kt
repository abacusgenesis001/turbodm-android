package com.turbodm.downloader.adblock

/**
 * Opera / uBlock Origin Lite inspired document-start scriptlets:
 * Runs BEFORE page scripts execute (via WebViewCompat.addDocumentStartJavaScript) so
 * pop-under networks cannot cache original `window.open`, hook clicks, or bypass protection
 * via synthetic `<a target="_blank">.click()` elements.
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
                var stub = {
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
                return stub;
            }

            // 1. Immutable window.open lock (prevents ad scripts from restoring/bypassing pop-unders).
            var safeOpen = function(url, name, specs) {
                if (isBlockedUrl(url) || isCrossSitePopup(url)) {
                    reportBlocked('popup', url || 'about:blank');
                    return makeWindowStub();
                }
                return makeWindowStub();
            };
            try {
                Object.defineProperty(window, 'open', {
                    value: safeOpen,
                    writable: false,
                    configurable: false
                });
            } catch (e) {
                try { window.open = safeOpen; } catch (_) {}
            }

            // 2. Intercept synthetic `<a target="_blank">.click()` pop-unders (top bypass on video sites!).
            try {
                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    var href = this.getAttribute('href') || this.href || '';
                    if (isBlockedUrl(href) || (this.target === '_blank' && isCrossSitePopup(href))) {
                        reportBlocked('synthetic-popup', href);
                        return;
                    }
                    return origAnchorClick.apply(this, arguments);
                };
            } catch (e) {}

            // 3. Guard location.assign / location.replace against scripted ad redirects.
            try {
                var origAssign = window.location.assign.bind(window.location);
                var origReplace = window.location.replace.bind(window.location);
                window.location.assign = function(u) {
                    if (isBlockedUrl(u)) { reportBlocked('redirect', u); return; }
                    return origAssign(u);
                };
                window.location.replace = function(u) {
                    if (isBlockedUrl(u)) { reportBlocked('redirect', u); return; }
                    return origReplace(u);
                };
            } catch (e) {}

            // 4. uBO-style anti-adblock bait neutralization (`nobab` / `set-constant`).
            try {
                window.canRunAds = true;
                window.isAdBlockActive = false;
                window.adblockEnabled = false;
                window.__adblock = false;
                if (!window.adsbygoogle) {
                    window.adsbygoogle = { loaded: true, push: function() {} };
                }
            } catch (e) {}

            // 5. Capture-phase click/auxclick guard blocking hijacked links & sponsored image traps.
            function clickGuard(ev) {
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
                    if (a.target === '_blank' && isCrossSitePopup(href)) {
                        var rel = (a.getAttribute('rel') || '').toLowerCase();
                        var hasVideo = !!(ev.target && ev.target.closest && ev.target.closest('video'));
                        if (hasVideo || rel.indexOf('sponsored') >= 0 || rel.indexOf('nofollow') >= 0) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            ev.stopImmediatePropagation();
                            reportBlocked('click-ad', href);
                            return false;
                        }
                    }
                } catch (e) {}
            }
            document.addEventListener('click', clickGuard, true);
            document.addEventListener('auxclick', clickGuard, true);

            // 6. Helper invoked from Kotlin to inject compiled Opera/uBOL per-site cosmetic CSS.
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

            // 7. Invisible full-screen click-trap overlay destroyer (common over video players).
            window.__turboDmCleanOverlays = function() {
                try {
                    var vw = window.innerWidth || 360;
                    var vh = window.innerHeight || 640;
                    var nodes = document.querySelectorAll('div, a, section, span, iframe');
                    for (var i = 0; i < nodes.length && i < 400; i++) {
                        var el = nodes[i];
                        if (el.tagName === 'IFRAME') {
                            var src = el.getAttribute('src') || '';
                            if (isBlockedUrl(src)) {
                                el.remove();
                                reportBlocked('ad-iframe', src);
                            }
                            continue;
                        }
                        if (el.querySelector && el.querySelector('video, audio, input, textarea, form')) continue;
                        var cs = window.getComputedStyle(el);
                        if (cs.position !== 'fixed' && cs.position !== 'absolute') continue;
                        var z = parseInt(cs.zIndex, 10);
                        if (isNaN(z) || z < 500) continue;
                        var rect = el.getBoundingClientRect();
                        if (rect.width >= vw * 0.7 && rect.height >= vh * 0.45) {
                            var op = parseFloat(cs.opacity);
                            var bg = cs.backgroundColor || '';
                            var transparent = bg === 'rgba(0, 0, 0, 0)' || bg === 'transparent' || op < 0.08;
                            var shortText = (el.textContent || '').trim().length < 24;
                            if (transparent && shortText) {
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
            setInterval(window.__turboDmCleanOverlays, 1500);
        })();
    """
}
