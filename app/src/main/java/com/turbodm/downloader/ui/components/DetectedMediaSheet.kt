package com.turbodm.downloader.ui.components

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turbodm.downloader.data.DetectedMedia
import com.turbodm.downloader.data.FormatUtils
import com.turbodm.downloader.data.MediaType
import com.turbodm.downloader.engine.HlsVariant
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone
import kotlinx.coroutines.launch
import java.net.URI

private val GRAB_FILTERS = listOf("All", "Videos", "Audio", "Programs", "Docs", "Archives")

/**
 * Universal IDM-style grabber panel listing all sniffed files from the browser:
 * videos, HLS/DASH streams, audio, executables/installers, documents, and archives.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetectedMediaSheet(
    mediaList: List<DetectedMedia>,
    onFetchHlsVariants: suspend (DetectedMedia) -> List<HlsVariant>,
    onDownloadMedia: (DetectedMedia, overrideUrl: String?, overrideFileName: String?) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val variantsMap = remember { mutableStateMapOf<String, List<HlsVariant>>() }
    var loadingId by remember { mutableStateOf<String?>(null) }
    var selectedGroup by remember { mutableStateOf("All") }

    val filtered = remember(mediaList, selectedGroup) {
        if (selectedGroup == "All") mediaList
        else mediaList.filter { it.mediaType.filterGroup == selectedGroup }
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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Detected Downloads (${mediaList.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (mediaList.isNotEmpty()) {
                    TextButton(onClick = onClearAll) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }

            if (mediaList.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    GRAB_FILTERS.forEach { group ->
                        val count = if (group == "All") mediaList.size else mediaList.count { it.mediaType.filterGroup == group }
                        if (group == "All" || count > 0) {
                            FilterChip(
                                selected = selectedGroup == group,
                                onClick = { selectedGroup = group },
                                label = { Text("$group ($count)", fontSize = 11.sp) }
                            )
                        }
                    }
                }
            }

            if (filtered.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Browse any site or play a video. TurboDM automatically detects videos, HLS (.m3u8), audio (MP3/FLAC/M4A), executables (APK/EXE/MSI/DMG/DEB), documents (PDF/DOCX/EPUB), and archives (ZIP/RAR/7Z/ISO).",
                        modifier = Modifier.padding(16.dp),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 440.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { it.id }) { media ->
                        val isHls = media.mediaType == MediaType.HLS_MASTER || media.mediaType == MediaType.HLS_MEDIA
                        val host = runCatching { URI(media.url).host }.getOrNull().orEmpty()
                        val loadedVariants = variantsMap[media.id]

                        val (icon, tint) = when (media.mediaType) {
                            MediaType.AUDIO -> Icons.Default.AudioFile to Color(0xFFA855F7)
                            MediaType.PROGRAM -> Icons.Default.Terminal to AmberPause
                            MediaType.DOCUMENT -> Icons.Default.Description to EmeraldDone
                            MediaType.ARCHIVE -> Icons.Default.FolderZip to Color(0xFF60A5FA)
                            else -> Icons.Default.VideoFile to CyanPrimary
                        }

                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = tint,
                                        modifier = Modifier.size(26.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = media.title,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (media.fileName != media.title) {
                                            Text(
                                                text = media.fileName,
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                media.mediaType.badge,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = tint
                                            )
                                            when {
                                                media.estimatedSize > 0 -> Text(
                                                    text = if (isHls) "~${FormatUtils.formatBytes(media.estimatedSize)}"
                                                    else FormatUtils.formatBytes(media.estimatedSize),
                                                    fontSize = 11.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    color = EmeraldDone
                                                )
                                                media.sizeChecking -> Text(
                                                    text = "Checking size...",
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            media.resolution?.substringAfter('x')?.takeIf { it.isNotBlank() }?.let { h ->
                                                Text(
                                                    text = "${h}p",
                                                    fontSize = 10.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = CyanPrimary
                                                )
                                            }
                                            media.durationSec?.takeIf { it > 0.0 }?.let { dur ->
                                                Text(
                                                    text = FormatUtils.formatEta(dur.toLong()),
                                                    fontSize = 10.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            if (host.isNotBlank()) {
                                                Text(
                                                    host,
                                                    fontSize = 10.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    IconButton(
                                        onClick = { clipboard.setText(AnnotatedString(media.url)) },
                                        modifier = Modifier.size(30.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.ContentCopy,
                                            contentDescription = "Copy URL",
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (isHls && loadedVariants == null) {
                                        OutlinedButton(
                                            onClick = {
                                                loadingId = media.id
                                                scope.launch {
                                                    val found = onFetchHlsVariants(media)
                                                    variantsMap[media.id] = found
                                                    loadingId = null
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            if (loadingId == media.id) {
                                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                            } else {
                                                Icon(Icons.Default.HighQuality, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text("Qualities", fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Button(
                                        onClick = { onDownloadMedia(media, null, null) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            when {
                                                isHls && media.estimatedSize > 0 ->
                                                    "Download (~${FormatUtils.formatBytes(media.estimatedSize)})"
                                                media.estimatedSize > 0 ->
                                                    "Download (${FormatUtils.formatBytes(media.estimatedSize)})"
                                                isHls -> "Download Best"
                                                else -> "Download"
                                            },
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                if (loadedVariants != null && loadedVariants.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        loadedVariants.forEach { variant ->
                                            val suffix = variant.resolution?.substringAfter('x')?.takeIf { it.isNotBlank() }?.let { "_${it}p" }
                                                ?: "_${variant.bandwidth / 1000}k"
                                            val base = media.fileName.substringBeforeLast('.')
                                            val variantFileName = FormatUtils.sanitizeFileName("$base$suffix.mp4")
                                            val estVariantSize = if (variant.bandwidth > 0 && (media.durationSec ?: 0.0) > 0.0) {
                                                ((variant.bandwidth.toDouble() * media.durationSec!!) / 8.0).toLong()
                                            } else {
                                                -1L
                                            }
                                            OutlinedButton(
                                                onClick = { onDownloadMedia(media, variant.url, variantFileName) },
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = if (estVariantSize > 0) "${variant.label} • ~${FormatUtils.formatBytes(estVariantSize)}"
                                                    else variant.label,
                                                    fontSize = 12.sp,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
