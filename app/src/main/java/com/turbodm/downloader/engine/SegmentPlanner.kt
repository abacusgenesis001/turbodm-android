package com.turbodm.downloader.engine

import com.turbodm.downloader.data.DownloadSegment
import com.turbodm.downloader.data.SegmentStatus

/**
 * Plans initial byte ranges and performs IDM-style dynamic work stealing:
 * when a worker finishes its chunk early, it splits the largest remaining active
 * segment in half so fast connections accelerate the tail of the download.
 */
object SegmentPlanner {

    const val DEFAULT_MIN_CHUNK_BYTES = 256L * 1024L // 256 KB

    fun planInitialSegments(
        totalBytes: Long,
        maxConnections: Int,
        supportsRanges: Boolean,
        minChunkBytes: Long = DEFAULT_MIN_CHUNK_BYTES
    ): List<DownloadSegment> {
        val safeConns = maxConnections.coerceIn(1, 16)
        if (!supportsRanges || totalBytes <= 0L || safeConns == 1) {
            return listOf(
                DownloadSegment(
                    id = 1,
                    startByte = 0L,
                    endByte = if (totalBytes > 0L) totalBytes - 1L else -1L,
                    downloadedBytes = 0L,
                    status = SegmentStatus.IDLE,
                    statusMessage = "Waiting"
                )
            )
        }

        val maxBySize = (totalBytes / minChunkBytes).toInt().coerceAtLeast(1)
        val count = safeConns.coerceAtMost(maxBySize)
        if (count == 1) {
            return listOf(
                DownloadSegment(
                    id = 1,
                    startByte = 0L,
                    endByte = totalBytes - 1L,
                    downloadedBytes = 0L,
                    status = SegmentStatus.IDLE,
                    statusMessage = "Waiting"
                )
            )
        }

        val chunkSize = totalBytes / count
        return (0 until count).map { idx ->
            val start = idx * chunkSize
            val end = if (idx == count - 1) totalBytes - 1L else (start + chunkSize - 1L)
            DownloadSegment(
                id = idx + 1,
                startByte = start,
                endByte = end,
                downloadedBytes = 0L,
                status = SegmentStatus.IDLE,
                statusMessage = "Waiting"
            )
        }
    }
}

/**
 * Thread-safe coordinator over a task's segments ensuring dynamic work-stealing
 * splits never produce overlapping writes to the shared target file.
 */
class SegmentCoordinator(
    initialSegments: List<DownloadSegment>,
    private val minSplitBytes: Long = SegmentPlanner.DEFAULT_MIN_CHUNK_BYTES
) {
    private val lock = Any()
    private val mutableSegments = initialSegments.toMutableList()
    private var nextId = (initialSegments.maxOfOrNull { it.id } ?: 0) + 1

    fun snapshot(): List<DownloadSegment> = synchronized(lock) {
        mutableSegments.toList()
    }

    fun totalDownloaded(): Long = synchronized(lock) {
        mutableSegments.sumOf { it.downloadedBytes }
    }

    fun allCompleted(): Boolean = synchronized(lock) {
        mutableSegments.isNotEmpty() && mutableSegments.all { seg ->
            seg.status == SegmentStatus.COMPLETED ||
                (seg.endByte >= seg.startByte && seg.currentOffset > seg.endByte)
        }
    }

    fun updateStatus(
        segmentId: Int,
        status: SegmentStatus,
        message: String,
        speedBytesPerSec: Long? = null
    ) = synchronized(lock) {
        val idx = mutableSegments.indexOfFirst { it.id == segmentId }
        if (idx >= 0) {
            val cur = mutableSegments[idx]
            mutableSegments[idx] = cur.copy(
                status = status,
                statusMessage = message,
                speedBytesPerSec = speedBytesPerSec ?: cur.speedBytesPerSec
            )
        }
    }

    fun getSegment(segmentId: Int): DownloadSegment? = synchronized(lock) {
        mutableSegments.firstOrNull { it.id == segmentId }
    }

    /**
     * Atomically reserves up to [requestedBytes] at the segment's current offset,
     * clamped to its current [DownloadSegment.endByte] so dynamic splits remain
     * strictly disjoint.
     */
    fun reserveWrite(segmentId: Int, requestedBytes: Int, speedBytesPerSec: Long): WriteReservation? =
        synchronized(lock) {
            val idx = mutableSegments.indexOfFirst { it.id == segmentId }
            if (idx < 0) return null
            val seg = mutableSegments[idx]
            val offset = seg.currentOffset
            val allowed = if (seg.endByte >= seg.startByte) {
                val remaining = seg.endByte - offset + 1L
                if (remaining <= 0L) 0 else minOf(requestedBytes.toLong(), remaining).toInt()
            } else {
                requestedBytes
            }
            if (allowed <= 0) {
                mutableSegments[idx] = seg.copy(
                    status = SegmentStatus.COMPLETED,
                    statusMessage = "Completed",
                    speedBytesPerSec = 0L
                )
                return null
            }
            val newDownloaded = seg.downloadedBytes + allowed
            val hitEnd = seg.endByte >= seg.startByte && (seg.startByte + newDownloaded > seg.endByte)
            mutableSegments[idx] = seg.copy(
                downloadedBytes = newDownloaded,
                status = if (hitEnd) SegmentStatus.COMPLETED else SegmentStatus.RECEIVING,
                statusMessage = if (hitEnd) "Completed" else "Receiving data...",
                speedBytesPerSec = if (hitEnd) 0L else speedBytesPerSec
            )
            return WriteReservation(offset = offset, length = allowed, reachedEnd = hitEnd)
        }

    /**
     * Reverts bytes reserved for a write if the disk write itself failed.
     */
    fun rollbackWrite(segmentId: Int, bytes: Int) = synchronized(lock) {
        val idx = mutableSegments.indexOfFirst { it.id == segmentId }
        if (idx >= 0) {
            val cur = mutableSegments[idx]
            mutableSegments[idx] = cur.copy(
                downloadedBytes = (cur.downloadedBytes - bytes).coerceAtLeast(0L)
            )
        }
    }

    /**
     * Finds the segment with the largest remaining range (>= 2 * minSplitBytes) and splits it
     * in two, returning the newly created trailing segment for an idle worker to download.
     */
    fun tryStealWork(): DownloadSegment? = synchronized(lock) {
        var bestIdx = -1
        var bestRemaining = 0L
        for (i in mutableSegments.indices) {
            val seg = mutableSegments[i]
            if (seg.endByte < seg.startByte) continue
            if (seg.status == SegmentStatus.COMPLETED) continue
            val remaining = seg.remainingBytes
            if (remaining >= minSplitBytes * 2L && remaining > bestRemaining) {
                bestRemaining = remaining
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null

        val donor = mutableSegments[bestIdx]
        val currentEnd = donor.endByte
        val newDonorEnd = donor.currentOffset + (bestRemaining / 2L) - 1L
        val stolenStart = newDonorEnd + 1L
        if (stolenStart > currentEnd || newDonorEnd < donor.currentOffset) return null

        mutableSegments[bestIdx] = donor.copy(endByte = newDonorEnd)

        val stolen = DownloadSegment(
            id = nextId++,
            startByte = stolenStart,
            endByte = currentEnd,
            downloadedBytes = 0L,
            status = SegmentStatus.IDLE,
            statusMessage = "Split from #${donor.id}"
        )
        mutableSegments.add(stolen)
        return stolen
    }

    /**
     * Replaces segments with a single stream (used when server rejects Range and returns 200 OK).
     */
    fun resetToSingleStream(totalBytes: Long): DownloadSegment = synchronized(lock) {
        mutableSegments.clear()
        val single = DownloadSegment(
            id = 1,
            startByte = 0L,
            endByte = if (totalBytes > 0L) totalBytes - 1L else -1L,
            downloadedBytes = 0L,
            status = SegmentStatus.CONNECTING,
            statusMessage = "Single stream"
        )
        mutableSegments.add(single)
        nextId = 2
        return single
    }

    fun markUnfinishedAs(status: SegmentStatus, message: String) = synchronized(lock) {
        for (i in mutableSegments.indices) {
            val seg = mutableSegments[i]
            if (seg.status != SegmentStatus.COMPLETED) {
                mutableSegments[i] = seg.copy(
                    status = status,
                    statusMessage = message,
                    speedBytesPerSec = 0L
                )
            }
        }
    }

    data class WriteReservation(
        val offset: Long,
        val length: Int,
        val reachedEnd: Boolean
    )
}
