package com.turbodm.downloader.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.turbodm.downloader.data.DownloadSegment
import com.turbodm.downloader.data.DownloadStatus
import com.turbodm.downloader.data.SegmentStatus
import com.turbodm.downloader.ui.theme.AmberPause
import com.turbodm.downloader.ui.theme.CoralError
import com.turbodm.downloader.ui.theme.CyanPrimary
import com.turbodm.downloader.ui.theme.EmeraldDone

/**
 * Signature Windows IDM-style segmented progress bar visualizing each parallel part's
 * range filling up side by side simultaneously in real time (works for BOTH HTTP byte-range
 * downloads AND parallel HLS stream parts!).
 */
@Composable
fun SegmentedProgressBar(
    segments: List<DownloadSegment>,
    totalBytes: Long,
    overallProgress: Float,
    status: DownloadStatus,
    modifier: Modifier = Modifier,
    height: Dp = 14.dp,
    isHls: Boolean = false
) {
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
    val shape = RoundedCornerShape(4.dp)

    val fillForStatus = when (status) {
        DownloadStatus.COMPLETED -> EmeraldDone
        DownloadStatus.PAUSED -> AmberPause
        DownloadStatus.FAILED -> CoralError
        else -> CyanPrimary
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(trackColor)
            .border(1.dp, borderColor, shape)
    ) {
        val w = size.width
        val h = size.height

        if (status == DownloadStatus.COMPLETED) {
            drawRect(color = EmeraldDone, size = Size(w, h))
            return@Canvas
        }

        // Parallel HLS parts: render each worker's chunk range filling simultaneously side-by-side!
        if (isHls && segments.isNotEmpty()) {
            val totalChunks = (segments.maxOfOrNull { it.endByte } ?: 0L) + 1L
            val sorted = segments.sortedBy { it.startByte }
            if (totalChunks > 1L && sorted.any { it.endByte >= it.startByte }) {
                sorted.forEachIndexed { idx, seg ->
                    val segStartX = (seg.startByte.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f) * w
                    val segSpan = (seg.endByte - seg.startByte + 1L).coerceAtLeast(1L)
                    val segWidth = (segSpan.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f) * w
                    val filledWidth = segWidth * seg.progress

                    val segColor = when (seg.status) {
                        SegmentStatus.COMPLETED -> EmeraldDone
                        SegmentStatus.ERROR -> CoralError
                        SegmentStatus.PAUSED -> AmberPause
                        SegmentStatus.RECEIVING -> CyanPrimary
                        SegmentStatus.CONNECTING -> Color(0xFF60A5FA)
                        SegmentStatus.IDLE -> CyanPrimary.copy(alpha = 0.45f)
                    }

                    if (filledWidth > 0f) {
                        drawRect(
                            color = segColor,
                            topLeft = Offset(segStartX, 0f),
                            size = Size(filledWidth, h)
                        )
                    }
                    if (idx > 0 && segStartX > 1f) {
                        drawLine(
                            color = Color.Black.copy(alpha = 0.45f),
                            start = Offset(segStartX, 0f),
                            end = Offset(segStartX, h),
                            strokeWidth = 1.5f
                        )
                    }
                }
                return@Canvas
            }
        }

        if (segments.isEmpty() || totalBytes <= 0L) {
            val fillW = (w * overallProgress.coerceIn(0f, 1f))
            if (fillW > 0f) {
                drawRect(color = fillForStatus, size = Size(fillW, h))
            }
            return@Canvas
        }

        // HTTP multi-part downloads: draw each segment proportional to its actual byte range on disk.
        val sorted = segments.sortedBy { it.startByte }
        sorted.forEachIndexed { idx, seg ->
            if (seg.endByte < seg.startByte) return@forEachIndexed
            val segStartX = (seg.startByte.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) * w
            val segWidth = (seg.totalBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) * w
            val filledWidth = segWidth * seg.progress

            val segColor = when (seg.status) {
                SegmentStatus.COMPLETED -> EmeraldDone
                SegmentStatus.ERROR -> CoralError
                SegmentStatus.PAUSED -> AmberPause
                SegmentStatus.RECEIVING -> CyanPrimary
                SegmentStatus.CONNECTING -> Color(0xFF60A5FA)
                SegmentStatus.IDLE -> CyanPrimary.copy(alpha = 0.45f)
            }

            if (filledWidth > 0f) {
                drawRect(
                    color = segColor,
                    topLeft = Offset(segStartX, 0f),
                    size = Size(filledWidth, h)
                )
            }

            if (idx > 0 && segStartX > 1f) {
                drawLine(
                    color = Color.Black.copy(alpha = 0.45f),
                    start = Offset(segStartX, 0f),
                    end = Offset(segStartX, h),
                    strokeWidth = 1.5f
                )
            }
        }
    }
}
