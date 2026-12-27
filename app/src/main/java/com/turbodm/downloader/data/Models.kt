package com.turbodm.downloader.data

import java.util.UUID

enum class DownloadStatus {
    QUEUED,
    PROBING,
    DOWNLOADING,
    MERGING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELED
}

enum class DownloadCategory(val label: String) {
    VIDEO("Videos"),
    MUSIC("Music"),
    DOCUMENT("Documents"),
    PROGRAM("Programs"),
    COMPRESSED("Compressed"),
    OTHER("General")
}

enum class SegmentStatus {
    IDLE,
    CONNECTING,
    RECEIVING,
    PAUSED,
    COMPLETED,
    ERROR
}

enum class MediaType(val badge: String, val filterGroup: String) {
    VIDEO("VIDEO", "Videos"),
    AUDIO("AUDIO", "Audio"),
    HLS_MASTER("HLS", "Videos"),
    HLS_MEDIA("HLS", "Videos"),
    DASH("DASH", "Videos"),
    PROGRAM("APP/EXE", "Programs"),
    DOCUMENT("DOC", "Docs"),
    ARCHIVE("ARCHIVE", "Archives")
}

enum class SearchEngine(val label: String, val queryUrlPrefix: String) {
    DUCKDUCKGO("DuckDuckGo", "https://duckduckgo.com/?q="),
    GOOGLE("Google", "https://www.google.com/search?q="),
    BRAVE("Brave", "https://search.brave.com/search?q="),
    STARTPAGE("Startpage", "https://www.startpage.com/sp/search?query=")
}

data class DownloadSegment(
    val id: Int,
    val startByte: Long,
    val endByte: Long, // -1 means open-ended (unknown total length)
    val downloadedBytes: Long = 0L,
    val status: SegmentStatus = SegmentStatus.IDLE,
    val statusMessage: String = "Queued",
    val speedBytesPerSec: Long = 0L,
    val progressOverride: Float = -1f
) {
    val totalBytes: Long
        get() = if (endByte >= startByte) endByte - startByte + 1L else -1L

    val currentOffset: Long
        get() = startByte + downloadedBytes

    val remainingBytes: Long
        get() = if (endByte >= startByte) (endByte - currentOffset + 1L).coerceAtLeast(0L) else -1L

    val progress: Float
        get() = when {
            progressOverride >= 0f -> progressOverride.coerceIn(0f, 1f)
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val finalUrl: String = url,
    val fileName: String,
    val saveDir: String,
    val category: DownloadCategory = DownloadCategory.OTHER,
    val mimeType: String = "application/octet-stream",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val resumable: Boolean = false,
    val etag: String? = null,
    val lastModified: String? = null,
    val maxConnections: Int = 8,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val segments: List<DownloadSegment> = emptyList(),
    val isHls: Boolean = false,
    val hlsTotalSegments: Int = 0,
    val hlsCompletedSegments: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val speedBytesPerSec: Long = 0L,
    val speedLimitKbps: Int = 0,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val exportedUri: String? = null,
    val mergeProgress: Int = -1,
    val mergeStage: String? = null
) {
    val progress: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            isHls && hlsTotalSegments > 0 ->
                (hlsCompletedSegments.toFloat() / hlsTotalSegments.toFloat()).coerceIn(0f, 1f)
            totalBytes > 0L ->
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val etaSeconds: Long
        get() {
            if (speedBytesPerSec <= 0L) return -1L
            if (totalBytes <= 0L) return -1L
            val remaining = (totalBytes - downloadedBytes).coerceAtLeast(0L)
            return remaining / speedBytesPerSec
        }

    val activeConnectionCount: Int
        get() = segments.count {
            it.status == SegmentStatus.CONNECTING || it.status == SegmentStatus.RECEIVING
        }

    val fullPath: String
        get() = "$saveDir/$fileName"
}

data class DetectedMedia(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val fileName: String,
    val mimeType: String,
    val mediaType: MediaType,
    val estimatedSize: Long = -1L,
    val resolution: String? = null,
    val durationSec: Double? = null,
    val sizeChecking: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val sourcePageUrl: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class AppSettings(
    val defaultConnections: Int = 8,
    val maxConcurrentDownloads: Int = 3,
    val wifiOnly: Boolean = false,
    val clipboardDetection: Boolean = true,
    val autoSniffer: Boolean = true,
    val adBlockEnabled: Boolean = true,
    val popupBlockEnabled: Boolean = true,
    val adBlockAllowlist: Set<String> = emptySet(),
    val customBlockedDomains: Set<String> = emptySet(),
    val searchEngine: SearchEngine = SearchEngine.DUCKDUCKGO,
    val desktopMode: Boolean = false,
    val darkTheme: Boolean = true,
    val globalSpeedLimitKbps: Int = 0,
    val defaultUserAgent: String =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
) {
    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    }
}
