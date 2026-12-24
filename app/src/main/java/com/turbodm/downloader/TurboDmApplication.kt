package com.turbodm.downloader

import android.app.Application
import com.turbodm.downloader.adblock.FilterListManager
import com.turbodm.downloader.browser.BrowserRepository
import com.turbodm.downloader.data.SettingsRepository
import com.turbodm.downloader.data.TaskRepository
import com.turbodm.downloader.engine.TurboDownloadManager
import com.turbodm.downloader.service.DownloadForegroundService
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.util.concurrent.TimeUnit

class TurboDmApplication : Application() {

    lateinit var httpClient: OkHttpClient
        private set
    lateinit var downloadHttpClient: OkHttpClient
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

        val generalDispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        httpClient = OkHttpClient.Builder()
            .dispatcher(generalDispatcher)
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        // Dedicated download client forcing HTTP/1.1 + high per-host limit so every segment
        // opens its own parallel TCP socket (like Windows IDM) instead of queuing on OkHttp's
        // default maxRequestsPerHost=5 or multiplexing onto a single throttled HTTP/2 socket.
        val downloadDispatcher = Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 32
        }
        downloadHttpClient = OkHttpClient.Builder()
            .dispatcher(downloadDispatcher)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(64, 5, TimeUnit.MINUTES))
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
            client = downloadHttpClient,
            taskRepository = taskRepository,
            settingsRepository = settingsRepository
        )

        DownloadForegroundService.ensureChannels(this)
    }
}
