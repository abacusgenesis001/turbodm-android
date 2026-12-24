package com.turbodm.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.service.MediaStoreExporter
import com.turbodm.downloader.ui.components.AddDownloadDialog
import com.turbodm.downloader.ui.components.DetectedMediaSheet
import com.turbodm.downloader.ui.components.DownloadDetailSheet
import com.turbodm.downloader.ui.screens.BrowserScreen
import com.turbodm.downloader.ui.screens.DownloadsScreen
import com.turbodm.downloader.ui.screens.SettingsScreen
import com.turbodm.downloader.ui.theme.TurboDmTheme
import kotlinx.coroutines.launch

private data class PendingAddRequest(
    val url: String = "",
    val fileName: String = "",
    val mimeType: String? = null,
    val contentLength: Long = -1L,
    val headers: Map<String, String> = emptyMap()
)

class MainActivity : ComponentActivity() {

    private var lastClipboardUrl: String? = null
    private var incomingRequest = mutableStateOf<PendingAddRequest?>(null)
    private var pendingBrowserUrl = mutableStateOf<String?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* graceful no-op */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRuntimePermissionsIfNeeded()
        handleIncomingIntent(intent)

        val app = application as TurboDmApplication

        setContent {
            val settings by app.settingsRepository.settings.collectAsState()
            val tasks by app.downloadManager.tasks.collectAsState()
            val totalSpeed by app.downloadManager.totalSpeedBytesPerSec.collectAsState()
            val detectedMedia by app.downloadManager.detectedMedia.collectAsState()

            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()

            var selectedTab by remember { mutableIntStateOf(0) }
            var selectedTaskId by remember { mutableStateOf<String?>(null) }
            var showMediaSheet by remember { mutableStateOf(false) }

            val activeCount = tasks.count {
                it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.PROBING ||
                    it.status == DownloadStatus.QUEUED
            }

            // Offer copied URL automatically if clipboard detection is enabled.
            LaunchedEffect(Unit) {
                if (settings.clipboardDetection && incomingRequest.value == null) {
                    checkClipboardUrl()?.let { clipUrl ->
                        val res = snackbarHostState.showSnackbar(
                            message = "Copied link detected",
                            actionLabel = "Download",
                            duration = SnackbarDuration.Long
                        )
                        if (res == SnackbarResult.ActionPerformed) {
                            incomingRequest.value = PendingAddRequest(url = clipUrl)
                        }
                    }
                }
            }

            TurboDmTheme(darkTheme = settings.darkTheme) {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (activeCount > 0) {
                                                Badge { Text("$activeCount") }
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Default.Download, contentDescription = "Downloads")
                                    }
                                },
                                label = { Text("Downloads") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = {
                                    BadgedBox(
                                        badge = {
                                            if (detectedMedia.isNotEmpty()) {
                                                Badge { Text("${detectedMedia.size}") }
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Default.Language, contentDescription = "Browser")
                                    }
                                },
                                label = { Text("Browser") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                label = { Text("Settings") }
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        // Keep BrowserScreen mounted so switching tabs never interrupts playback/sniffing.
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .alpha(if (selectedTab == 1) 1f else 0f)
                                .zIndex(if (selectedTab == 1) 1f else 0f)
                        ) {
                            BrowserScreen(
                                isVisible = selectedTab == 1,
                                settings = settings,
                                browserRepository = app.browserRepository,
                                filterListManager = app.filterListManager,
                                detectedMedia = detectedMedia,
                                pendingExternalUrl = pendingBrowserUrl.value,
                                onExternalUrlConsumed = { pendingBrowserUrl.value = null },
                                onUpdateSettings = { transform -> app.settingsRepository.update(transform) },
                                onMediaDetected = { media ->
                                    app.downloadManager.recordDetectedMedia(media)
                                },
                                onDownloadIntercepted = { url, fileName, mimeType, length, headers ->
                                    incomingRequest.value = PendingAddRequest(
                                        url = url,
                                        fileName = fileName.orEmpty(),
                                        mimeType = mimeType,
                                        contentLength = length,
                                        headers = headers
                                    )
                                },
                                onOpenDetectedSheet = { showMediaSheet = true }
                            )
                        }

                        if (selectedTab == 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                                    .zIndex(2f)
                            ) {
                                DownloadsScreen(
                                    tasks = tasks,
                                    totalSpeedBytesPerSec = totalSpeed,
                                    onAddClick = { incomingRequest.value = PendingAddRequest() },
                                    onTaskClick = { selectedTaskId = it.id },
                                    onPauseTask = { app.downloadManager.pause(it) },
                                    onResumeTask = { app.downloadManager.startOrResume(it) },
                                    onOpenTask = { openTaskFile(it) },
                                    onDeleteTask = { id, deleteFile ->
                                        app.downloadManager.removeTask(id, deleteFile = deleteFile)
                                        scope.launch {
                                            snackbarHostState.showSnackbar(
                                                if (deleteFile) "Deleted from device storage" else "Removed from list"
                                            )
                                        }
                                    },
                                    onPauseAll = { app.downloadManager.pauseAll() },
                                    onResumeAll = { app.downloadManager.resumeAll() },
                                    onClearCompleted = { app.downloadManager.clearCompleted() },
                                    onGoToBrowser = { selectedTab = 1 }
                                )
                            }
                        }

                        if (selectedTab == 2) {
                            val activeRules by app.filterListManager.totalRules.collectAsState()
                            val updatingRules by app.filterListManager.isUpdating.collectAsState()
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                                    .zIndex(2f)
                            ) {
                                SettingsScreen(
                                    settings = settings,
                                    activeAdBlockRules = activeRules,
                                    isUpdatingAdBlock = updatingRules,
                                    onUpdateAdBlockLists = {
                                        scope.launch {
                                            val count = app.filterListManager.updateAllLists()
                                            snackbarHostState.showSnackbar("AdBlock updated: $count rules active")
                                        }
                                    },
                                    onUpdate = { transform -> app.settingsRepository.update(transform) },
                                    onClearCompleted = {
                                        app.downloadManager.clearCompleted()
                                        scope.launch {
                                            snackbarHostState.showSnackbar("Completed downloads cleared")
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // Add Download Dialog (IDM file info + Webpage Video Parser)
                val addReq = incomingRequest.value
                if (addReq != null) {
                    AddDownloadDialog(
                        initialUrl = addReq.url,
                        initialFileName = addReq.fileName,
                        defaultConnections = settings.defaultConnections,
                        headers = addReq.headers,
                        onParseUrl = { url, hdrs, status ->
                            app.downloadManager.parseUrlForDialog(url, hdrs, status)
                        },
                        onConfirm = { url, fileName, connections, startNow, probed ->
                            val isHls = probed?.isHls == true ||
                                com.turbodm.downloader.engine.HttpProbe.isHlsResource(url, probed?.mimeType ?: addReq.mimeType)
                            app.downloadManager.enqueue(
                                url = url,
                                fileName = fileName,
                                maxConnections = connections,
                                headers = addReq.headers,
                                mimeType = probed?.mimeType ?: addReq.mimeType,
                                knownSize = probed?.contentLength ?: addReq.contentLength,
                                isHls = isHls,
                                startImmediately = startNow
                            )
                            incomingRequest.value = null
                            selectedTab = 0
                        },
                        onDownloadBatch = { items, connections ->
                            items.forEach { item ->
                                val isHls = item.mediaType == MediaType.HLS_MASTER ||
                                    item.mediaType == MediaType.HLS_MEDIA
                                app.downloadManager.enqueue(
                                    url = item.url,
                                    fileName = item.fileName,
                                    maxConnections = connections,
                                    headers = item.headers,
                                    mimeType = item.mimeType,
                                    knownSize = item.estimatedSize,
                                    isHls = isHls,
                                    startImmediately = true
                                )
                            }
                            incomingRequest.value = null
                            selectedTab = 0
                            scope.launch {
                                snackbarHostState.showSnackbar("Queued ${items.size} download(s)")
                            }
                        },
                        onOpenInBrowser = { targetUrl ->
                            incomingRequest.value = null
                            pendingBrowserUrl.value = targetUrl
                            selectedTab = 1
                        },
                        onDismiss = { incomingRequest.value = null }
                    )
                }

                // Live Download Detail Window (IDM progress map + connections table)
                val detailTask = selectedTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
                if (detailTask != null) {
                    DownloadDetailSheet(
                        task = detailTask,
                        onPause = { app.downloadManager.pause(detailTask.id) },
                        onResume = { app.downloadManager.startOrResume(detailTask.id) },
                        onOpen = { openTaskFile(detailTask) },
                        onShare = { shareTaskFile(detailTask) },
                        onDelete = { deleteFile ->
                            app.downloadManager.removeTask(detailTask.id, deleteFile)
                            selectedTaskId = null
                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    if (deleteFile) "Deleted from device storage" else "Removed from list"
                                )
                            }
                        },
                        onSetSpeedLimit = { kbps ->
                            app.downloadManager.setTaskSpeedLimit(detailTask.id, kbps)
                        },
                        onDismiss = { selectedTaskId = null }
                    )
                }

                // Detected Media Sheet (IDM "Download this video" panel)
                if (showMediaSheet) {
                    DetectedMediaSheet(
                        mediaList = detectedMedia,
                        onFetchHlsVariants = { media ->
                            app.downloadManager.fetchHlsVariants(media.url, media.headers)
                        },
                        onDownloadMedia = { media, overrideUrl, overrideName ->
                            val isHls = media.mediaType == MediaType.HLS_MASTER ||
                                media.mediaType == MediaType.HLS_MEDIA
                            app.downloadManager.enqueue(
                                url = overrideUrl ?: media.url,
                                fileName = overrideName ?: media.fileName,
                                headers = media.headers,
                                mimeType = media.mimeType,
                                knownSize = media.estimatedSize,
                                isHls = isHls,
                                startImmediately = true
                            )
                            showMediaSheet = false
                            selectedTab = 0
                            scope.launch {
                                snackbarHostState.showSnackbar("Added ${overrideName ?: media.fileName}")
                            }
                        },
                        onClearAll = { app.downloadManager.clearDetectedMedia() },
                        onDismiss = { showMediaSheet = false }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val url = FormatUtils.extractFirstUrl(text)
                if (url != null) {
                    incomingRequest.value = PendingAddRequest(url = url)
                }
            }
            Intent.ACTION_VIEW -> {
                val url = intent.dataString
                if (!url.isNullOrBlank() && FormatUtils.isValidHttpUrl(url)) {
                    incomingRequest.value = PendingAddRequest(
                        url = url,
                        mimeType = intent.type
                    )
                }
            }
        }
    }

    private fun checkClipboardUrl(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return null
        val url = FormatUtils.extractFirstUrl(text) ?: return null
        if (url == lastClipboardUrl) return null
        lastClipboardUrl = url
        return url
    }

    private fun openTaskFile(task: com.turbodm.downloader.data.DownloadTask) {
        val intent = MediaStoreExporter.buildOpenIntent(this, task)
        if (intent == null) {
            Toast.makeText(this, "File not found on storage", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No app available to open this file type", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareTaskFile(task: com.turbodm.downloader.data.DownloadTask) {
        val intent = MediaStoreExporter.buildShareIntent(this, task) ?: return
        try {
            startActivity(Intent.createChooser(intent, "Share ${task.fileName}"))
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to share file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
