package com.turbodm.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.turbodm.downloader.MainActivity
import com.turbodm.downloader.R
import com.turbodm.downloader.TurboDmApplication
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as TurboDmApplication
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                app.downloadManager.pauseAll()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_RESUME_ALL -> {
                app.downloadManager.resumeAll()
            }
        }

        ensureChannels(this)
        val initial = buildActiveNotification(emptyList(), 0L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_ACTIVE,
                initial,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID_ACTIVE, initial)
        }

        startMonitoring(app)
        return START_STICKY
    }

    private fun startMonitoring(app: TurboDmApplication) {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            while (isActive) {
                val tasks = app.downloadManager.tasks.value
                val active = tasks.filter {
                    it.status == DownloadStatus.DOWNLOADING ||
                        it.status == DownloadStatus.PROBING ||
                        it.status == DownloadStatus.MERGING ||
                        it.status == DownloadStatus.QUEUED
                }
                if (active.isEmpty()) {
                    stopSelfCleanly()
                    break
                }
                val totalSpeed = app.downloadManager.totalSpeedBytesPerSec.value
                nm.notify(NOTIFICATION_ID_ACTIVE, buildActiveNotification(active, totalSpeed))
                delay(700L)
            }
        }
    }

    private fun buildActiveNotification(active: List<DownloadTask>, totalSpeed: Long): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadForegroundService::class.java).apply { action = ACTION_PAUSE_ALL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when {
            active.isEmpty() -> "Preparing downloads..."
            active.size == 1 -> active.first().fileName
            else -> "Downloading ${active.size} files"
        }

        val overallProgress = if (active.size == 1) {
            (active.first().progress * 100f).toInt().coerceIn(0, 100)
        } else {
            val totalKnown = active.sumOf { if (it.totalBytes > 0) it.totalBytes else 0L }
            val dlKnown = active.sumOf { if (it.totalBytes > 0) it.downloadedBytes else 0L }
            if (totalKnown > 0) ((dlKnown * 100L) / totalKnown).toInt().coerceIn(0, 100) else -1
        }

        val contentText = buildString {
            append(FormatUtils.formatSpeed(totalSpeed))
            if (active.size == 1) {
                val t = active.first()
                append(" • ")
                if (t.isHls && t.hlsTotalSegments > 0) {
                    append("${t.hlsCompletedSegments}/${t.hlsTotalSegments} chunks")
                } else {
                    append(FormatUtils.formatBytes(t.downloadedBytes))
                    if (t.totalBytes > 0) append(" / ${FormatUtils.formatBytes(t.totalBytes)}")
                }
                if (t.activeConnectionCount > 0) {
                    append(" • ${t.activeConnectionCount} parts")
                }
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(100, overallProgress.coerceAtLeast(0), overallProgress < 0)
            .addAction(android.R.drawable.ic_media_pause, "Pause All", pauseIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun stopSelfCleanly() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ACTIVE = "turbodm_active"
        const val CHANNEL_COMPLETED = "turbodm_completed"
        private const val NOTIFICATION_ID_ACTIVE = 1001
        private const val ACTION_PAUSE_ALL = "com.turbodm.action.PAUSE_ALL"
        private const val ACTION_RESUME_ALL = "com.turbodm.action.RESUME_ALL"

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ACTIVE,
                        context.getString(R.string.notification_channel_active),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = context.getString(R.string.notification_channel_active_desc)
                        setShowBadge(false)
                    }
                )
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_COMPLETED,
                        context.getString(R.string.notification_channel_completed),
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = context.getString(R.string.notification_channel_completed_desc)
                    }
                )
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Ignore if background launch restricted on older OEM ROMs
            }
        }

        fun notifyCompleted(context: Context, task: DownloadTask) {
            try {
                ensureChannels(context)
                val openIntent = MediaStoreExporter.buildOpenIntent(context, task)
                    ?: Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                val pending = PendingIntent.getActivity(
                    context,
                    task.id.hashCode(),
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notification = NotificationCompat.Builder(context, CHANNEL_COMPLETED)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Download complete")
                    .setContentText("${task.fileName} (${FormatUtils.formatBytes(task.downloadedBytes)})")
                    .setAutoCancel(true)
                    .setContentIntent(pending)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build()
                nm.notify(task.id.hashCode(), notification)
            } catch (_: Exception) {
                // Never crash app if notification permission denied or OEM restricts PendingIntent
            }
        }
    }
}
