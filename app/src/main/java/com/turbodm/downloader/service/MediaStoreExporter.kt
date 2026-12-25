package com.turbodm.downloader.service

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.turbodm.downloader.data.DownloadTask
import java.io.File

object MediaStoreExporter {

    private const val SUBFOLDER = "TurboDM"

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

    fun createPendingDownload(context: Context, fileName: String, mimeType: String): PendingDownload? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER/"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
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
            } ?: fileName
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
                val buf = ByteArray(512 * 1024)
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
                finalizePendingDownload(context, uri)
                onProgress?.invoke(100)

                // Remove redundant internal staging copy once public copy is verified complete.
                if (copiedBytes == totalBytes && copiedBytes > 0L) {
                    runCatching { source.delete() }
                }
                uri.toString()
            } else {
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    SUBFOLDER
                )
                if (!publicDir.exists()) publicDir.mkdirs()
                val dest = File(publicDir, task.fileName)
                if (dest.absolutePath != source.absolutePath) {
                    val buf = ByteArray(512 * 1024)
                    var copiedBytes = 0L
                    var lastPct = -1
                    source.inputStream().use { input ->
                        dest.outputStream().use { out ->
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
                    onProgress?.invoke(100)
                    if (dest.exists() && dest.length() == totalBytes) {
                        runCatching { source.delete() }
                    }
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
