package com.turbodm.downloader

import com.turbodm.downloader.browser.BrowserBookmark
import com.turbodm.downloader.browser.BrowserRepository
import com.turbodm.downloader.browser.HistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BrowserRepositoryTest {

    @Test
    fun defaultBookmarks_populatedOnFreshInstall() {
        val dir = Files.createTempDirectory("turbodm_browser_test").toFile()
        try {
            val repo = BrowserRepository(File(dir, "browser_data.json"))
            val defaults = repo.loadBookmarks()
            assertTrue(defaults.isNotEmpty())
            assertTrue(defaults.any { it.url.contains("archive.org") })
            assertTrue(repo.loadHistory().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveAndLoad_roundTripsBookmarksAndHistory() {
        val dir = Files.createTempDirectory("turbodm_browser_test2").toFile()
        try {
            val repo = BrowserRepository(File(dir, "browser_data.json"))
            val bms = listOf(
                BrowserBookmark(title = "Docs", url = "https://example.org/docs"),
                BrowserBookmark(title = "Videos", url = "https://example.org/videos")
            )
            val hist = listOf(
                HistoryEntry(title = "Example Page", url = "https://example.org/page1")
            )
            repo.save(bms, hist)

            val loadedBms = repo.loadBookmarks()
            val loadedHist = repo.loadHistory()
            assertEquals(2, loadedBms.size)
            assertEquals("Docs", loadedBms[0].title)
            assertEquals(1, loadedHist.size)
            assertEquals("https://example.org/page1", loadedHist[0].url)
        } finally {
            dir.deleteRecursively()
        }
    }
}
