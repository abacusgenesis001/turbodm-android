package com.turbodm.downloader.service

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import com.turbodm.downloader.data.DownloadTask
import com.turbodm.downloader.engine.DirectDownloadOutput
import com.turbodm.downloader.engine.DirectOutputProvider
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

object MediaStoreExporter {

    private const val SUBFOLDER = "TurboDM"
    private const val TRANSFER_CHUNK_BYTES = 4L * 1024L * 1024L // 4 MB

    fun getWorkingDownloadDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val dir = File(base, SUBFOLDER)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    data class PendingDownload(
        val uri: Uri,
        val displayName: String
    )

    private fun pwriteAll(fd: FileDescriptor, buffer: ByteArray, length: Int, fileOffset: Long) {
        var written = 0
        while (written < length) {
            try {
                val n = Os.pwrite(fd, buffer, written, length - written, fileOffset + written)
                if (n <= 0) throw IOException("Short write at offset ${fileOffset + written}")
                written += n
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("Storage write failed: ${e.message}", e)
            }
        }
    }

    /**
     * Provides direct positioned-write outputs into public `Downloads/TurboDM/` via `MediaStore`
     * + `Os.pwrite` on Android 10+ so completing multi-gigabyte multi-part downloads is instant
     * (`IS_PENDING = 0`, zero bytes copied!).
     */
    fun createDirectOutputProvider(context: Context): DirectOutputProvider? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val appContext = context.applicationContext
        return object : DirectOutputProvider {
            override fun exists(uriString: String): Boolean {
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
                if (uri.scheme != "content") return false
                return runCatching {
                    appContext.contentResolver.query(
                        uri,
                        arrayOf(MediaStore.Downloads._ID),
                        null,
                        null,
                        null
                    )?.use { it.moveToFirst() } ?: false
                }.getOrDefault(false)
            }

            override fun create(fileName: String, mimeType: String, totalBytes: Long): DirectDownloadOutput? {
                val pending = createPendingDownload(appContext, fileName, mimeType) ?: return null
                return open(pending.uri.toString(), pending.displayName) ?: run {
                    abortPendingDownload(appContext, pending.uri)
                    null
                }
            }

            override fun open(uriString: String, fileName: String): DirectDownloadOutput? {
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
                val pfd = runCatching {
                    appContext.contentResolver.openFileDescriptor(uri, "rw")
                }.getOrNull() ?: return null
                val fd = pfd.fileDescriptor
                return object : DirectDownloadOutput {
                    override val uriString: String = uri.toString()
                    override val fileName: String = fileName

                    override fun preallocate(totalBytes: Long) {
                        if (totalBytes <= 0L) return
                        try {
                            Os.ftruncate(fd, totalBytes)
                        } catch (e: ErrnoException) {
                            throw IOException("Failed to preallocate storage: ${e.message}", e)
                        }
                    }

                    override fun truncateToZero() {
                        try {
                            Os.ftruncate(fd, 0L)
                        } catch (e: ErrnoException) {
                            throw IOException("Failed to truncate storage: ${e.message}", e)
                        }
                    }

                    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
                        pwriteAll(fd, buffer, length, offset)
                    }

                    override fun currentSize(): Long = runCatching { Os.fstat(fd).st_size }.getOrDefault(-1L)

                    override fun close() {
                        runCatching { pfd.close() }
                    }
                }
            }

            override fun finalize(uriString: String): Long {
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return -1L
                return finalizePendingDownload(appContext, uri)
            }

            override fun abort(uriString: String) {
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
                abortPendingDownload(appContext, uri)
            }
        }
    }

    fun createPendingDownload(context: Context, fileName: String, mimeType: String): PendingDownload? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val safeMime = mimeType.ifBlank { "application/octet-stream" }
        val safeName = if (safeMime.equals("video/mp2t", ignoreCase = true) &&
            fileName.endsWith(".mp4", ignoreCase = true)
        ) {
            fileName.dropLast(4) + ".ts"
        } else {
            fileName
        }
        return runCatching {
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER/"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
            val actualName = resolver.query(
                uri,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: safeName
            PendingDownload(uri = uri, displayName = actualName)
        }.getOrNull()
    }

    fun finalizePendingDownload(context: Context, uri: Uri): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, values, null, null)
            }
        }
        return getUriFileSize(context, uri)
    }

    fun abortPendingDownload(context: Context, uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    fun getUriFileSize(context: Context, uri: Uri): Long {
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                pfd.statSize.takeIf { it >= 0L }
            } ?: context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Downloads.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun copyFileFast(
        source: File,
        outStream: FileOutputStream,
        totalBytes: Long,
        onProgress: ((Int) -> Unit)?
    ): Long {
        var lastPct = -1
        val channelCopied = runCatching {
            FileInputStream(source).use { fis ->
                val inCh = fis.channel
                val outCh = outStream.channel
                var pos = 0L
                while (pos < totalBytes) {
                    val step = minOf(TRANSFER_CHUNK_BYTES, totalBytes - pos)
                    val transferred = inCh.transferTo(pos, step, outCh)
                    if (transferred <= 0L) break
                    pos += transferred
                    if (onProgress != null && totalBytes > 0L) {
                        val pct = ((pos * 100L) / totalBytes).toInt().coerceIn(0, 99)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
                pos
            }
        }.getOrDefault(0L)

        if (channelCopied == totalBytes) return channelCopied

        // Fallback buffered stream if FileChannel.transferTo wasn't fully supported on this fd.
        // Truncate before rewinding so partial bytes from an aborted transfer cannot linger.
        var copiedBytes = 0L
        lastPct = -1
        runCatching { outStream.channel.truncate(0L) }
        outStream.channel.position(0L)
        val buf = ByteArray(1024 * 1024) // 1 MB
        source.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                outStream.write(buf, 0, read)
                copiedBytes += read
                if (onProgress != null && totalBytes > 0L) {
                    val pct = ((copiedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }
        }
        return copiedBytes
    }

    /**
     * Publishes a completed file into the user-visible public Downloads/TurboDM folder
     * via MediaStore on Android 10+ so videos and files appear in Files/Gallery apps.
     * Once the exported copy is verified complete, removes the duplicate internal staging
     * copy to avoid consuming double storage on the device.
     */
    fun exportToPublicDownloads(
        context: Context,
        task: DownloadTask,
        onProgress: ((Int) -> Unit)? = null
    ): String? {
        val source = File(task.saveDir, task.fileName)
        val totalBytes = source.length()
        if (!source.exists() || totalBytes == 0L) return task.exportedUri

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pending = createPendingDownload(context, task.fileName, task.mimeType) ?: return null
                val uri = pending.uri
                var copiedBytes = 0L
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                if (pfd != null) {
                    pfd.use {
                        FileOutputStream(it.fileDescriptor).use { out ->
                            copiedBytes = copyFileFast(source, out, totalBytes, onProgress)
                        }
                    }
                } else {
                    val buf = ByteArray(1024 * 1024)
                    var lastPct = -1
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        source.inputStream().use { input ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                copiedBytes += read
                                if (onProgress != null && totalBytes > 0L) {
                                    val pct = ((copiedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                }
                if (copiedBytes != totalBytes || copiedBytes <= 0L) {
                    abortPendingDownload(context, uri)
                    return null
                }
                finalizePendingDownload(context, uri)
                onProgress?.invoke(100)

                // Remove redundant internal staging copy once public copy is verified complete.
                runCatching { source.delete() }
                uri.toString()
            } else {
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    SUBFOLDER
                )
                if (!publicDir.exists()) publicDir.mkdirs()
                val dest = File(publicDir, task.fileName)
                if (dest.absolutePath != source.absolutePath) {
                    val copiedBytes = FileOutputStream(dest).use { out ->
                        copyFileFast(source, out, totalBytes, onProgress)
                    }
                    if (copiedBytes != totalBytes || !dest.exists() || dest.length() != totalBytes) {
                        runCatching { dest.delete() }
                        return null
                    }
                    onProgress?.invoke(100)
                    runCatching { source.delete() }
                }
                Uri.fromFile(dest).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Deletes a downloaded file from BOTH the app's internal working directory AND the
     * user-visible public Downloads/TurboDM folder (via MediaStore on Android 10+).
     */
    fun deleteExportedFile(context: Context, task: DownloadTask): Boolean {
        var deletedAny = false

        // 1. Delete internal working files / temp chunks.
        runCatching {
            val f = File(task.saveDir, task.fileName)
            if (f.exists() && f.delete()) deletedAny = true
            val part = File(task.saveDir, "${task.fileName}.turbodm.part")
            if (part.exists()) part.delete()
            val hlsDir = File(task.saveDir, ".turbodm_hls_${task.id}")
            if (hlsDir.exists()) hlsDir.deleteRecursively()
        }

        // 2. Delete exported public Downloads/TurboDM copy.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val exported = task.exportedUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (exported != null && exported.scheme == "content") {
                val rows = runCatching { resolver.delete(exported, null, null) }.getOrDefault(0)
                if (rows > 0) deletedAny = true
            }

            // Fallback lookup in case exportedUri wasn't persisted or file was re-indexed.
            runCatching {
                val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH)
                val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                val args = arrayOf(task.fileName)
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    null
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)
                    while (cursor.moveToNext()) {
                        val rel = cursor.getString(pathCol).orEmpty()
                        if (rel.contains(SUBFOLDER, ignoreCase = true)) {
                            val id = cursor.getLong(idCol)
                            val rowUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                            if (resolver.delete(rowUri, null, null) > 0) {
                                deletedAny = true
                            }
                        }
                    }
                }
            }
        } else {
            runCatching {
                val publicFile = File(
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER),
                    task.fileName
                )
                if (publicFile.exists() && publicFile.delete()) {
                    deletedAny = true
                }
            }
        }

        return deletedAny
    }

    fun buildOpenIntent(context: Context, task: DownloadTask): Intent? {
        val uri = resolveViewUri(context, task) ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, task.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildShareIntent(context: Context, task: DownloadTask): Intent? {
        val uri = resolveViewUri(context, task) ?: return null
        return Intent(Intent.ACTION_SEND).apply {
            type = task.mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun resolveViewUri(context: Context, task: DownloadTask): Uri? {
        // Prefer the public MediaStore content:// URI when available (safe across all players & apps).
        val exported = task.exportedUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (exported != null && exported.scheme == "content") {
            return exported
        }

        val localFile = File(task.saveDir, task.fileName)
        if (localFile.exists()) {
            return runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    localFile
                )
            }.getOrNull()
        }
        return exported
    }
}
