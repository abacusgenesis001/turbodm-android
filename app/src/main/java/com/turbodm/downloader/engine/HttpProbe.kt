package com.turbodm.downloader.engine

import com.turbodm.downloader.data.FormatUtils
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale

data class ProbeResult(
    val finalUrl: String,
    val contentLength: Long,
    val supportsRanges: Boolean,
    val mimeType: String,
    val fileName: String,
    val etag: String?,
    val lastModified: String?,
    val isHls: Boolean
)

class HttpProbe(private val client: OkHttpClient) {

    fun probe(url: String, headers: Map<String, String> = emptyMap()): ProbeResult {
        // First try HEAD (fast, zero body).
        val headResult = runCatching { executeHead(url, headers) }.getOrNull()
        if (headResult != null && headResult.contentLength > 0L && headResult.supportsRanges) {
            return headResult
        }

        // Fall back to GET with Range: bytes=0-0 to verify range support & exact Content-Range length.
        val rangeResult = runCatching { executeRangeProbe(url, headers) }.getOrNull()
        if (rangeResult != null) {
            return rangeResult
        }

        if (headResult != null) {
            return headResult
        }
        throw IOException("Unable to reach server or inspect file headers")
    }

    private fun executeHead(url: String, headers: Map<String, String>): ProbeResult {
        val request = buildRequest(url, headers)
            .head()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val finalUrl = response.request.url.toString()
            val contentLength = response.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
            val acceptRanges = response.header("Accept-Ranges").orEmpty().lowercase(Locale.US)
            val supportsRanges = acceptRanges.contains("bytes")
            val contentType = response.header("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.US)
                .orEmpty()
                .ifBlank { "application/octet-stream" }
            val disposition = response.header("Content-Disposition")
            val fileName = FormatUtils.inferFileName(finalUrl, disposition, contentType)
            val isHls = isHlsResource(finalUrl, contentType)

            return ProbeResult(
                finalUrl = finalUrl,
                contentLength = contentLength,
                supportsRanges = supportsRanges && !isHls,
                mimeType = contentType,
                fileName = fileName,
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified"),
                isHls = isHls
            )
        }
    }

    private fun executeRangeProbe(url: String, headers: Map<String, String>): ProbeResult {
        val request = buildRequest(url, headers)
            .header("Range", "bytes=0-0")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                throw IOException("HTTP ${response.code}")
            }
            val finalUrl = response.request.url.toString()
            val isPartial = response.code == 206
            val contentRange = response.header("Content-Range")
            val totalFromRange = parseContentRangeTotal(contentRange)
            val contentLength = when {
                totalFromRange > 0L -> totalFromRange
                !isPartial -> response.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                else -> -1L
            }
            val contentType = response.header("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.US)
                .orEmpty()
                .ifBlank { "application/octet-stream" }
            val disposition = response.header("Content-Disposition")
            val fileName = FormatUtils.inferFileName(finalUrl, disposition, contentType)
            val isHls = isHlsResource(finalUrl, contentType)

            return ProbeResult(
                finalUrl = finalUrl,
                contentLength = contentLength,
                supportsRanges = isPartial && contentLength > 0L && !isHls,
                mimeType = contentType,
                fileName = fileName,
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified"),
                isHls = isHls
            )
        }
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() &&
                !k.equals("Range", ignoreCase = true) &&
                !k.equals("Accept-Encoding", ignoreCase = true)
            ) {
                builder.header(k, v)
            }
        }
        return builder
    }

    companion object {
        fun parseContentRangeTotal(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            // Example: "bytes 0-0/12345678" or "bytes 0-99/*"
            val totalPart = header.substringAfter('/', "").trim()
            return if (totalPart == "*" || totalPart.isBlank()) -1L else totalPart.toLongOrNull() ?: -1L
        }

        fun isHlsResource(url: String, contentType: String?): Boolean {
            val cleanUrl = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            val cleanType = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
            return cleanUrl.endsWith(".m3u8") ||
                cleanType == "application/vnd.apple.mpegurl" ||
                cleanType == "application/x-mpegurl" ||
                cleanType == "audio/mpegurl"
        }
    }
}
