package com.turbodm.downloader.sniffer

import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import java.util.Locale

/**
 * Detects downloadable video/audio/HLS/DASH streams from browser network requests
 * and injected DOM/XHR/fetch hooks, mirroring Windows IDM's video grabber.
 */
object MediaSniffer {

    private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "mov", "avi", "flv", "3gp", "m4v")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")
    private val IGNORED_EXTS = setOf(
        "js", "mjs", "css", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico",
        "woff", "woff2", "ttf", "otf", "eot", "html", "htm", "xml", "json", "vtt", "srt"
    )
    private val IGNORED_HOST_SNIPPETS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "google-analytics.com",
        "googletagmanager.com",
        "facebook.net",
        "scorecardresearch.com"
    )

    fun inspect(
        url: String,
        mimeType: String? = null,
        pageTitle: String? = null,
        sourcePageUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
        estimatedSize: Long = -1L,
        resolution: String? = null
    ): DetectedMedia? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val lowerUrl = trimmed.lowercase(Locale.US)
        if (IGNORED_HOST_SNIPPETS.any { lowerUrl.contains(it) }) return null

        val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')
        val ext = pathOnly.substringAfterLast('.', "").takeIf { it != pathOnly }.orEmpty()

        // Skip individual tiny HLS .ts chunks when the playlist itself is captured.
        if (ext == "ts" && (lowerUrl.contains("seg") || lowerUrl.contains("chunk") || lowerUrl.contains("frag"))) {
            return null
        }
        if (ext in IGNORED_EXTS) return null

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
            else -> null
        } ?: return null

        val finalMime = cleanMime.ifBlank {
            when (detectedType) {
                MediaType.HLS_MASTER, MediaType.HLS_MEDIA -> "application/vnd.apple.mpegurl"
                MediaType.DASH -> "application/dash+xml"
                MediaType.AUDIO -> "audio/mpeg"
                MediaType.VIDEO -> "video/mp4"
            }
        }

        val inferredName = FormatUtils.inferFileName(trimmed, mimeType = finalMime)
        val cleanPageTitle = pageTitle?.trim()?.takeIf { it.isNotBlank() && it.length <= 120 }
        val displayTitle = cleanPageTitle ?: inferredName
        val fileName = when {
            detectedType == MediaType.HLS_MASTER || detectedType == MediaType.HLS_MEDIA -> {
                val base = FormatUtils.sanitizeFileName(cleanPageTitle ?: inferredName.substringBeforeLast('.'))
                val suffix = if (!resolution.isNullOrBlank()) "_$resolution" else ""
                "$base$suffix.ts"
            }
            cleanPageTitle != null && inferredName.startsWith("file_") -> {
                val fExt = inferredName.substringAfterLast('.', "mp4")
                FormatUtils.sanitizeFileName("$cleanPageTitle.$fExt")
            }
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

    /**
     * JavaScript injected into the built-in browser to catch HTML5 <video>/<audio>/<source>
     * elements as well as dynamically loaded fetch/XHR media playlists (.m3u8/.mpd/.mp4).
     */
    const val INJECTED_SNIFFER_JS = """
        (function() {
            if (window.__turboDmSnifferInstalled) {
                if (window.__turboDmScanDom) window.__turboDmScanDom();
                return;
            }
            window.__turboDmSnifferInstalled = true;

            function report(url, mime, title) {
                if (!url || typeof url !== 'string') return;
                if (url.startsWith('blob:') || url.startsWith('data:')) return;
                try {
                    var abs = new URL(url, window.location.href).href;
                    if (window.TurboDMBridge && window.TurboDMBridge.onMediaFound) {
                        window.TurboDMBridge.onMediaFound(abs, mime || '', title || document.title || '');
                    }
                } catch (e) {}
            }

            function looksLikeMedia(u) {
                if (!u || typeof u !== 'string') return false;
                var l = u.toLowerCase();
                return /\.(mp4|webm|mkv|mov|m4v|3gp|mp3|m4a|aac|flac|ogg|m3u8|mpd)(\?|#|$)/.test(l);
            }

            window.__turboDmScanDom = function() {
                try {
                    var videos = document.querySelectorAll('video, audio');
                    videos.forEach(function(el) {
                        var t = el.getAttribute('title') || document.title || '';
                        if (el.currentSrc) report(el.currentSrc, el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4', t);
                        if (el.src) report(el.src, el.tagName === 'AUDIO' ? 'audio/mpeg' : 'video/mp4', t);
                        el.querySelectorAll('source').forEach(function(s) {
                            if (s.src) report(s.src, s.type || '', t);
                        });
                    });
                } catch (e) {}
            };

            // Hook fetch()
            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function(resource, init) {
                    try {
                        var reqUrl = (typeof resource === 'string') ? resource : (resource && resource.url);
                        if (looksLikeMedia(reqUrl)) {
                            report(reqUrl, '', document.title || '');
                        }
                    } catch (e) {}
                    return origFetch.apply(this, arguments).then(function(resp) {
                        try {
                            var ct = (resp.headers && resp.headers.get('content-type')) || '';
                            if (ct && /^(video|audio)\//i.test(ct) || /mpegurl|dash\+xml/i.test(ct)) {
                                report(resp.url || '', ct, document.title || '');
                            }
                        } catch (e) {}
                        return resp;
                    });
                };
            }

            // Hook XMLHttpRequest.open()
            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
                try {
                    if (looksLikeMedia(url)) {
                        report(url, '', document.title || '');
                    }
                } catch (e) {}
                return origOpen.apply(this, arguments);
            };

            window.__turboDmScanDom();
            var observer = new MutationObserver(function() {
                window.__turboDmScanDom();
            });
            if (document.documentElement) {
                observer.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['src'] });
            }
            setInterval(window.__turboDmScanDom, 2500);
        })();
    """
}
