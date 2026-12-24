package com.turbodm.downloader.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Atomic JSON-backed repository for download tasks and segment checkpoints.
 * Zero kapt/KSP overhead and fully testable on JVM unit tests.
 */
class TaskRepository(private val storageFile: File) {

    private val lock = Any()

    fun loadAll(): List<DownloadTask> = synchronized(lock) {
        if (!storageFile.exists()) return emptyList()
        return try {
            val content = storageFile.readText(Charsets.UTF_8)
            if (content.isBlank()) return emptyList()
            val array = JSONArray(content)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val task = taskFromJson(array.getJSONObject(i))
                    // Any task that was mid-flight when process died resumes safely as PAUSED.
                    val normalized = when (task.status) {
                        DownloadStatus.DOWNLOADING,
                        DownloadStatus.PROBING,
                        DownloadStatus.MERGING -> task.copy(
                            status = DownloadStatus.PAUSED,
                            speedBytesPerSec = 0L,
                            segments = task.segments.map { seg ->
                                if (seg.status == SegmentStatus.RECEIVING || seg.status == SegmentStatus.CONNECTING) {
                                    seg.copy(
                                        status = SegmentStatus.PAUSED,
                                        statusMessage = "Paused",
                                        speedBytesPerSec = 0L
                                    )
                                } else {
                                    seg
                                }
                            }
                        )
                        else -> task
                    }
                    add(normalized)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAll(tasks: List<DownloadTask>) = synchronized(lock) {
        try {
            storageFile.parentFile?.mkdirs()
            val array = JSONArray()
            tasks.forEach { array.put(taskToJson(it)) }
            val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmpFile.writeText(array.toString(), Charsets.UTF_8)
            if (!tmpFile.renameTo(storageFile)) {
                storageFile.writeText(array.toString(), Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (_: Exception) {
            // Avoid crashing UI/engine on transient disk error
        }
    }

    private fun taskToJson(task: DownloadTask): JSONObject = JSONObject().apply {
        put("id", task.id)
        put("url", task.url)
        put("finalUrl", task.finalUrl)
        put("fileName", task.fileName)
        put("saveDir", task.saveDir)
        put("category", task.category.name)
        put("mimeType", task.mimeType)
        put("totalBytes", task.totalBytes)
        put("downloadedBytes", task.downloadedBytes)
        put("resumable", task.resumable)
        task.etag?.let { put("etag", it) }
        task.lastModified?.let { put("lastModified", it) }
        put("maxConnections", task.maxConnections)
        put("status", task.status.name)
        put("isHls", task.isHls)
        put("hlsTotalSegments", task.hlsTotalSegments)
        put("hlsCompletedSegments", task.hlsCompletedSegments)
        put("speedLimitKbps", task.speedLimitKbps)
        task.errorMessage?.let { put("errorMessage", it) }
        put("createdAt", task.createdAt)
        task.completedAt?.let { put("completedAt", it) }
        task.exportedUri?.let { put("exportedUri", it) }

        val headersObj = JSONObject()
        task.headers.forEach { (k, v) -> headersObj.put(k, v) }
        put("headers", headersObj)

        val segs = JSONArray()
        task.segments.forEach { seg ->
            segs.put(JSONObject().apply {
                put("id", seg.id)
                put("startByte", seg.startByte)
                put("endByte", seg.endByte)
                put("downloadedBytes", seg.downloadedBytes)
                put("status", seg.status.name)
                put("statusMessage", seg.statusMessage)
            })
        }
        put("segments", segs)
    }

    private fun taskFromJson(obj: JSONObject): DownloadTask {
        val headers = mutableMapOf<String, String>()
        obj.optJSONObject("headers")?.let { h ->
            h.keys().forEach { key ->
                headers[key] = h.optString(key)
            }
        }
        val segments = mutableListOf<DownloadSegment>()
        obj.optJSONArray("segments")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                segments.add(
                    DownloadSegment(
                        id = s.getInt("id"),
                        startByte = s.getLong("startByte"),
                        endByte = s.getLong("endByte"),
                        downloadedBytes = s.optLong("downloadedBytes", 0L),
                        status = runCatching { SegmentStatus.valueOf(s.getString("status")) }
                            .getOrDefault(SegmentStatus.IDLE),
                        statusMessage = s.optString("statusMessage", "")
                    )
                )
            }
        }
        return DownloadTask(
            id = obj.getString("id"),
            url = obj.getString("url"),
            finalUrl = obj.optString("finalUrl", obj.getString("url")),
            fileName = obj.getString("fileName"),
            saveDir = obj.getString("saveDir"),
            category = runCatching { DownloadCategory.valueOf(obj.getString("category")) }
                .getOrDefault(DownloadCategory.OTHER),
            mimeType = obj.optString("mimeType", "application/octet-stream"),
            totalBytes = obj.optLong("totalBytes", -1L),
            downloadedBytes = obj.optLong("downloadedBytes", 0L),
            resumable = obj.optBoolean("resumable", false),
            etag = obj.optString("etag").takeIf { it.isNotBlank() },
            lastModified = obj.optString("lastModified").takeIf { it.isNotBlank() },
            maxConnections = obj.optInt("maxConnections", 8),
            status = runCatching { DownloadStatus.valueOf(obj.getString("status")) }
                .getOrDefault(DownloadStatus.PAUSED),
            segments = segments,
            isHls = obj.optBoolean("isHls", false),
            hlsTotalSegments = obj.optInt("hlsTotalSegments", 0),
            hlsCompletedSegments = obj.optInt("hlsCompletedSegments", 0),
            headers = headers,
            speedLimitKbps = obj.optInt("speedLimitKbps", 0),
            errorMessage = obj.optString("errorMessage").takeIf { it.isNotBlank() },
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            completedAt = if (obj.has("completedAt")) obj.optLong("completedAt") else null,
            exportedUri = obj.optString("exportedUri").takeIf { it.isNotBlank() }
        )
    }
}
