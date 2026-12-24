package com.turbodm.downloader.sniffer

import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import java.util.Locale

/**
 * Universal IDM-style web resource sniffer detecting:
 * - Videos & streams (MP4, WebM, MKV, MOV, AVI, FLV, 3GP, M4V, HLS .m3u8, DASH .mpd)
 * - Audio files (MP3, M4A, AAC, FLAC, WAV, OGG, OPUS, WMA)
 * - Executables & installers (APK, XAPK, APKS, EXE, MSI, DMG, PKG, DEB, RPM, AppImage)
 * - Documents & eBooks (PDF, DOC/DOCX, XLS/XLSX, PPT/PPTX, ODT/ODS, EPUB, MOBI, RTF, CSV, TXT)
 * - Archives & disk images (ZIP, RAR, 7Z, TAR, GZ, BZ2, XZ, TGZ, ISO, IMG)
 */
object MediaSniffer {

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
        forceDownload: Boolean = false
    ): DetectedMedia? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        // Skip known ad/tracker URLs completely so ad videos never clutter the grabber list.
        if (AdBlocker.shouldBlockRequest(trimmed, pageUrl = null, enabled = true)) {
            return null
        }

        val lowerUrl = trimmed.lowercase(Locale.US)
        val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')
        val ext = pathOnly.substringAfterLast('.', "").takeIf { it != pathOnly }.orEmpty()

        // Skip individual tiny HLS .ts chunks when the playlist itself is captured.
        if (ext == "ts" && (lowerUrl.contains("seg") || lowerUrl.contains("chunk") || lowerUrl.contains("frag"))) {
            return null
        }
        if (!forceDownload && ext in IGNORED_EXTS) return null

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
     * JavaScript injected into the built-in browser to catch:
     * - HTML5 `<video>`, `<audio>`, and `<source>` elements (with specific page/element titles)
     * - `<a href>` downloadable links (videos, audio, executables, documents, archives) and `<a download>`
     * - Dynamically loaded `fetch()` / `XMLHttpRequest` media & file URLs
     */
    const val INJECTED_SNIFFER_JS = """
        (function() {
            if (window.__turboDmSnifferInstalled) {
                if (window.__turboDmScanDom) window.__turboDmScanDom();
                return;
            }
            window.__turboDmSnifferInstalled = true;

            var downloadExtRe = /\.(mp4|webm|mkv|mov|avi|flv|wmv|m4v|3gp|mp3|m4a|aac|flac|ogg|opus|wav|wma|m3u8|mpd|apk|xapk|apks|aab|exe|msi|dmg|pkg|deb|rpm|appimage|pdf|docx?|xlsx?|pptx?|odt|ods|odp|epub|mobi|rtf|csv|zip|rar|7z|tar|gz|bz2|xz|tgz|iso|img)(\?|#|$)/i;
            var seen = {};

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

            function report(url, mime, title, forcedName) {
                if (!url || typeof url !== 'string') return;
                if (url.startsWith('blob:') || url.startsWith('data:') || url.startsWith('javascript:')) return;
                try {
                    var abs = new URL(url, window.location.href).href;
                    if (seen[abs]) return;
                    seen[abs] = true;
                    if (window.TurboDMBridge && window.TurboDMBridge.onMediaFound) {
                        window.TurboDMBridge.onMediaFound(abs, mime || '', title || bestTitle(null), forcedName || '');
                    }
                } catch (e) {}
            }

            window.__turboDmScanDom = function() {
                try {
                    // 1. HTML5 media players
                    var media = document.querySelectorAll('video, audio');
                    media.forEach(function(el) {
                        var t = bestTitle(el);
                        var m = el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4';
                        if (el.currentSrc) report(el.currentSrc, m, t, '');
                        if (el.src) report(el.src, m, t, '');
                        el.querySelectorAll('source').forEach(function(s) {
                            if (s.src) report(s.src, s.type || '', t, '');
                        });
                    });

                    // 2. Download links for audio, executables, documents, archives, and videos
                    var links = document.querySelectorAll('a[href]');
                    for (var i = 0; i < links.length && i < 600; i++) {
                        var a = links[i];
                        var href = a.href || '';
                        var dlAttr = a.getAttribute('download');
                        if (dlAttr !== null || downloadExtRe.test(href)) {
                            var label = (a.getAttribute('title') || a.textContent || '').trim().slice(0, 90);
                            report(href, '', label || bestTitle(a), dlAttr || '');
                        }
                    }
                } catch (e) {}
            };

            // 3. Hook fetch()
            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function(resource, init) {
                    try {
                        var reqUrl = (typeof resource === 'string') ? resource : (resource && resource.url);
                        if (reqUrl && downloadExtRe.test(reqUrl)) {
                            report(reqUrl, '', bestTitle(null), '');
                        }
                    } catch (e) {}
                    return origFetch.apply(this, arguments).then(function(resp) {
                        try {
                            var ct = (resp.headers && resp.headers.get('content-type')) || '';
                            var cd = (resp.headers && resp.headers.get('content-disposition')) || '';
                            if (/^(video|audio)\//i.test(ct) ||
                                /mpegurl|dash\+xml|pdf|android\.package-archive|msdownload|x-msi|diskimage|debian|zip|rar|7z|octet-stream/i.test(ct) ||
                                /attachment/i.test(cd)) {
                                report(resp.url || '', ct, bestTitle(null), '');
                            }
                        } catch (e) {}
                        return resp;
                    });
                };
            }

            // 4. Hook XMLHttpRequest.open()
            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
                try {
                    if (url && typeof url === 'string' && downloadExtRe.test(url)) {
                        report(url, '', bestTitle(null), '');
                    }
                } catch (e) {}
                return origOpen.apply(this, arguments);
            };

            window.__turboDmScanDom();
            var observer = new MutationObserver(function() {
                window.__turboDmScanDom();
            });
            if (document.documentElement) {
                observer.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src', 'href'] });
            }
            setInterval(window.__turboDmScanDom, 2500);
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
