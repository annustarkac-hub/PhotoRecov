package com.phoenix.recovery.scan

import android.os.ParcelFileDescriptor
import com.phoenix.recovery.core.classify.PathClassifier
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.device.DeviceCapabilities
import com.phoenix.recovery.engine.RecoveryEngine
import java.io.File

/**
 * Modules A (recycle bins / trash files) and B (hidden media) over a file-level walk of shared
 * storage. Requires "All files access" on Android 11+; without it these phases are skipped and the
 * UI says so. Only reads files; never renames, moves or modifies anything.
 *
 * Results are classified by [PathClassifier]. Files that exist (hidden, cached, unlabelled) are
 * recorded as EXISTING, never as deleted. A thumbnail counts as evidence of a deletion only when the
 * MediaStore item it belongs to no longer exists (orphan).
 */
object StorageScanner {
    enum class Mode { QUICK, HIDDEN, DEEP }

    private const val MIN_CACHE_SIZE = 8 * 1024L
    private val NON_MEDIA_EXT = setOf(
        "txt", "json", "xml", "db", "db-wal", "db-shm", "sqlite", "log", "so", "dex", "apk", "jar", "js", "css", "html",
        "htm", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "7z", "rar", "gz", "tar", "mp3", "m4a", "aac",
        "ogg", "opus", "wav", "flac", "amr", "ttf", "otf", "vcf", "ics", "csv", "bin", "dat", "tmp", "lock", "nomedia",
    )
    private val SKIP_DIRS = setOf("Android/data", "Android/obb")

    data class ThumbBlob(val file: File)

    /** Walks every accessible storage root. Returns thumbnail blobs found (for later carving). */
    suspend fun scan(ctx: ScanContext, mode: Mode): List<ThumbBlob> {
        ctx.phase = when (mode) {
            Mode.QUICK -> "Recycle bins and thumbnails"
            Mode.HIDDEN -> "Hidden media"
            Mode.DEEP -> "All files"
        }
        val knownIds = TrashScanner.knownMediaIds(ctx)
        val blobs = mutableListOf<ThumbBlob>()
        for (root in DeviceCapabilities.storageRoots(ctx.app)) {
            if (!root.dir.canRead()) continue
            walk(ctx, root.dir, mode, knownIds, blobs)
        }
        ctx.sink.flush()
        return blobs
    }

    private suspend fun walk(ctx: ScanContext, root: File, mode: Mode, knownIds: Set<Long>, blobs: MutableList<ThumbBlob>) {
        val stack = ArrayDeque<File>()
        stack += root
        val rootPath = root.absolutePath
        while (stack.isNotEmpty()) {
            ctx.tick()
            val dir = stack.removeLast()
            val rel = dir.absolutePath.removePrefix(rootPath).trimStart('/')
            if (rel in SKIP_DIRS) continue
            val children = dir.listFiles() ?: continue
            for (f in children) {
                if (f.isDirectory) {
                    // Do not follow symlinks out of the tree.
                    if (f.canonicalPath.startsWith(rootPath)) stack += f
                    continue
                }
                ctx.filesExamined++
                val relPath = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                consider(ctx, f, relPath, mode, knownIds, blobs)
            }
        }
    }

    private suspend fun consider(ctx: ScanContext, f: File, relPath: String, mode: Mode, knownIds: Set<Long>, blobs: MutableList<ThumbBlob>) {
        val size = f.length()
        if (size <= 0) return
        val ext = f.name.substringAfterLast('.', "").lowercase()
        val extFormat = MediaFormat.fromExtension(f.name)
        if (extFormat == null && ext in NON_MEDIA_EXT) return
        val match = PathClassifier.classify(relPath, extFormat != null) ?: return

        if (f.name.startsWith(".thumbdata")) {
            if (mode == Mode.DEEP) blobs += ThumbBlob(f)
            return
        }
        var source = match.source
        if (source == RecoverySource.MEDIASTORE_TRASH && ctx.trashCoveredByMediaStore) return
        val wanted = when (source) {
            RecoverySource.MEDIASTORE_TRASH, RecoverySource.RECYCLE_BIN -> true
            RecoverySource.THUMBNAIL_CACHE -> mode != Mode.HIDDEN
            RecoverySource.HIDDEN_FILE, RecoverySource.APP_CACHE, RecoverySource.UNLABELLED_MEDIA -> mode != Mode.QUICK
            else -> false
        }
        if (!wanted) return
        if (source in setOf(RecoverySource.APP_CACHE, RecoverySource.UNLABELLED_MEDIA) && size < MIN_CACHE_SIZE) return

        // Thumbnail named after a MediaStore id: an orphan means its original was deleted.
        if (source == RecoverySource.THUMBNAIL_CACHE) {
            val id = f.name.substringBefore('.').toLongOrNull()
            if (id != null && knownIds.isNotEmpty()) {
                if (id in knownIds) return  // thumbnail of a photo that still exists: not a result
                source = RecoverySource.ORPHAN_THUMBNAIL
            }
        }

        val facts = analyze(f) ?: return
        // Caches/unlabelled files that are not media are simply not results.
        if (facts.integrity == Integrity.INVALID && source !in setOf(RecoverySource.MEDIASTORE_TRASH, RecoverySource.RECYCLE_BIN)) return
        if (facts.integrity == Integrity.INVALID && extFormat == null) return
        val shown = if (facts.integrity == Integrity.INVALID) facts.copy(format = extFormat ?: MediaFormat.UNKNOWN) else facts
        ctx.sink.add(
            ItemFactory.build(
                ctx.session.id, shown,
                Provenance(
                    source, locationExact = true, recordedSize = size, clusterSize = 4096,
                    pathSaysThumbnail = source == RecoverySource.THUMBNAIL_CACHE || source == RecoverySource.ORPHAN_THUMBNAIL,
                ),
                Location.file(f.absolutePath, size),
                displayName = match.displayName, originalPath = relPath, modifiedAt = f.lastModified(),
                trashExpiresAt = match.trashExpiresAtMs,
            ),
        )
    }

    private fun analyze(f: File): MediaFacts? = runCatching {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { RecoveryEngine.analyze(it.fd) }
    }.getOrNull()

    /** Legacy `.thumbdata*` blobs hold many JPEG thumbnails back to back: carve them (byte-aligned). */
    suspend fun carveThumbBlobs(ctx: ScanContext, blobs: List<ThumbBlob>) {
        ctx.phase = "Thumbnail blobs"
        for (b in blobs) {
            ParcelFileDescriptor.open(b.file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                RecoveryEngine.carve(pfd.fd, RecoveryEngine.CarveOptions(alignment = 1, threads = 1, keepDamaged = false)).use { s ->
                    while (true) {
                        ctx.tick()
                        val p = s.poll()
                        for (h in p.hits) {
                            ctx.sink.add(
                                ItemFactory.build(
                                    ctx.session.id, h.media,
                                    Provenance(RecoverySource.CARVED_BLOB, locationExact = false, pathSaysThumbnail = true),
                                    Location.range(b.file.absolutePath, h.offset, h.media.length),
                                    displayName = ItemFactory.carvedName(h.offset, h.media), originalPath = b.file.name,
                                ),
                            )
                        }
                        if (p.finished) break
                        kotlinx.coroutines.delay(50)
                    }
                }
            }
        }
        ctx.sink.flush()
    }
}
