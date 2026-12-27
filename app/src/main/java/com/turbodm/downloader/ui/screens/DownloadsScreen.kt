package com.turbodm.downloader.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turbodm.downloader.data.DownloadCategory
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.ui.components.SegmentedProgressBar
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CoralError
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone

private enum class QueueFilter(val label: String) {
    ALL("All"),
    UNFINISHED("Unfinished"),
    COMPLETED("Completed"),
    VIDEO("Videos"),
    MUSIC("Music"),
    DOCUMENT("Docs"),
    PROGRAM("Programs"),
    COMPRESSED("Archives")
}

@Composable
fun DownloadsScreen(
    tasks: List<DownloadTask>,
    totalSpeedBytesPerSec: Long,
    onAddClick: () -> Unit,
    onTaskClick: (DownloadTask) -> Unit,
    onPauseTask: (String) -> Unit,
    onResumeTask: (String) -> Unit,
    onOpenTask: (DownloadTask) -> Unit,
    onDeleteTask: (taskId: String, deleteFile: Boolean) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onClearCompleted: () -> Unit,
    onGoToBrowser: () -> Unit
) {
    var selectedFilter by remember { mutableStateOf(QueueFilter.ALL) }
    var menuExpanded by remember { mutableStateOf(false) }
    var pendingDeleteTask by remember { mutableStateOf<DownloadTask?>(null) }

    pendingDeleteTask?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDeleteTask = null },
            title = { Text("Delete download?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Do you also want to delete \"${target.fileName}\" from your phone's storage (Downloads/TurboDM)?")
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        pendingDeleteTask = null
                        onDeleteTask(target.id, false)
                    }
                ) {
                    Text("List only")
                }
            },
            confirmButton = {
                androidx.compose.material3.Button(
                    onClick = {
                        pendingDeleteTask = null
                        onDeleteTask(target.id, true)
                    }
                ) {
                    Text("Delete from device")
                }
            }
        )
    }

    val filtered = remember(tasks, selectedFilter) {
        when (selectedFilter) {
            QueueFilter.ALL -> tasks
            QueueFilter.UNFINISHED -> tasks.filter { it.status != DownloadStatus.COMPLETED }
            QueueFilter.COMPLETED -> tasks.filter { it.status == DownloadStatus.COMPLETED }
            QueueFilter.VIDEO -> tasks.filter { it.category == DownloadCategory.VIDEO }
            QueueFilter.MUSIC -> tasks.filter { it.category == DownloadCategory.MUSIC }
            QueueFilter.DOCUMENT -> tasks.filter { it.category == DownloadCategory.DOCUMENT }
            QueueFilter.PROGRAM -> tasks.filter { it.category == DownloadCategory.PROGRAM }
            QueueFilter.COMPRESSED -> tasks.filter { it.category == DownloadCategory.COMPRESSED }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar with live aggregate speed counter
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text(
                                "TurboDM",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                "Multi-part download queue",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text(
                                    text = "↓ ${FormatUtils.formatSpeed(totalSpeedBytesPerSec)}",
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                            Box {
                                IconButton(onClick = { menuExpanded = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "Queue options")
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Resume all") },
                                        leadingIcon = { Icon(Icons.Default.PlayArrow, null) },
                                        onClick = { menuExpanded = false; onResumeAll() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Pause all") },
                                        leadingIcon = { Icon(Icons.Default.Pause, null) },
                                        onClick = { menuExpanded = false; onPauseAll() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Clear completed") },
                                        leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                                        onClick = { menuExpanded = false; onClearCompleted() }
                                    )
                                }
                            }
                        }
                    }

                    // IDM-style category filter strip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QueueFilter.entries.forEach { filter ->
                            FilterChip(
                                selected = selectedFilter == filter,
                                onClick = { selectedFilter = filter },
                                label = { Text(filter.label, fontSize = 12.sp) }
                            )
                        }
                    }
                }
            }

            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                        modifier = Modifier.size(64.dp)
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = if (tasks.isEmpty()) "No downloads yet" else "No files in ${selectedFilter.label}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Tap + to paste a download link, share from Chrome, or open the Browser tab to automatically grab videos from websites.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(16.dp))
                    Surface(
                        onClick = onGoToBrowser,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            "Open Video Browser",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { task ->
                        DownloadTaskCard(
                            task = task,
                            onClick = { onTaskClick(task) },
                            onPause = { onPauseTask(task.id) },
                            onResume = { onResumeTask(task.id) },
                            onOpen = { onOpenTask(task) },
                            onDelete = { pendingDeleteTask = task }
                        )
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = onAddClick,
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(18.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Add download")
        }
    }
}

@Composable
private fun DownloadTaskCard(
    task: DownloadTask,
    onClick: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onOpen: () -> Unit,
    onDelete: () -> Unit
) {
    val categoryIcon = when (task.category) {
        DownloadCategory.VIDEO -> Icons.Default.VideoFile
        DownloadCategory.MUSIC -> Icons.Default.AudioFile
        DownloadCategory.DOCUMENT -> Icons.Default.Description
        DownloadCategory.PROGRAM -> Icons.Default.Terminal
        DownloadCategory.COMPRESSED -> Icons.Default.FolderZip
        DownloadCategory.OTHER -> Icons.Default.InsertDriveFile
    }

    val statusColor = when (task.status) {
        DownloadStatus.COMPLETED -> EmeraldDone
        DownloadStatus.PAUSED -> AmberPause
        DownloadStatus.FAILED -> CoralError
        else -> CyanPrimary
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = categoryIcon,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.fileName,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = when (task.status) {
                                DownloadStatus.DOWNLOADING -> "${FormatUtils.formatPercent(task.progress)} • ${FormatUtils.formatSpeed(task.speedBytesPerSec)}"
                                DownloadStatus.PROBING -> "Probing server..."
                                DownloadStatus.MERGING -> {
                                    val stage = task.mergeStage ?: "Finalizing file"
                                    if (task.mergeProgress in 0..100) {
                                        "$stage... ${task.mergeProgress}%"
                                    } else {
                                        "$stage..."
                                    }
                                }
                                DownloadStatus.QUEUED -> "Queued"
                                DownloadStatus.PAUSED -> "Paused • ${FormatUtils.formatPercent(task.progress)}"
                                DownloadStatus.COMPLETED -> "Completed"
                                DownloadStatus.FAILED -> "Failed"
                                DownloadStatus.CANCELED -> "Canceled"
                            },
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            color = statusColor
                        )
                        if (task.status == DownloadStatus.DOWNLOADING && task.etaSeconds >= 0) {
                            Text(
                                text = "ETA ${FormatUtils.formatEta(task.etaSeconds)}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                when (task.status) {
                    DownloadStatus.DOWNLOADING,
                    DownloadStatus.PROBING,
                    DownloadStatus.QUEUED -> {
                        IconButton(onClick = onPause) {
                            Icon(Icons.Default.Pause, contentDescription = "Pause")
                        }
                    }
                    DownloadStatus.COMPLETED -> {
                        IconButton(onClick = onOpen) {
                            Icon(Icons.Default.OpenInNew, contentDescription = "Open", tint = EmeraldDone)
                        }
                    }
                    DownloadStatus.FAILED -> {
                        IconButton(onClick = onResume) {
                            Icon(Icons.Default.Refresh, contentDescription = "Retry", tint = CoralError)
                        }
                    }
                    else -> {
                        IconButton(onClick = onResume) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Resume", tint = CyanPrimary)
                        }
                    }
                }
            }

            SegmentedProgressBar(
                segments = task.segments,
                totalBytes = task.totalBytes,
                overallProgress = task.progress,
                status = task.status,
                height = 10.dp,
                isHls = task.isHls
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (task.isHls && task.hlsTotalSegments > 0 && task.status != DownloadStatus.COMPLETED) {
                        "${FormatUtils.formatBytes(task.downloadedBytes)} • ${task.hlsCompletedSegments}/${task.hlsTotalSegments} chunks"
                    } else if (task.totalBytes > 0) {
                        "${FormatUtils.formatBytes(task.downloadedBytes)} / ${FormatUtils.formatBytes(task.totalBytes)}"
                    } else {
                        FormatUtils.formatBytes(task.downloadedBytes)
                    },
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val partCount = if (task.segments.isNotEmpty()) task.segments.size else task.maxConnections
                    Text(
                        text = if (task.isHls) "HLS • ${task.maxConnections} threads" else "$partCount parts",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED || task.status == DownloadStatus.COMPLETED) {
                        Icon(
                            Icons.Default.DeleteOutline,
                            contentDescription = "Delete",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable(onClick = onDelete)
                        )
                    }
                }
            }
        }
    }
}
