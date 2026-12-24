package com.turbodm.downloader.browser

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    val url: String = "",
    val title: String = "New Tab",
    val isPrivate: Boolean = false,
    val showHome: Boolean = true,
    val blockedCount: Int = 0,
    val loadProgress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

data class BrowserBookmark(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val addedAt: Long = System.currentTimeMillis()
)

data class HistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis()
)

data class ReaderArticle(
    val title: String,
    val body: String,
    val sourceUrl: String
)

/**
 * Atomic JSON persistence for browser bookmarks and browsing history.
 * Private (incognito) tabs never write into history.
 */
class BrowserRepository(private val storageFile: File) {

    private val lock = Any()

    fun loadBookmarks(): List<BrowserBookmark> = synchronized(lock) {
        val root = readRoot()
        val arr = root.optJSONArray("bookmarks") ?: return defaultBookmarks()
        if (arr.length() == 0) return emptyList()
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    BrowserBookmark(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        title = obj.optString("title", "Bookmark"),
                        url = obj.optString("url"),
                        addedAt = obj.optLong("addedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    fun loadHistory(): List<HistoryEntry> = synchronized(lock) {
        val root = readRoot()
        val arr = root.optJSONArray("history") ?: return emptyList()
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    HistoryEntry(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        title = obj.optString("title", obj.optString("url")),
                        url = obj.optString("url"),
                        visitedAt = obj.optLong("visitedAt", System.currentTimeMillis())
                    )
                )
            }
        }
    }

    fun save(bookmarks: List<BrowserBookmark>, history: List<HistoryEntry>) = synchronized(lock) {
        try {
            storageFile.parentFile?.mkdirs()
            val root = JSONObject()

            val bmArr = JSONArray()
            bookmarks.forEach { bm ->
                bmArr.put(JSONObject().apply {
                    put("id", bm.id)
                    put("title", bm.title)
                    put("url", bm.url)
                    put("addedAt", bm.addedAt)
                })
            }
            root.put("bookmarks", bmArr)

            val hArr = JSONArray()
            history.take(MAX_HISTORY).forEach { entry ->
                hArr.put(JSONObject().apply {
                    put("id", entry.id)
                    put("title", entry.title)
                    put("url", entry.url)
                    put("visitedAt", entry.visitedAt)
                })
            }
            root.put("history", hArr)

            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Avoid crashing browser on transient disk error
        }
    }

    private fun readRoot(): JSONObject {
        if (!storageFile.exists()) return JSONObject()
        return runCatching {
            val txt = storageFile.readText(Charsets.UTF_8)
            if (txt.isBlank()) JSONObject() else JSONObject(txt)
        }.getOrDefault(JSONObject())
    }

    companion object {
        private const val MAX_HISTORY = 300

        fun defaultBookmarks(): List<BrowserBookmark> = listOf(
            BrowserBookmark(title = "Internet Archive Movies", url = "https://archive.org/details/movies"),
            BrowserBookmark(title = "Internet Archive Software", url = "https://archive.org/details/software"),
            BrowserBookmark(title = "Wikimedia Videos", url = "https://commons.wikimedia.org/wiki/Category:Videos"),
            BrowserBookmark(title = "Free Music Archive", url = "https://freemusicarchive.org"),
            BrowserBookmark(title = "Project Gutenberg Books", url = "https://www.gutenberg.org"),
            BrowserBookmark(title = "F-Droid APKs", url = "https://f-droid.org"),
            BrowserBookmark(title = "W3Schools HTML5 Video", url = "https://www.w3schools.com/html/html5_video.asp")
        )
    }
}
