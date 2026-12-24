package com.turbodm.downloader.service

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

    fun getWorkingDownloadDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val dir = File(base, "TurboDM")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Publishes a completed file into the user-visible public Downloads/TurboDM folder
     * via MediaStore on Android 10+ so videos and files appear in Files/Gallery apps.
     */
    fun exportToPublicDownloads(context: Context, task: DownloadTask): String? {
        val source = File(task.saveDir, task.fileName)
        if (!source.exists() || source.length() == 0L) return null

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, task.fileName)
                    put(MediaStore.Downloads.MIME_TYPE, task.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TurboDM")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri.toString()
            } else {
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "TurboDM"
                )
                if (!publicDir.exists()) publicDir.mkdirs()
                val dest = File(publicDir, task.fileName)
                if (dest.absolutePath != source.absolutePath) {
                    source.copyTo(dest, overwrite = true)
                }
                Uri.fromFile(dest).toString()
            }
        } catch (_: Exception) {
            null
        }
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
        val localFile = File(task.saveDir, task.fileName)
        if (localFile.exists()) {
            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                localFile
            )
        }
        return task.exportedUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }
}
