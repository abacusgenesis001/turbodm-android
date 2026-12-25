package com.turbodm.downloader.sniffer

import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import java.net.URI
import java.util.Locale

/**
 * Universal IDM-style web resource sniffer detecting:
 * - Videos & streams (MP4, WebM, MKV, MOV, AVI, FLV, 3GP, M4V, HLS .m3u8, DASH .mpd)
 * - Disguised / extensionless HLS playlists (`#EXTM3U` bounded streaming peek or `application/vnd.apple.mpegurl`)
 * - Extensionless playback streams detected via `Sec-Fetch-Dest: video`/`audio` or `Range: bytes=`
 * - Audio files (MP3, M4A, AAC, FLAC, WAV, OGG, OPUS, WMA)
 * - Executables & installers (APK, XAPK, APKS, EXE, MSI, DMG, PKG, DEB, RPM, AppImage)
 * - Documents & eBooks (PDF, DOC/DOCX, XLS/XLSX, PPT/PPTX, ODT/ODS, EPUB, MOBI, RTF, CSV, TXT)
 * - Archives & disk images (ZIP, RAR, 7Z, TAR, GZ, BZ2, XZ, TGZ, ISO, IMG)
 */
object MediaSniffer {

    /**
     * Extracts the HTTP(S) origin (`scheme://host[:port]`) for forwarding `Origin` alongside
     * `Referer`, omitting default ports (`80` for HTTP, `443` for HTTPS). Returns `null` for
     * non-HTTP(S), blank, or malformed URLs.
     */
    fun extractOrigin(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            val port = uri.port
            val includePort = port != -1 && !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))
            if (includePort) "$scheme://$formattedHost:$port" else "$scheme://$formattedHost"
        }.getOrNull()
    }

    private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "mov", "avi", "flv", "wmv", "3gp", "m4v")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma")
    private val PROGRAM_EXTS = setOf("apk", "xapk", "apks", "aab", "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage", "bat", "sh")
    private val DOCUMENT_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "epub", "mobi", "rtf", "csv")
    private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "iso", "img")

    private val PROGRAM_MIMES = setOf(
        "application/vnd.android.package-archive",
        "application/x-msdownload",
        "application/x-dosexec",
        "application/x-msi",
        "application/x-apple-diskimage",
        "application/x-debian-package",
        "application/x-rpm",
        "application/x-executable",
        "application/x-sh"
    )
    private val DOCUMENT_MIMES = setOf(
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text",
        "application/vnd.oasis.opendocument.spreadsheet",
        "application/epub+zip",
        "application/x-mobipocket-ebook",
        "application/rtf",
        "text/csv"
    )
    private val ARCHIVE_MIMES = setOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/x-rar-compressed",
        "application/vnd.rar",
        "application/x-7z-compressed",
        "application/gzip",
        "application/x-gzip",
        "application/x-tar",
        "application/x-bzip2",
        "application/x-xz",
        "application/x-iso9660-image"
    )

    private val IGNORED_EXTS = setOf(
        "js", "mjs", "css", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico",
        "woff", "woff2", "ttf", "otf", "eot", "html", "htm", "xml", "json", "vtt", "srt"
    )

    fun inspect(
        url: String,
        mimeType: String? = null,
        pageTitle: String? = null,
        sourcePageUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
        estimatedSize: Long = -1L,
        resolution: String? = null,
        suggestedFileName: String? = null,
        forceDownload: Boolean = false,
        allowDisguised: Boolean = false,
        checkAdBlock: Boolean = true,
        allowlist: Set<String> = emptySet()
    ): DetectedMedia? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        // Honor the user's live AdBlock toggle and per-site allowlist (no longer hardcoded!).
        if (checkAdBlock && AdBlocker.shouldBlockRequest(
                requestUrl = trimmed,
                pageUrl = sourcePageUrl,
                enabled = true,
                allowlist = allowlist
            )
        ) {
            return null
        }

        val lowerUrl = trimmed.lowercase(Locale.US)
        val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')
        val lastSegment = pathOnly.substringAfterLast('/')
        val ext = lastSegment.substringAfterLast('.', "").takeIf { it != lastSegment }.orEmpty()

        // Skip individual tiny HLS .ts chunks when the playlist itself is captured.
        if (ext == "ts" && (lowerUrl.contains("seg") || lowerUrl.contains("chunk") || lowerUrl.contains("frag"))) {
            return null
        }
        // Only skip IGNORED_EXTS when we don't have positive MIME/#EXTM3U/Sec-Fetch-Dest proof!
        if (!forceDownload && !allowDisguised && ext in IGNORED_EXTS) return null

        val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()

        val detectedType = when {
            ext == "m3u8" || cleanMime == "application/vnd.apple.mpegurl" ||
                cleanMime == "application/x-mpegurl" || cleanMime == "audio/mpegurl" ->
                MediaType.HLS_MASTER
            ext == "mpd" || cleanMime == "application/dash+xml" ->
                MediaType.DASH
            ext in VIDEO_EXTS || cleanMime.startsWith("video/") ->
                MediaType.VIDEO
            ext in AUDIO_EXTS || cleanMime.startsWith("audio/") ->
                MediaType.AUDIO
            ext in PROGRAM_EXTS || cleanMime in PROGRAM_MIMES ->
                MediaType.PROGRAM
            ext in DOCUMENT_EXTS || cleanMime in DOCUMENT_MIMES ->
                MediaType.DOCUMENT
            ext in ARCHIVE_EXTS || cleanMime in ARCHIVE_MIMES ->
                MediaType.ARCHIVE
            forceDownload -> when {
                suggestedFileName != null -> classifyFromName(suggestedFileName)
                else -> MediaType.ARCHIVE
            }
            else -> null
        } ?: return null

        val finalMime = cleanMime.ifBlank {
            when (detectedType) {
                MediaType.HLS_MASTER, MediaType.HLS_MEDIA -> "application/vnd.apple.mpegurl"
                MediaType.DASH -> "application/dash+xml"
                MediaType.AUDIO -> "audio/mpeg"
                MediaType.VIDEO -> "video/mp4"
                MediaType.PROGRAM -> when (ext) {
                    "apk", "xapk", "apks" -> "application/vnd.android.package-archive"
                    "exe" -> "application/x-msdownload"
                    "msi" -> "application/x-msi"
                    "dmg" -> "application/x-apple-diskimage"
                    "deb" -> "application/x-debian-package"
                    "rpm" -> "application/x-rpm"
                    else -> "application/octet-stream"
                }
                MediaType.DOCUMENT -> when (ext) {
                    "pdf" -> "application/pdf"
                    "epub" -> "application/epub+zip"
                    else -> "application/octet-stream"
                }
                MediaType.ARCHIVE -> when (ext) {
                    "zip" -> "application/zip"
                    "rar" -> "application/vnd.rar"
                    "7z" -> "application/x-7z-compressed"
                    "gz", "tgz" -> "application/gzip"
                    "iso" -> "application/x-iso9660-image"
                    else -> "application/octet-stream"
                }
            }
        }

        val inferredName = suggestedFileName?.takeIf { it.isNotBlank() }
            ?.let { FormatUtils.sanitizeFileName(it) }
            ?: FormatUtils.inferFileName(trimmed, mimeType = finalMime)

        val cleanPageTitle = pageTitle?.trim()?.takeIf { it.isNotBlank() && it.length <= 120 }
        val fileName = when {
            detectedType == MediaType.HLS_MASTER || detectedType == MediaType.HLS_MEDIA -> {
                val base = FormatUtils.sanitizeFileName(cleanPageTitle ?: inferredName.substringBeforeLast('.'))
                val suffix = if (!resolution.isNullOrBlank()) "_$resolution" else ""
                "$base$suffix.mp4"
            }
            detectedType == MediaType.VIDEO && (inferredName.startsWith("file_") || ext in IGNORED_EXTS || ext.isBlank()) -> {
                val base = FormatUtils.sanitizeFileName(cleanPageTitle ?: inferredName.substringBeforeLast('.'))
                "$base.mp4"
            }
            cleanPageTitle != null && inferredName.startsWith("file_") -> {
                val fExt = inferredName.substringAfterLast('.', "bin")
                FormatUtils.sanitizeFileName("$cleanPageTitle.$fExt")
            }
            else -> inferredName
        }

        val displayTitle = when {
            cleanPageTitle != null && (
                detectedType == MediaType.HLS_MASTER ||
                    detectedType == MediaType.HLS_MEDIA ||
                    detectedType == MediaType.VIDEO
                ) -> cleanPageTitle
            else -> inferredName
        }

        return DetectedMedia(
            url = trimmed,
            title = displayTitle,
            fileName = fileName,
            mimeType = finalMime,
            mediaType = detectedType,
            estimatedSize = estimatedSize,
            resolution = resolution,
            headers = headers,
            sourcePageUrl = sourcePageUrl
        )
    }

    private fun classifyFromName(name: String): MediaType {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            ext in VIDEO_EXTS || ext == "m3u8" || ext == "mpd" -> MediaType.VIDEO
            ext in AUDIO_EXTS -> MediaType.AUDIO
            ext in PROGRAM_EXTS -> MediaType.PROGRAM
            ext in DOCUMENT_EXTS -> MediaType.DOCUMENT
            else -> MediaType.ARCHIVE
        }
    }

    /**
     * IDM-style document-start sniffer injected into EVERY frame including cross-origin `<iframe>`
     * players via `WebViewCompat.addDocumentStartJavaScript(..., setOf("*"))`:
     * - Hooks HTML5 `<video>`, `<audio>`, `<source>`, `<a href>` / `<a download>`
     * - Hooks `fetch()` responses with a bounded streaming `#EXTM3U` peek (reads <=64 bytes and cancels)
     * - Hooks `XMLHttpRequest` `load` responses (headers + safe `#EXTM3U` prefix check)
     * - Forwards the iframe's actual `window.location.href` so Kotlin sets `Referer` and `Origin`
     */
    const val INJECTED_SNIFFER_JS = """
        (function() {
            if (window.__turboDmSnifferInstalled) {
                if (window.__turboDmScanDom) window.__turboDmScanDom();
                return;
            }
            window.__turboDmSnifferInstalled = true;

            var downloadExtRe = /\.(mp4|webm|mkv|mov|avi|flv|wmv|m4v|3gp|mp3|m4a|aac|flac|ogg|opus|wav|wma|m3u8|mpd|apk|xapk|apks|aab|exe|msi|dmg|pkg|deb|rpm|appimage|pdf|docx?|xlsx?|pptx?|odt|ods|odp|epub|mobi|rtf|csv|zip|rar|7z|tar|gz|bz2|xz|tgz|iso|img)(\?|#|$)/i;
            var skipPeekRe = /\.(png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|css|js|mjs|ts|m4s|key)(\?|#|$)/i;
            var skipPeekMimeRe = /(html|json|javascript|ecmascript|css|svg|xml|font|woff|wasm)/i;
            var seen = {};

            function startsWithExtM3u(text) {
                if (!text) return false;
                var clean = text.replace(/^\uFEFF/, '').replace(/^\s+/, '');
                return clean.indexOf('#EXTM3U') === 0;
            }

            function shouldPeekResponse(finalUrl, ct, cl) {
                if (!finalUrl) return false;
                if (downloadExtRe.test(finalUrl)) return false;
                if (cl === 0 || (cl > 0 && cl < 7)) return false;
                if (skipPeekMimeRe.test(ct)) return false;
                var isPlaylistHint = /(m3u8|playlist|manifest|master|index)/i.test(finalUrl) || /text\/plain/i.test(ct);
                if (!isPlaylistHint && (skipPeekRe.test(finalUrl) || /^image\//i.test(ct))) return false;
                return true;
            }

            function peekFetchForHls(resp, finalUrl, ct, cl) {
                if (!resp || !resp.ok || resp.bodyUsed || resp.type === 'opaque') return;
                if (!resp.clone || !resp.body || !resp.body.getReader) return;
                if (!shouldPeekResponse(finalUrl, ct, cl)) return;
                var reader = null;
                var timer = null;
                var cancelled = false;
                function stop() {
                    if (timer) { clearTimeout(timer); timer = null; }
                    if (!cancelled && reader) {
                        cancelled = true;
                        try { reader.cancel().catch(function() {}); } catch (e) {}
                    }
                }
                try {
                    var clone = resp.clone();
                    if (!clone.body || !clone.body.getReader) return;
                    reader = clone.body.getReader();
                    timer = setTimeout(stop, 1500);
                    var buf = new Uint8Array(64);
                    var offset = 0;
                    var reads = 0;
                    function decodeSample() {
                        try {
                            if (window.TextDecoder) {
                                return new TextDecoder('utf-8').decode(buf.subarray(0, offset));
                            }
                        } catch (e) {}
                        var out = '';
                        for (var i = 0; i < offset; i++) out += String.fromCharCode(buf[i]);
                        return out;
                    }
                    function pump() {
                        return reader.read().then(function(res) {
                            if (cancelled) return;
                            if (res && res.value && res.value.length) {
                                var take = Math.min(res.value.length, buf.length - offset);
                                for (var i = 0; i < take; i++) buf[offset + i] = res.value[i];
                                offset += take;
                            }
                            reads++;
                            var sample = decodeSample();
                            var stripped = sample.replace(/^\uFEFF/, '').replace(/^\s+/, '');
                            if (stripped.indexOf('#EXTM3U') === 0) {
                                report(finalUrl, 'application/vnd.apple.mpegurl', bestTitle(null), '', true);
                                stop();
                                return;
                            }
                            if ((res && res.done) || offset >= buf.length || stripped.length >= 7 || reads >= 3) {
                                stop();
                                return;
                            }
                            return pump();
                        }).catch(function() {
                            stop();
                        });
                    }
                    pump();
                } catch (e) {
                    stop();
                }
            }

            function bestTitle(el) {
                try {
                    if (el) {
                        var direct = el.getAttribute('title') || el.getAttribute('aria-label') || el.getAttribute('data-title');
                        if (direct && direct.trim().length > 2) return direct.trim().slice(0, 120);
                    }
                    var og = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]');
                    if (og && og.content && og.content.trim().length > 2) return og.content.trim().slice(0, 120);
                    var h1 = document.querySelector('h1');
                    if (h1 && h1.innerText && h1.innerText.trim().length > 2) return h1.innerText.trim().slice(0, 120);
                    return (document.title || '').trim().slice(0, 120);
                } catch (e) {
                    return (document.title || '').trim().slice(0, 120);
                }
            }

            function report(url, mime, title, forcedName, allowDisguised) {
                if (!url || typeof url !== 'string') return;
                if (url.startsWith('blob:') || url.startsWith('data:') || url.startsWith('javascript:')) return;
                try {
                    var abs = new URL(url, window.location.href).href;
                    var key = abs + '|' + (allowDisguised ? '1' : '0');
                    if (seen[key]) return;
                    seen[key] = true;
                    if (window.TurboDMBridge) {
                        if (window.TurboDMBridge.onMediaFoundEx) {
                            window.TurboDMBridge.onMediaFoundEx(
                                abs,
                                mime || '',
                                title || bestTitle(null),
                                forcedName || '',
                                window.location.href || '',
                                !!allowDisguised
                            );
                        } else if (window.TurboDMBridge.onMediaFound) {
                            window.TurboDMBridge.onMediaFound(abs, mime || '', title || bestTitle(null), forcedName || '');
                        }
                    }
                } catch (e) {}
            }

            function isMediaMime(ct, cd) {
                return /^(video|audio)\//i.test(ct) ||
                    /mpegurl|dash\+xml|pdf|android\.package-archive|msdownload|x-msi|diskimage|debian|zip|rar|7z/i.test(ct) ||
                    /attachment/i.test(cd);
            }

            window.__turboDmScanDom = function() {
                try {
                    // 1. HTML5 media players (including inside embedded iframes)
                    var media = document.querySelectorAll('video, audio');
                    media.forEach(function(el) {
                        var t = bestTitle(el);
                        var m = el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4';
                        if (el.currentSrc) report(el.currentSrc, m, t, '', true);
                        if (el.src) report(el.src, m, t, '', true);
                        el.querySelectorAll('source').forEach(function(s) {
                            if (s.src) report(s.src, s.type || m, t, '', true);
                        });
                    });

                    // 2. Download links for videos, audio, executables, documents, archives
                    var links = document.querySelectorAll('a[href]');
                    for (var i = 0; i < links.length && i < 600; i++) {
                        var a = links[i];
                        var href = a.href || '';
                        var dlAttr = a.getAttribute('download');
                        if (dlAttr !== null || downloadExtRe.test(href)) {
                            var label = (a.getAttribute('title') || a.textContent || '').trim().slice(0, 90);
                            report(href, '', label || bestTitle(a), dlAttr || '', dlAttr !== null);
                        }
                    }
                } catch (e) {}
            };

            var lastScanAt = 0;
            var scanTimer = null;
            function scheduleScan() {
                var now = Date.now();
                if (now - lastScanAt >= 1200) {
                    lastScanAt = now;
                    window.__turboDmScanDom();
                } else if (!scanTimer) {
                    scanTimer = setTimeout(function() {
                        scanTimer = null;
                        lastScanAt = Date.now();
                        window.__turboDmScanDom();
                    }, 1200);
                }
            }

            // 3. Lightweight fetch() hook — peeks at most 64 bytes via streaming reader and cancels immediately.
            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function(resource, init) {
                    var reqUrl = '';
                    try {
                        reqUrl = (typeof resource === 'string') ? resource : (resource && resource.url) || '';
                        if (reqUrl && downloadExtRe.test(reqUrl)) {
                            report(reqUrl, '', bestTitle(null), '', false);
                        }
                    } catch (e) {}
                    return origFetch.apply(this, arguments).then(function(resp) {
                        try {
                            var finalUrl = resp.url || reqUrl;
                            var ct = (resp.headers && resp.headers.get('content-type')) || '';
                            var cd = (resp.headers && resp.headers.get('content-disposition')) || '';
                            if (isMediaMime(ct, cd)) {
                                report(finalUrl, ct, bestTitle(null), '', true);
                            } else {
                                var rawCl = resp.headers && resp.headers.get('content-length');
                                var cl = rawCl !== null ? parseInt(rawCl, 10) : -1;
                                if (isNaN(cl)) cl = -1;
                                peekFetchForHls(resp, finalUrl, ct, cl);
                            }
                        } catch (e) {}
                        return resp;
                    });
                };
            }

            // 4. Lightweight XMLHttpRequest hook — checks chunked/unknown-length text playlists safely at load.
            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
                try {
                    this.__turboDmUrl = (typeof url === 'string') ? url : String(url || '');
                    if (this.__turboDmUrl && downloadExtRe.test(this.__turboDmUrl)) {
                        report(this.__turboDmUrl, '', bestTitle(null), '', false);
                    }
                } catch (e) {}
                return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
                var xhr = this;
                try {
                    xhr.addEventListener('load', function() {
                        if (xhr.status < 200 || xhr.status >= 300) return;
                        try {
                            var finalUrl = xhr.responseURL || xhr.__turboDmUrl || '';
                            var ct = xhr.getResponseHeader('content-type') || '';
                            var cd = xhr.getResponseHeader('content-disposition') || '';
                            if (isMediaMime(ct, cd)) {
                                report(finalUrl, ct, bestTitle(null), '', true);
                            } else if ((xhr.responseType === '' || xhr.responseType === 'text') && finalUrl) {
                                var rawCl = xhr.getResponseHeader('content-length');
                                var cl = rawCl !== null ? parseInt(rawCl, 10) : -1;
                                if (isNaN(cl)) cl = -1;
                                if (shouldPeekResponse(finalUrl, ct, cl)) {
                                    var text = xhr.responseText || '';
                                    if (text.length >= 7 && text.length < 524288 && startsWithExtM3u(text.slice(0, 64))) {
                                        report(finalUrl, 'application/vnd.apple.mpegurl', bestTitle(null), '', true);
                                    }
                                }
                            }
                        } catch (e) {}
                    });
                } catch (e) {}
                return origSend.apply(this, arguments);
            };

            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', scheduleScan);
            } else {
                scheduleScan();
            }
            var observer = new MutationObserver(scheduleScan);
            if (document.documentElement) {
                observer.observe(document.documentElement, { childList: true, subtree: true });
            }
            setInterval(scheduleScan, 4000);
        })();
    """

    /**
     * Extracts clean readable article content for Firefox-style Reader Mode.
     */
    const val READER_MODE_EXTRACT_JS = """
        (function() {
            try {
                var article = document.querySelector('article, [role="main"], main');
                var root = article || document.body;
                var title = (document.querySelector('h1') && document.querySelector('h1').innerText) || document.title || 'Article';
                var blocks = root.querySelectorAll('h1, h2, h3, p, li, blockquote');
                var lines = [];
                for (var i = 0; i < blocks.length && lines.length < 250; i++) {
                    var el = blocks[i];
                    var txt = (el.innerText || '').trim();
                    if (txt.length < 25 && el.tagName !== 'H1' && el.tagName !== 'H2' && el.tagName !== 'H3') continue;
                    var prefix = '';
                    if (el.tagName === 'H1' || el.tagName === 'H2') prefix = '## ';
                    else if (el.tagName === 'H3') prefix = '### ';
                    else if (el.tagName === 'LI') prefix = '• ';
                    else if (el.tagName === 'BLOCKQUOTE') prefix = '> ';
                    lines.push(prefix + txt);
                }
                return JSON.stringify({ title: title.trim(), body: lines.join('\n\n') });
            } catch (e) {
                return JSON.stringify({ title: document.title || 'Reader', body: '' });
            }
        })();
    """
}
