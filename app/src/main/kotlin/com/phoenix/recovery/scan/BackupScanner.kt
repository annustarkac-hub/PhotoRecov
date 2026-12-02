package com.phoenix.recovery.scan

import android.net.Uri
import android.provider.DocumentsContract
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.engine.RecoveryEngine
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Module C — Backup recovery from a folder the user picked with the Storage Access Framework. This
 * covers local backup folders, a PC backup copied to the phone, USB drives and cloud providers that
 * expose a SAF document provider (Google Drive, OneDrive, Dropbox, Nextcloud...). The app has no
 * network permission: anything remote is fetched by the provider the user chose, not by this app.
 *
 * ZIP archives (e.g. exported backups, Google Takeout parts) are listed entry by entry; each media
 * entry is validated from a temporary extract in the app's private cache, then deleted.
 */
object BackupScanner {
    private const val MAX_ZIP_ENTRY = 512L shl 20

    suspend fun scan(ctx: ScanContext) {
        val tree = Uri.parse(ctx.session.sourceUri ?: error("no folder"))
        ctx.phase = "Backup folder"
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val stack = ArrayDeque<Pair<String, String>>()  // documentId, relative path
        stack += rootId to ""
        val resolver = ctx.app.contentResolver
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        while (stack.isNotEmpty()) {
            ctx.tick()
            val (docId, rel) = stack.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val c = runCatching { resolver.query(children, proj, null, null, null) }.getOrNull() ?: continue
            c.use {
                while (it.moveToNext()) {
                    val id = it.getString(0)
                    val name = it.getString(1) ?: id
                    val mime = it.getString(2) ?: ""
                    val size = it.getLong(3)
                    val modified = it.getLong(4)
                    val path = if (rel.isEmpty()) name else "$rel/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { stack += id to path; continue }
                    ctx.filesExamined++
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val isZip = mime == "application/zip" || name.endsWith(".zip", true)
                    if (isZip) { scanZip(ctx, uri.toString(), path); continue }
                    val byExt = MediaFormat.fromExtension(name)
                    if (byExt == null && !mime.startsWith("image/") && !mime.startsWith("video/")) continue
                    val facts = runCatching { resolver.openFileDescriptor(uri, "r")?.use { p -> RecoveryEngine.analyze(p.fd) } }.getOrNull() ?: continue
                    if (facts.integrity == Integrity.INVALID && byExt == null) continue
                    ctx.sink.add(
                        ItemFactory.build(
                            ctx.session.id, if (facts.integrity == Integrity.INVALID) facts.copy(format = byExt ?: MediaFormat.UNKNOWN) else facts,
                            Provenance(RecoverySource.BACKUP_FOLDER, locationExact = true, recordedSize = size.takeIf { s -> s > 0 }, clusterSize = 4096),
                            Location.uri(uri.toString(), if (size > 0) size else facts.length),
                            displayName = name, originalPath = path, modifiedAt = modified.takeIf { m -> m > 0 },
                        ),
                    )
                }
            }
        }
        ctx.sink.flush()
    }

    private suspend fun scanZip(ctx: ScanContext, uri: String, path: String) {
        val tmp = File(ctx.app.cacheDir, "zip-probe").apply { mkdirs() }
        val input = runCatching { ctx.app.contentResolver.openInputStream(Uri.parse(uri)) }.getOrNull() ?: return
        ZipInputStream(input).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                ctx.tick()
                val fmt = MediaFormat.fromExtension(e.name)
                if (!e.isDirectory && fmt != null) {
                    val probe = File(tmp, "entry.bin")
                    var n = 0L
                    probe.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (n <= MAX_ZIP_ENTRY) {
                            val r = zis.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                            n += r
                        }
                    }
                    if (n <= MAX_ZIP_ENTRY) {
                        val facts = android.os.ParcelFileDescriptor.open(probe, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                            .use { RecoveryEngine.analyze(it.fd) }
                        ctx.filesExamined++
                        ctx.sink.add(
                            ItemFactory.build(
                                ctx.session.id, if (facts.integrity == Integrity.INVALID) facts.copy(format = fmt) else facts,
                                Provenance(RecoverySource.BACKUP_ARCHIVE, locationExact = true, recordedSize = n, clusterSize = 4096),
                                Location.zip(uri, e.name, n),
                                displayName = e.name.substringAfterLast('/'), originalPath = "$path!/${e.name}",
                                modifiedAt = e.time.takeIf { it > 0 },
                            ),
                        )
                    }
                    probe.delete()
                }
                e = zis.nextEntry
            }
        }
    }
}
