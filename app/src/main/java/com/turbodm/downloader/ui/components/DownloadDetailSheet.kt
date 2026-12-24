package com.turbodm.downloader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.SegmentStatus
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CoralError
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone

/**
 * Windows IDM-inspired live download status window showing metadata, visual segment map,
 * speed limiter presets, and the per-connection status table.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadDetailSheet(
    task: DownloadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: (deleteFile: Boolean) -> Unit,
    onSetSpeedLimit: (limitKbps: Int) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var confirmDelete by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }

    if (confirmDelete) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete download?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Choose whether to also permanently delete \"${task.fileName}\" from your phone's storage (Downloads/TurboDM).")
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete(false)
                    }
                ) {
                    Text("List only")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        onDelete(true)
                    }
                ) {
                    Text("Delete from device")
                }
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = task.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = task.finalUrl,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Signature IDM multi-part bar
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${FormatUtils.formatPercent(task.progress)} • ${task.status.name}",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor(task.status)
                    )
                    Text(
                        text = FormatUtils.formatSpeed(task.speedBytesPerSec),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                SegmentedProgressBar(
                    segments = task.segments,
                    totalBytes = task.totalBytes,
                    overallProgress = task.progress,
                    status = task.status,
                    height = 18.dp,
                    isHls = task.isHls
                )
            }

            // Classic IDM summary grid
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    InfoRow("File size", if (task.totalBytes > 0) FormatUtils.formatBytes(task.totalBytes) else "Unknown")
                    InfoRow(
                        "Downloaded",
                        if (task.isHls && task.hlsTotalSegments > 0) {
                            "${FormatUtils.formatBytes(task.downloadedBytes)} (${task.hlsCompletedSegments}/${task.hlsTotalSegments} chunks)"
                        } else {
                            FormatUtils.formatBytes(task.downloadedBytes)
                        }
                    )
                    InfoRow("Time left", FormatUtils.formatEta(task.etaSeconds))
                    InfoRow("Resume capability", if (task.resumable) "Yes" else "No")
                    InfoRow("Connections", "${task.activeConnectionCount} active / ${task.maxConnections} max")
                    InfoRow("Save folder", "Downloads/TurboDM")
                    if (!task.errorMessage.isNullOrBlank()) {
                        InfoRow("Error", task.errorMessage, valueColor = CoralError)
                    }
                }
            }

            // Action bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (task.status) {
                    DownloadStatus.DOWNLOADING,
                    DownloadStatus.PROBING,
                    DownloadStatus.QUEUED -> {
                        Button(onClick = onPause, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pause")
                        }
                    }
                    DownloadStatus.COMPLETED -> {
                        Button(onClick = onOpen, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Open")
                        }
                        OutlinedButton(onClick = onShare) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                    else -> {
                        Button(onClick = onResume, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Resume")
                        }
                    }
                }

                OutlinedButton(
                    onClick = { confirmDelete = true }
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete from device",
                        tint = CoralError,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Speed limiter presets
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Speed limiter", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val presets = listOf(0 to "Max", 256 to "256K", 1024 to "1M", 2048 to "2M", 5120 to "5M")
                    presets.forEach { (kbps, label) ->
                        FilterChip(
                            selected = task.speedLimitKbps == kbps,
                            onClick = { onSetSpeedLimit(kbps) },
                            label = { Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                        )
                    }
                }
            }

            // Classic IDM Connections Table
            if (task.segments.isNotEmpty()) {
                Text(
                    "Start positions and download progress by connections",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 210.dp)
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("N.", fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(30.dp))
                            Text("Downloaded", fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(96.dp))
                            Text("Info / Status", fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        }
                        LazyColumn {
                            items(task.segments, key = { it.id }) { seg ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${seg.id}",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.width(30.dp)
                                    )
                                    Text(
                                        FormatUtils.formatBytes(seg.downloadedBytes),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.width(96.dp)
                                    )
                                    val infoColor = when (seg.status) {
                                        SegmentStatus.COMPLETED -> EmeraldDone
                                        SegmentStatus.ERROR -> CoralError
                                        SegmentStatus.PAUSED -> AmberPause
                                        SegmentStatus.RECEIVING -> CyanPrimary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Text(
                                        text = if (seg.speedBytesPerSec > 0 && seg.status == SegmentStatus.RECEIVING) {
                                            "${seg.statusMessage} (${FormatUtils.formatSpeed(seg.speedBytesPerSec)})"
                                        } else {
                                            seg.statusMessage
                                        },
                                        fontSize = 11.sp,
                                        color = infoColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun statusColor(status: DownloadStatus) = when (status) {
    DownloadStatus.COMPLETED -> EmeraldDone
    DownloadStatus.PAUSED -> AmberPause
    DownloadStatus.FAILED -> CoralError
    else -> CyanPrimary
}
