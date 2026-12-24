package com.turbodm.downloader.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.engine.ProbeResult
import com.turbodm.downloader.engine.TurboDownloadManager.UrlInspectOutcome
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone
import kotlinx.coroutines.launch

@Composable
fun AddDownloadDialog(
    initialUrl: String = "",
    initialFileName: String = "",
    defaultConnections: Int = 8,
    headers: Map<String, String> = emptyMap(),
    onParseUrl: suspend (String, Map<String, String>, (String) -> Unit) -> UrlInspectOutcome,
    onConfirm: (url: String, fileName: String, connections: Int, startNow: Boolean, probed: ProbeResult?) -> Unit,
    onDownloadBatch: (items: List<DetectedMedia>, connections: Int) -> Unit,
    onOpenInBrowser: (url: String) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(initialUrl) }
    var fileName by remember { mutableStateOf(initialFileName) }
    var connections by remember { mutableIntStateOf(defaultConnections.coerceIn(1, 16)) }
    var probing by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var outcome by remember { mutableStateOf<UrlInspectOutcome?>(null) }
    var pageFilter by remember { mutableStateOf("All") }
    val selectedUrls = remember { mutableStateListOf<String>() }

    fun runParse(target: String) {
        val clean = target.trim()
        if (!FormatUtils.isValidHttpUrl(clean)) {
            outcome = UrlInspectOutcome.Error("Enter a valid http:// or https:// URL")
            return
        }
        probing = true
        statusText = "Checking URL..."
        outcome = null
        selectedUrls.clear()
        pageFilter = "All"
        scope.launch {
            val result = onParseUrl(clean, headers) { msg -> statusText = msg }
            probing = false
            outcome = result
            when (result) {
                is UrlInspectOutcome.DirectFile -> {
                    if (fileName.isBlank() || fileName == initialFileName) {
                        fileName = result.probe.fileName
                    }
                }
                is UrlInspectOutcome.PageMediaList -> {
                    // Auto-select video items by default for effortless one-tap downloading.
                    val defaults = result.items.filter {
                        it.mediaType == MediaType.VIDEO ||
                            it.mediaType == MediaType.HLS_MASTER ||
                            it.mediaType == MediaType.HLS_MEDIA ||
                            it.mediaType == MediaType.DASH
                    }
                    if (defaults.isNotEmpty()) {
                        selectedUrls.addAll(defaults.map { it.url })
                    } else {
                        selectedUrls.addAll(result.items.take(10).map { it.url })
                    }
                }
                is UrlInspectOutcome.HlsStream -> {
                    if (fileName.isBlank()) fileName = result.title
                }
                is UrlInspectOutcome.Error -> {
                    if (fileName.isBlank()) fileName = FormatUtils.inferFileName(clean)
                }
            }
        }
    }

    LaunchedEffect(initialUrl) {
        if (FormatUtils.isValidHttpUrl(initialUrl)) {
            runParse(initialUrl)
        }
    }

    val isUrlValid = FormatUtils.isValidHttpUrl(url)
    val pageOutcome = outcome as? UrlInspectOutcome.PageMediaList
    val hlsOutcome = outcome as? UrlInspectOutcome.HlsStream
    val directProbe = (outcome as? UrlInspectOutcome.DirectFile)?.probe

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
                Text(
                    when {
                        pageOutcome != null -> "Videos & Files Found"
                        hlsOutcome != null -> "Select Video Quality"
                        else -> "Add Download / Fetch URL"
                    },
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp
                )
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
                        outcome = null
                    },
                    label = { Text("File or Website URL") },
                    placeholder = { Text("https://example.com/watch-or-file") },
                    singleLine = true,
                    trailingIcon = {
                        if (probing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            IconButton(onClick = { runParse(url) }, enabled = isUrlValid) {
                                Icon(Icons.Default.Refresh, contentDescription = "Fetch videos & info")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (probing) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(statusText.ifBlank { "Analyzing URL..." }, fontSize = 12.sp)
                        }
                    }
                }

                // --- Mode 1: Webpage parsed media list ---
                if (pageOutcome != null) {
                    val items = pageOutcome.items
                    if (items.isEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    pageOutcome.hint ?: "No direct videos or files found on this URL.",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = { onOpenInBrowser(url.trim()) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Language, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open in Browser", fontSize = 12.sp)
                                }
                            }
                        }
                    } else {
                        val filters = listOf("All", "Videos", "Audio", "Programs", "Docs", "Archives")
                        val filtered = if (pageFilter == "All") items
                        else items.filter { it.mediaType.filterGroup == pageFilter }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            filters.forEach { f ->
                                val c = if (f == "All") items.size else items.count { it.mediaType.filterGroup == f }
                                if (f == "All" || c > 0) {
                                    FilterChip(
                                        selected = pageFilter == f,
                                        onClick = { pageFilter = f },
                                        label = { Text("$f ($c)", fontSize = 11.sp) }
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${selectedUrls.size} selected of ${items.size}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(
                                onClick = {
                                    val allFiltered = filtered.map { it.url }
                                    if (allFiltered.all { it in selectedUrls }) {
                                        selectedUrls.removeAll(allFiltered)
                                    } else {
                                        allFiltered.forEach { if (it !in selectedUrls) selectedUrls.add(it) }
                                    }
                                }
                            ) {
                                Text("Toggle all", fontSize = 11.sp)
                            }
                        }

                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(filtered, key = { it.url }) { media ->
                                val checked = media.url in selectedUrls
                                val (icon, tint) = when (media.mediaType) {
                                    MediaType.AUDIO -> Icons.Default.AudioFile to Color(0xFFA855F7)
                                    MediaType.PROGRAM -> Icons.Default.Terminal to AmberPause
                                    MediaType.DOCUMENT -> Icons.Default.Description to EmeraldDone
                                    MediaType.ARCHIVE -> Icons.Default.FolderZip to Color(0xFF60A5FA)
                                    else -> Icons.Default.VideoFile to CyanPrimary
                                }
                                Surface(
                                    color = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (checked) selectedUrls.remove(media.url) else selectedUrls.add(media.url)
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { now ->
                                                if (now && media.url !in selectedUrls) selectedUrls.add(media.url)
                                                if (!now) selectedUrls.remove(media.url)
                                            }
                                        )
                                        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                media.title,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(media.mediaType.badge, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = tint)
                                                if (media.estimatedSize > 0) {
                                                    Text(
                                                        FormatUtils.formatBytes(media.estimatedSize),
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = EmeraldDone
                                                    )
                                                }
                                                media.resolution?.substringAfter('x')?.takeIf { it.isNotBlank() }?.let { h ->
                                                    Text("${h}p", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = CyanPrimary)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // --- Mode 2: Direct HLS quality selector ---
                if (hlsOutcome != null) {
                    if (hlsOutcome.variants.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Available HLS Qualities:", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            hlsOutcome.variants.forEach { variant ->
                                val est = if (variant.bandwidth > 0 && (hlsOutcome.durationSec ?: 0.0) > 0.0) {
                                    ((variant.bandwidth.toDouble() * hlsOutcome.durationSec!!) / 8.0).toLong()
                                } else -1L
                                val suffix = variant.resolution?.substringAfter('x')?.takeIf { it.isNotBlank() }?.let { "_${it}p" } ?: ""
                                val outName = FormatUtils.sanitizeFileName(
                                    "${hlsOutcome.title.substringBeforeLast('.')}$suffix.mp4"
                                )
                                OutlinedButton(
                                    onClick = {
                                        onConfirm(variant.url, outName, connections, true, null)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Download, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (est > 0) "${variant.label} • ~${FormatUtils.formatBytes(est)}" else variant.label,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            "Single HLS stream detected${if (hlsOutcome.estimatedSize > 0) " (~${FormatUtils.formatBytes(hlsOutcome.estimatedSize)})" else ""}. Tap Start to download with $connections parallel parts.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // --- Mode 3: Direct file info (classic IDM) ---
                if (pageOutcome == null) {
                    OutlinedTextField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        label = { Text("Save as filename") },
                        placeholder = { Text("Auto-detected from server") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (directProbe != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                                Text("Size", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    FormatUtils.formatBytes(directProbe.contentLength),
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                                Text("Category", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    FormatUtils.classifyCategory(fileName.ifBlank { directProbe.fileName }, directProbe.mimeType).label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                Arrangement.SpaceBetween,
                                Alignment.CenterVertically
                            ) {
                                Text("Multi-part / Resume", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (directProbe.supportsRanges) {
                                        Icon(Icons.Default.CheckCircle, null, tint = EmeraldDone, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        if (directProbe.supportsRanges) "Yes (HTTP Range)" else "Single Stream",
                                        fontSize = 12.sp,
                                        color = if (directProbe.supportsRanges) EmeraldDone else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                } else if (outcome is UrlInspectOutcome.Error) {
                    Text(
                        (outcome as UrlInspectOutcome.Error).message,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Split parts selector (shown for all modes)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Bolt, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Split parts (parallel connections)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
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
                if (pageOutcome == null && hlsOutcome == null) {
                    OutlinedButton(
                        enabled = isUrlValid,
                        onClick = {
                            val finalName = fileName.trim().ifBlank {
                                directProbe?.fileName ?: FormatUtils.inferFileName(url.trim())
                            }
                            onConfirm(url.trim(), finalName, connections, false, directProbe)
                        }
                    ) {
                        Text("Later")
                    }
                }
            }
        },
        confirmButton = {
            when {
                pageOutcome != null && pageOutcome.items.isNotEmpty() -> {
                    val chosen = pageOutcome.items.filter { it.url in selectedUrls }
                    Button(
                        enabled = chosen.isNotEmpty(),
                        onClick = { onDownloadBatch(chosen, connections) }
                    ) {
                        Text("Download (${chosen.size})")
                    }
                }
                pageOutcome != null -> {
                    Button(
                        enabled = isUrlValid && !probing,
                        onClick = { runParse(url) }
                    ) {
                        Text("Rescan")
                    }
                }
                outcome == null && isUrlValid && !probing -> {
                    Button(onClick = { runParse(url) }) {
                        Text("Fetch")
                    }
                }
                else -> {
                    Button(
                        enabled = isUrlValid && !probing,
                        onClick = {
                            val finalName = fileName.trim().ifBlank {
                                directProbe?.fileName ?: FormatUtils.inferFileName(url.trim())
                            }
                            onConfirm(url.trim(), finalName, connections, true, directProbe)
                        }
                    ) {
                        Text("Start")
                    }
                }
            }
        }
    )
}
