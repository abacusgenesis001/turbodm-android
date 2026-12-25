package com.turbodm.downloader.engine

import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.sniffer.AdBlocker
import com.turbodm.downloader.sniffer.MediaSniffer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.Locale

data class ParsedPageResult(
    val pageUrl: String,
    val pageTitle: String,
    val items: List<DetectedMedia>,
    val iframeUrls: List<String> = emptyList(),
    val hint: String? = null
)

/**
 * Extracts all direct videos, HLS/DASH streams, audio tracks, and downloadable files
 * from an HTML webpage URL (supporting `<video>`, `<audio>`, `<source>`, OpenGraph/Twitter meta,
 * JSON-LD `contentUrl`, inline script URLs, `<a href>` download links, and 1-level `<iframe>` embeds).
 */
class PageMediaParser(
    private val client: OkHttpClient,
    private val probe: HttpProbe = HttpProbe(client)
) {

    fun fetchAndParse(
        pageUrl: String,
        headers: Map<String, String> = emptyMap(),
        checkAdBlock: Boolean = true,
        allowlist: Set<String> = emptySet(),
        enrichTopItems: Boolean = true
    ): ParsedPageResult {
        val html = fetchHtml(pageUrl, headers)
            ?: return ParsedPageResult(
                pageUrl = pageUrl,
                pageTitle = pageUrl,
                items = emptyList(),
                hint = "Could not load page HTML (blocked or unreachable)."
            )

        val primary = parseHtml(
            html = html,
            pageUrl = pageUrl,
            headers = headers,
            checkAdBlock = checkAdBlock,
            allowlist = allowlist
        )

        val combined = LinkedHashMap<String, DetectedMedia>()
        primary.items.forEach { combined[it.url] = it }

        // Follow up to 3 non-ad iframe embeds 1 level deep (with Referer & Origin = parent pageUrl).
        val iframeHeaders = headers.toMutableMap().apply {
            put("Referer", pageUrl)
            MediaSniffer.extractOrigin(pageUrl)?.let { put("Origin", it) }
        }
        var hasExternalThirdPartyIframe = false
        for (iframeUrl in primary.iframeUrls.take(3)) {
            if (iframeUrl.contains("youtube.com", ignoreCase = true) ||
                iframeUrl.contains("youtu.be", ignoreCase = true)
            ) {
                hasExternalThirdPartyIframe = true
                continue
            }
            hasExternalThirdPartyIframe = true
            val subHtml = fetchHtml(iframeUrl, iframeHeaders) ?: continue
            val subParsed = parseHtml(
                html = subHtml,
                pageUrl = iframeUrl,
                headers = iframeHeaders,
                checkAdBlock = checkAdBlock,
                allowlist = allowlist
            )
            subParsed.items.forEach { item ->
                if (!combined.containsKey(item.url)) {
                    val labeled = if (item.title.startsWith("file_") && primary.pageTitle.isNotBlank()) {
                        item.copy(title = primary.pageTitle)
                    } else item
                    combined[item.url] = labeled
                }
            }
        }

        // Probe exact file sizes / HLS metadata for the first 10 discovered items.
        val rawItems = combined.values
            .sortedWith(compareBy({ sortPriority(it.mediaType) }, { it.title.lowercase(Locale.US) }))
            .toMutableList()

        if (enrichTopItems && rawItems.isNotEmpty()) {
            val limit = rawItems.size.coerceAtMost(10)
            for (i in 0 until limit) {
                val cur = rawItems[i]
                if (cur.estimatedSize > 0L) continue
                val probed = runCatching { probe.probe(cur.url, cur.headers) }.getOrNull()
                if (probed != null) {
                    val isHls = probed.isHls || cur.mediaType == MediaType.HLS_MASTER || cur.mediaType == MediaType.HLS_MEDIA
                    if (isHls) {
                        val hlsInfo = probeHlsSummary(probed.finalUrl, cur.headers)
                        rawItems[i] = cur.copy(
                            mediaType = MediaType.HLS_MASTER,
                            estimatedSize = hlsInfo?.estimatedBytes ?: cur.estimatedSize,
                            resolution = hlsInfo?.resolution ?: cur.resolution,
                            durationSec = hlsInfo?.durationSec ?: cur.durationSec
                        )
                    } else {
                        rawItems[i] = cur.copy(
                            estimatedSize = if (probed.contentLength > 0L) probed.contentLength else cur.estimatedSize,
                            mimeType = probed.mimeType.ifBlank { cur.mimeType }
                        )
                    }
                }
            }
        }

        val hint = when {
            rawItems.isNotEmpty() -> null
            hasExternalThirdPartyIframe ->
                "No direct video links found in the HTML. This page embeds third-party iframe players or JavaScript streams — try opening it in the Browser tab."
            else ->
                "No direct videos found in the static HTML. Dynamic JavaScript pages can be scanned in the Browser tab."
        }

        return ParsedPageResult(
            pageUrl = pageUrl,
            pageTitle = primary.pageTitle,
            items = rawItems,
            iframeUrls = primary.iframeUrls,
            hint = hint
        )
    }

    private fun fetchHtml(url: String, headers: Map<String, String>): String? {
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                    builder.header(k, v)
                }
            }
            if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                builder.header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
                )
            }
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                if (ct.isNotEmpty() && !ct.contains("html") && !ct.contains("xml") && !ct.contains("text")) {
                    return@use null
                }
                val bytes = resp.body?.source()?.let { src ->
                    src.request(MAX_HTML_BYTES)
                    val available = src.buffer.size.coerceAtMost(MAX_HTML_BYTES)
                    src.buffer.readByteArray(available)
                } ?: return@use null
                String(bytes, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private data class HlsSummary(val estimatedBytes: Long, val resolution: String?, val durationSec: Double)

    private fun probeHlsSummary(url: String, headers: Map<String, String>): HlsSummary? {
        fun getText(u: String): String? = runCatching {
            val b = Request.Builder().url(u)
            headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) b.header(k, v) }
            client.newCall(b.build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        }.getOrNull()

        val root = getText(url) ?: return null
        var parsed = HlsParser.parse(root, url)
        var bandwidth = 0L
        var resolution: String? = null
        if (parsed is HlsPlaylist.Master) {
            val best = parsed.variants.firstOrNull() ?: return null
            bandwidth = best.bandwidth
            resolution = best.resolution
            val sub = getText(best.url) ?: return null
            parsed = HlsParser.parse(sub, best.url)
        }
        val media = parsed as? HlsPlaylist.Media ?: return null
        val duration = media.segments.sumOf { it.durationSec }
        val est = if (bandwidth > 0L && duration > 0.0) ((bandwidth * duration) / 8.0).toLong() else -1L
        return HlsSummary(est, resolution, duration)
    }

    companion object {
        private const val MAX_HTML_BYTES = 1_500_000L // 1.5 MB cap

        private val OG_TITLE_REGEX = Regex(
            """<meta[^>]+(?:property|name)=["'](?:og:title|twitter:title)["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val TITLE_TAG_REGEX = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
        private val META_VIDEO_REGEX = Regex(
            """<meta[^>]+(?:property|name)=["'](?:og:video(?::url|:secure_url)?|twitter:player:stream)["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val MEDIA_SRC_REGEX = Regex(
            """<(?:video|audio|source)[^>]+src=["']([^"']+)["'](?:[^>]+type=["']([^"']+)["'])?""",
            RegexOption.IGNORE_CASE
        )
        private val ANCHOR_HREF_REGEX = Regex(
            """<a[^>]+href=["']([^"']+)["'][^>]*>([\s\S]{0,160}?)</a>""",
            RegexOption.IGNORE_CASE
        )
        private val JSON_LD_URL_REGEX = Regex(
            """"(?:contentUrl|embedUrl|file)"\s*:\s*"(https?:[^"]+)"""",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_MEDIA_URL_REGEX = Regex(
            """https?://[^\s"'<>\\]+?\.(?:mp4|webm|mkv|mov|m3u8|mpd|mp3|m4a|flac|wav|ogg|pdf|zip|rar|7z|apk|exe)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        private val IFRAME_SRC_REGEX = Regex(
            """<iframe[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_TAG_STRIP_REGEX = Regex("""<[^>]+>""")

        fun parseHtml(
            html: String,
            pageUrl: String,
            headers: Map<String, String> = emptyMap(),
            checkAdBlock: Boolean = true,
            allowlist: Set<String> = emptySet()
        ): ParsedPageResult {
            val unescaped = html.replace("\\/", "/")
            val pageTitle = (
                OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?: TITLE_TAG_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?: pageUrl
                )
                .let { decodeHtmlEntities(it).trim() }
                .take(120)

            val found = LinkedHashMap<String, DetectedMedia>()
            val baseHeaders = headers.toMutableMap().apply {
                if (keys.none { it.equals("Referer", ignoreCase = true) }) {
                    put("Referer", pageUrl)
                }
                if (keys.none { it.equals("Origin", ignoreCase = true) }) {
                    MediaSniffer.extractOrigin(pageUrl)?.let { put("Origin", it) }
                }
            }

            fun addCandidate(rawUrl: String, mime: String? = null, title: String? = null, allowDisguised: Boolean = false) {
                val resolved = resolveUrl(pageUrl, decodeHtmlEntities(rawUrl.trim()))
                if (resolved.isBlank() || found.containsKey(resolved)) return
                val detected = MediaSniffer.inspect(
                    url = resolved,
                    mimeType = mime,
                    pageTitle = title?.takeIf { it.isNotBlank() } ?: pageTitle,
                    sourcePageUrl = pageUrl,
                    headers = baseHeaders,
                    allowDisguised = allowDisguised,
                    checkAdBlock = checkAdBlock,
                    allowlist = allowlist
                )
                if (detected != null) {
                    found[detected.url] = detected
                }
            }

            // 1. OpenGraph / Twitter video tags
            META_VIDEO_REGEX.findAll(html).forEach { m ->
                addCandidate(m.groupValues[1], mime = "video/mp4", title = pageTitle, allowDisguised = true)
            }

            // 2. HTML5 <video>, <audio>, <source>
            MEDIA_SRC_REGEX.findAll(html).forEach { m ->
                val src = m.groupValues[1]
                val type = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
                addCandidate(src, mime = type, title = pageTitle, allowDisguised = true)
            }

            // 3. JSON-LD contentUrl / inline JSON file URLs
            JSON_LD_URL_REGEX.findAll(unescaped).forEach { m ->
                addCandidate(m.groupValues[1], title = pageTitle)
            }

            // 4. Direct <a href="..."> download links (with link text as specific title!)
            ANCHOR_HREF_REGEX.findAll(html).forEach { m ->
                val href = m.groupValues[1]
                val label = decodeHtmlEntities(HTML_TAG_STRIP_REGEX.replace(m.groupValues[2], " "))
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(100)
                addCandidate(href, title = label.ifBlank { pageTitle })
            }

            // 5. Raw inline script URLs matching media/archive/doc extensions
            INLINE_MEDIA_URL_REGEX.findAll(unescaped).forEach { m ->
                addCandidate(m.value, title = pageTitle)
            }

            // 6. Embedded non-ad iframes (1-level follow candidates)
            val iframes = LinkedHashSet<String>()
            IFRAME_SRC_REGEX.findAll(html).forEach { m ->
                val resolved = resolveUrl(pageUrl, decodeHtmlEntities(m.groupValues[1].trim()))
                if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
                    val blocked = checkAdBlock && AdBlocker.shouldBlockRequest(
                        requestUrl = resolved,
                        pageUrl = pageUrl,
                        enabled = true,
                        allowlist = allowlist
                    )
                    if (!blocked) {
                        iframes.add(resolved)
                    }
                }
            }

            val sorted = found.values.sortedWith(
                compareBy({ sortPriority(it.mediaType) }, { it.title.lowercase(Locale.US) })
            )
            return ParsedPageResult(
                pageUrl = pageUrl,
                pageTitle = pageTitle,
                items = sorted,
                iframeUrls = iframes.toList()
            )
        }

        private fun resolveUrl(baseUrl: String, candidate: String): String {
            if (candidate.startsWith("http://", ignoreCase = true) ||
                candidate.startsWith("https://", ignoreCase = true)
            ) {
                return candidate
            }
            if (candidate.startsWith("//")) {
                return "https:$candidate"
            }
            return runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrDefault(candidate)
        }

        private fun decodeHtmlEntities(input: String): String = input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#x2F;", "/")

        private fun sortPriority(type: MediaType): Int = when (type) {
            MediaType.HLS_MASTER, MediaType.HLS_MEDIA, MediaType.VIDEO -> 0
            MediaType.DASH -> 1
            MediaType.AUDIO -> 2
            MediaType.PROGRAM -> 3
            MediaType.DOCUMENT -> 4
            MediaType.ARCHIVE -> 5
        }
    }
}
