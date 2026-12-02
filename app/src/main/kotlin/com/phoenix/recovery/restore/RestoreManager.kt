package com.phoenix.recovery.restore

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.phoenix.recovery.data.PhoenixDatabase
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.io.ItemBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Restores results by COPYING their bytes to a destination. The source is only ever read:
 *  - the default destination is Pictures/PhoenixRecovery and Movies/PhoenixRecovery on internal
 *    shared storage (MediaStore), so recovered files never overwrite free space of an SD card that is
 *    still being recovered;
 *  - or a folder the user picks (SAF).
 * Each copy is read back and its SHA-256 compared with the bytes read from the source.
 * MediaStore-trashed items can alternatively be untrashed in place (see the UI: createTrashRequest).
 */
class RestoreManager(private val context: Context, private val db: PhoenixDatabase) {
    data class Progress(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val failed: Int = 0, val verified: Int = 0, val last: String = "")

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress

    sealed interface Destination {
        data object PhoenixFolder : Destination
        data class Tree(val uri: Uri) : Destination
    }

    suspend fun restore(items: List<RecoveredItem>, dest: Destination) = withContext(Dispatchers.IO) {
        _progress.value = Progress(running = true, total = items.size)
        var failed = 0
        var verified = 0
        items.forEachIndexed { i, item ->
            val r = runCatching { restoreOne(item, dest) }
            r.onSuccess { (uri, ok) ->
                db.items().markRestored(item.id, uri.toString(), System.currentTimeMillis(), ok)
                if (ok) verified++ else failed++
            }.onFailure { failed++ }
            _progress.value = Progress(true, i + 1, items.size, failed, verified, item.displayName)
        }
        _progress.value = _progress.value.copy(running = false)
    }

    private fun safeName(item: RecoveredItem): String {
        var n = item.displayName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "recovered" }
        val ext = item.format.extension
        if (item.format.isImage || item.format.isVideo) {
            if (!n.lowercase().endsWith(".$ext") && !(ext == "jpg" && n.lowercase().endsWith(".jpeg"))) n = "${n.substringBeforeLast('.')}.$ext"
        }
        if (item.isThumbnail) n = "THUMB_$n"  // never let a thumbnail pass for the original
        return n
    }

    private fun restoreOne(item: RecoveredItem, dest: Destination): Pair<Uri, Boolean> {
        val name = safeName(item)
        val sub = "PhoenixRecovery"
        return when (dest) {
            is Destination.Tree -> {
                val dir = DocumentFile.fromTreeUri(context, dest.uri) ?: error("folder unavailable")
                val f = dir.createFile(item.mime, name) ?: error("cannot create $name")
                val sha = copy(item) { context.contentResolver.openOutputStream(f.uri, "w") ?: error("cannot write") }
                f.uri to (sha == hashOf(context.contentResolver.openInputStream(f.uri)))
            }
            Destination.PhoenixFolder -> if (Build.VERSION.SDK_INT >= 29) {
                val collection = if (item.isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, (if (item.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/$sub")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(collection, values) ?: error("MediaStore insert failed")
                try {
                    val sha = copy(item) { context.contentResolver.openOutputStream(uri, "w") ?: error("cannot write") }
                    context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    uri to (sha == hashOf(context.contentResolver.openInputStream(uri)))
                } catch (e: Exception) {
                    context.contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(if (item.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES), sub)
                dir.mkdirs()
                var f = File(dir, name)
                var k = 1
                while (f.exists()) f = File(dir, "${name.substringBeforeLast('.')}_${k++}.${name.substringAfterLast('.')}")
                val sha = copy(item) { FileOutputStream(f) }
                MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), arrayOf(item.mime), null)
                Uri.fromFile(f) to (sha == hashOf(f.inputStream()))
            }
        }
    }

    /** Streams source → destination, returning the SHA-256 of the bytes read from the source. */
    private fun copy(item: RecoveredItem, open: () -> OutputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        ItemBytes.open(context, item).use { input ->
            open().use { out ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        return md.digest().hex()
    }

    private fun hashOf(input: InputStream?): String? = input?.use {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        md.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
