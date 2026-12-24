package com.turbodm.downloader

import android.app.Application
import com.turbodm.downloader.adblock.FilterListManager
import com.turbodm.downloader.browser.BrowserRepository
import com.turbodm.downloader.data.SettingsRepository
import com.turbodm.downloader.data.TaskRepository
import com.turbodm.downloader.engine.TurboDownloadManager
import com.turbodm.downloader.service.DownloadForegroundService
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class TurboDmApplication : Application() {

    lateinit var httpClient: OkHttpClient
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var taskRepository: TaskRepository
        private set
    lateinit var browserRepository: BrowserRepository
        private set
    lateinit var filterListManager: FilterListManager
        private set
    lateinit var downloadManager: TurboDownloadManager
        private set

    override fun onCreate() {
        super.onCreate()

        httpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        settingsRepository = SettingsRepository(this)
        taskRepository = TaskRepository(File(filesDir, "downloads_queue.json"))
        browserRepository = BrowserRepository(File(filesDir, "browser_data.json"))
        filterListManager = FilterListManager(this, httpClient)
        downloadManager = TurboDownloadManager(
            context = this,
            client = httpClient,
            taskRepository = taskRepository,
            settingsRepository = settingsRepository
        )

        DownloadForegroundService.ensureChannels(this)
    }
}
