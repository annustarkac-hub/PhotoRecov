package com.phoenix.recovery.scan

import android.content.ContentUris
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.engine.RecoveryEngine

/**
 * Module A — System trash: MediaStore items the user moved to the trash (Android 11+, kept ~30 days
 * by MediaProvider). They are complete originals until they expire. Restore can "untrash" them in
 * place through MediaStore.createTrashRequest (system consent dialog), or copy them.
 */
object TrashScanner {
    suspend fun scan(ctx: ScanContext) {
        if (Build.VERSION.SDK_INT < 30) return
        ctx.phase = "System trash"
        scanApi30(ctx)
        ctx.sink.flush()
    }

    @RequiresApi(30)
    private suspend fun scanApi30(ctx: ScanContext) {
        val resolver = ctx.app.contentResolver
        val collections = listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) to false,
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) to true,
        )
        val proj = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_EXPIRES, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        for ((collection, video) in collections) {
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY) }
            val rows = runCatching { resolver.query(collection, proj, args, null) }.getOrNull() ?: continue
            rows.use { c ->
                while (c.moveToNext()) {
                    ctx.tick()
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: "item_$id"
                    val size = c.getLong(2)
                    val expires = c.getLong(3)
                    val rel = c.getString(4) ?: ""
                    val volume = c.getString(5) ?: MediaStore.VOLUME_EXTERNAL
                    val modified = c.getLong(6)
                    val base = if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
                    val uri = ContentUris.withAppendedId(base, id)
                    val facts = runCatching {
                        resolver.openFileDescriptor(uri, "r")?.use { RecoveryEngine.analyze(it.fd) }
                    }.getOrNull() ?: MediaFacts.INVALID.copy(format = MediaFormat.fromExtension(name) ?: MediaFormat.UNKNOWN)
                    ctx.filesExamined++
                    ctx.sink.add(
                        ItemFactory.build(
                            ctx.session.id, facts,
                            Provenance(RecoverySource.MEDIASTORE_TRASH, locationExact = true, recordedSize = size.takeIf { it > 0 }, clusterSize = 4096),
                            Location.uri(uri.toString(), if (size > 0) size else facts.length),
                            displayName = name, originalPath = rel + name, modifiedAt = modified * 1000,
                            trashExpiresAt = expires.takeIf { it > 0 }?.times(1000), mediaStoreId = id,
                        ),
                    )
                }
            }
        }
    }

    /** MediaStore ids of all images/videos (live and trashed), to tell orphan thumbnails apart. */
    fun knownMediaIds(ctx: ScanContext): Set<Long> {
        val ids = HashSet<Long>()
        val resolver = ctx.app.contentResolver
        for (collection in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            val c = runCatching {
                if (Build.VERSION.SDK_INT >= 30) {
                    resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID),
                        Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }, null)
                } else resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
            }.getOrNull() ?: continue
            c.use { while (it.moveToNext()) ids += it.getLong(0) }
        }
        return ids
    }
}
