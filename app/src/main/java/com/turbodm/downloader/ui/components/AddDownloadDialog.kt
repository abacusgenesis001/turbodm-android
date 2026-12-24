package com.turbodm.downloader.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.engine.ProbeResult
import com.turbodm.downloader.ui.theme.EmeraldDone
import kotlinx.coroutines.launch

@Composable
fun AddDownloadDialog(
    initialUrl: String = "",
    initialFileName: String = "",
    defaultConnections: Int = 8,
    headers: Map<String, String> = emptyMap(),
    onProbeUrl: suspend (String, Map<String, String>) -> ProbeResult?,
    onConfirm: (url: String, fileName: String, connections: Int, startNow: Boolean, probed: ProbeResult?) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(initialUrl) }
    var fileName by remember { mutableStateOf(initialFileName) }
    var connections by remember { mutableIntStateOf(defaultConnections.coerceIn(1, 16)) }
    var probing by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<ProbeResult?>(null) }
    var probeError by remember { mutableStateOf<String?>(null) }

    fun runProbe(target: String) {
        val clean = target.trim()
        if (!FormatUtils.isValidHttpUrl(clean)) {
            probeError = "Enter a valid http:// or https:// URL"
            return
        }
        probing = true
        probeError = null
        scope.launch {
            val res = onProbeUrl(clean, headers)
            probing = false
            if (res != null) {
                probeResult = res
                if (fileName.isBlank() || fileName == initialFileName) {
                    fileName = res.fileName
                }
            } else {
                probeError = "Could not fetch file size (will still attempt download)"
                if (fileName.isBlank()) {
                    fileName = FormatUtils.inferFileName(clean)
                }
            }
        }
    }

    LaunchedEffect(initialUrl) {
        if (FormatUtils.isValidHttpUrl(initialUrl)) {
            runProbe(initialUrl)
        }
    }

    val isUrlValid = FormatUtils.isValidHttpUrl(url)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(16.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Download,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(8.dp))
                Text("Add New Download", fontWeight = FontWeight.SemiBold)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        probeError = null
                    },
                    label = { Text("Download URL") },
                    placeholder = { Text("https://example.com/video.mp4") },
                    singleLine = true,
                    trailingIcon = {
                        if (probing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            IconButton(onClick = { runProbe(url) }, enabled = isUrlValid) {
                                Icon(Icons.Default.Refresh, contentDescription = "Check file info")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("Save as filename") },
                    placeholder = { Text("Auto-detected from server") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (probeResult != null) {
                    val info = probeResult!!
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Size", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    if (info.isHls) "HLS Stream" else FormatUtils.formatBytes(info.contentLength),
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Category", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    FormatUtils.classifyCategory(
                                        fileName.ifBlank { info.fileName },
                                        info.mimeType
                                    ).label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Multi-part / Resume", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (info.supportsRanges || info.isHls) {
                                        Icon(
                                            Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = EmeraldDone,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        when {
                                            info.isHls -> "Yes (Parallel Chunks)"
                                            info.supportsRanges -> "Yes (HTTP Range)"
                                            else -> "Single Stream"
                                        },
                                        fontSize = 12.sp,
                                        color = if (info.supportsRanges || info.isHls) EmeraldDone else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                } else if (probeError != null) {
                    Text(
                        probeError!!,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Bolt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Split parts (connections)",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(1, 2, 4, 8, 16).forEach { count ->
                        FilterChip(
                            selected = connections == count,
                            onClick = { connections = count },
                            label = {
                                Text(
                                    "$count",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                        )
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel")
                }
                OutlinedButton(
                    enabled = isUrlValid,
                    onClick = {
                        val finalName = fileName.trim().ifBlank {
                            probeResult?.fileName ?: FormatUtils.inferFileName(url.trim())
                        }
                        onConfirm(url.trim(), finalName, connections, false, probeResult)
                    }
                ) {
                    Text("Later")
                }
            }
        },
        confirmButton = {
            Button(
                enabled = isUrlValid,
                onClick = {
                    val finalName = fileName.trim().ifBlank {
                        probeResult?.fileName ?: FormatUtils.inferFileName(url.trim())
                    }
                    onConfirm(url.trim(), finalName, connections, true, probeResult)
                }
            ) {
                Text("Start")
            }
        }
    )
}
