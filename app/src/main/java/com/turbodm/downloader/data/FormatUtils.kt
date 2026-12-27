package com.turbodm.downloader.data

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object FormatUtils {

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIdx = -1
        while (value >= 1024.0 && unitIdx < units.lastIndex) {
            value /= 1024.0
            unitIdx++
        }
        return if (value >= 100.0) {
            String.format(Locale.US, "%.0f %s", value, units[unitIdx])
        } else if (value >= 10.0) {
            String.format(Locale.US, "%.1f %s", value, units[unitIdx])
        } else {
            String.format(Locale.US, "%.2f %s", value, units[unitIdx])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 B/s"
        return "${formatBytes(bytesPerSec)}/s"
    }

    fun formatEta(seconds: Long): String {
        if (seconds < 0L) return "—"
        if (seconds < 60L) return "${seconds}s"
        val mins = seconds / 60L
        val secs = seconds % 60L
        if (mins < 60L) return "${mins}m ${secs}s"
        val hours = mins / 60L
        val remMins = mins % 60L
        return "${hours}h ${remMins}m"
    }

    fun formatPercent(progress: Float): String {
        val pct = (progress.coerceIn(0f, 1f) * 100f)
        return String.format(Locale.US, "%.1f%%", pct)
    }

    fun sanitizeFileName(raw: String, fallback: String = "download.bin"): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        if (cleaned.isBlank()) return fallback
        return if (cleaned.length > 160) {
            val dot = cleaned.lastIndexOf('.')
            if (dot in 1 until cleaned.length && cleaned.length - dot <= 10) {
                val ext = cleaned.substring(dot)
                cleaned.substring(0, 160 - ext.length) + ext
            } else {
                cleaned.substring(0, 160)
            }
        } else {
            cleaned
        }
    }

    fun parseContentDispositionFileName(header: String?): String? {
        if (header.isNullOrBlank()) return null

        // RFC 5987: filename*=UTF-8''encoded%20name.mp4
        val extRegex = Regex("filename\\*\\s*=\\s*([^;]+)", RegexOption.IGNORE_CASE)
        extRegex.find(header)?.groupValues?.getOrNull(1)?.trim()?.let { rawVal ->
            val unquoted = rawVal.trim('"', '\'')
            val parts = unquoted.split("''", limit = 2)
            val encoded = if (parts.size == 2) parts[1] else unquoted
            return try {
                val decoded = URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
                sanitizeFileName(decoded).takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        // Standard: filename="name.mp4" or filename=name.mp4
        val stdRegex = Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
        stdRegex.find(header)?.groupValues?.getOrNull(1)?.trim()?.let { rawName ->
            return sanitizeFileName(rawName).takeIf { it.isNotBlank() }
        }
        return null
    }

    fun inferFileName(
        url: String,
        contentDisposition: String? = null,
        mimeType: String? = null
    ): String {
        parseContentDispositionFileName(contentDisposition)?.let { return it }

        val pathName = try {
            val uri = URI(url)
            val path = uri.path.orEmpty()
            val segment = path.substringAfterLast('/').trim()
            if (segment.isNotBlank()) {
                URLDecoder.decode(segment, StandardCharsets.UTF_8.name())
            } else {
                ""
            }
        } catch (_: Exception) {
            url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        }

        var candidate = sanitizeFileName(pathName, "")
        val extFromMime = extensionForMime(mimeType)
        if (candidate.isBlank()) {
            val host = try {
                URI(url).host?.removePrefix("www.")?.replace('.', '_') ?: "file"
            } catch (_: Exception) {
                "file"
            }
            candidate = "${host}_${System.currentTimeMillis() % 100000}"
            if (extFromMime != null) {
                candidate += ".$extFromMime"
            } else {
                candidate += ".bin"
            }
        } else if (!candidate.contains('.') && extFromMime != null) {
            candidate += ".$extFromMime"
        }
        return sanitizeFileName(candidate)
    }

    /**
     * Strips known trailing video/playlist extensions (including accidental double extensions
     * like `.mp4.ts` or `.m3u8.mp4`) so remuxing and fallback naming never produce `.mp4.ts`.
     */
    fun stripVideoExtension(fileName: String): String {
        var result = sanitizeFileName(fileName, "video")
        val known = listOf(".m3u8", ".mpd", ".mp4", ".ts", ".m4s", ".mkv", ".webm", ".mov")
        var stripped: Boolean
        do {
            stripped = false
            val lower = result.lowercase(Locale.US)
            for (ext in known) {
                if (lower.endsWith(ext) && result.length > ext.length) {
                    result = result.dropLast(ext.length)
                    stripped = true
                    break
                }
            }
        } while (stripped)
        return sanitizeFileName(result, "video")
    }

    fun extensionForMime(mimeType: String?): String? {
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US) ?: return null
        return when (clean) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "video/3gpp" -> "3gp"
            "video/mp2t" -> "ts"
            "audio/mpeg" -> "mp3"
            "audio/mp4", "audio/aac", "audio/x-m4a" -> "m4a"
            "audio/ogg" -> "ogg"
            "audio/flac" -> "flac"
            "audio/wav", "audio/x-wav" -> "wav"
            "application/pdf" -> "pdf"
            "application/msword" -> "doc"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.ms-excel" -> "xls"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "application/vnd.ms-powerpoint" -> "ppt"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            "application/epub+zip" -> "epub"
            "application/zip" -> "zip"
            "application/x-rar-compressed", "application/vnd.rar" -> "rar"
            "application/x-7z-compressed" -> "7z"
            "application/gzip", "application/x-gzip" -> "gz"
            "application/x-tar" -> "tar"
            "application/x-iso9660-image" -> "iso"
            "application/vnd.android.package-archive" -> "apk"
            "application/x-msdownload", "application/x-dosexec", "application/x-executable" -> "exe"
            "application/x-msi" -> "msi"
            "application/x-apple-diskimage" -> "dmg"
            "application/x-debian-package" -> "deb"
            "application/x-rpm" -> "rpm"
            "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "m3u8"
            "application/dash+xml" -> "mpd"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> null
        }
    }

    fun classifyCategory(fileName: String, mimeType: String? = null): DownloadCategory {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()

        return when {
            mime.startsWith("video/") || ext in VIDEO_EXTS -> DownloadCategory.VIDEO
            mime.startsWith("audio/") || ext in AUDIO_EXTS -> DownloadCategory.MUSIC
            mime in PROGRAM_MIMES || ext in PROGRAM_EXTS -> DownloadCategory.PROGRAM
            ext in COMPRESSED_EXTS || mime in COMPRESSED_MIMES -> DownloadCategory.COMPRESSED
            ext in DOC_EXTS || mime in DOC_MIMES || mime.startsWith("text/csv") -> DownloadCategory.DOCUMENT
            else -> DownloadCategory.OTHER
        }
    }

    fun isValidHttpUrl(input: String): Boolean {
        val trimmed = input.trim()
        return (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)) &&
            trimmed.length > 10
    }

    fun extractFirstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val regex = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.trimEnd('.', ',', ')', ']')
    }

    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "wmv", "3gp", "ts", "m4v", "m3u8", "mpd")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma")
    private val PROGRAM_EXTS = setOf("apk", "xapk", "apks", "aab", "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage", "bat", "sh", "bin")
    private val PROGRAM_MIMES = setOf(
        "application/vnd.android.package-archive",
        "application/x-msdownload",
        "application/x-dosexec",
        "application/x-msi",
        "application/x-apple-diskimage",
        "application/x-debian-package",
        "application/x-rpm",
        "application/x-executable"
    )
    private val COMPRESSED_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "iso", "img")
    private val COMPRESSED_MIMES = setOf(
        "application/zip",
        "application/x-rar-compressed",
        "application/vnd.rar",
        "application/x-7z-compressed",
        "application/gzip",
        "application/x-tar",
        "application/x-iso9660-image"
    )
    private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt", "csv", "epub", "mobi", "rtf", "md")
    private val DOC_MIMES = setOf(
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/epub+zip"
    )
}
