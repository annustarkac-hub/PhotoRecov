package com.phoenix.recovery.preview

import android.content.Context
import android.net.Uri
import com.phoenix.recovery.data.LocationType
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.io.ItemBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Something Coil / VideoView can display for a result. Files and content URIs are shown in place;
 * results inside containers (image ranges, ZIP entries) are copied to the app's private cache,
 * bounded in size (least recently used evicted). Previews never leave the app.
 */
class PreviewCache(private val context: Context) {
    private val dir = File(context.cacheDir, "previews").apply { mkdirs() }
    private val mutex = Mutex()

    sealed interface Model {
        data class OfFile(val file: File) : Model
        data class OfUri(val uri: Uri) : Model
        data class TooLarge(val bytes: Long) : Model
        data class Failed(val reason: String) : Model
    }

    suspend fun model(item: RecoveredItem): Model = when (item.locationType) {
        LocationType.FILE -> Model.OfFile(File(item.path!!))
        LocationType.CONTENT_URI -> Model.OfUri(Uri.parse(item.uri))
        else -> materialize(item)
    }

    private suspend fun materialize(item: RecoveredItem): Model = withContext(Dispatchers.IO) {
        val limit = if (item.isVideo) MAX_VIDEO else MAX_IMAGE
        if (item.length > limit) return@withContext Model.TooLarge(item.length)
        val f = File(dir, "${item.id}.${item.format.extension}")
        mutex.withLock {
            if (f.exists() && f.length() == item.length) {
                f.setLastModified(System.currentTimeMillis())
                return@withContext Model.OfFile(f)
            }
            val tmp = File(dir, "${item.id}.part")
            runCatching {
                ItemBytes.open(context, item).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
                tmp.renameTo(f)
                trim()
            }.fold({ Model.OfFile(f) }, { Model.Failed(it.message ?: "unreadable") })
        }
    }

    private fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_TOTAL) break
            total -= f.length()
            f.delete()
        }
    }

    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    companion object {
        const val MAX_IMAGE = 96L shl 20
        const val MAX_VIDEO = 512L shl 20
        const val MAX_TOTAL = 1024L shl 20
    }
}
