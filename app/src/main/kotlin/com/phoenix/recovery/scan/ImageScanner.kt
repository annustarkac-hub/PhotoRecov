package com.phoenix.recovery.scan

import com.phoenix.recovery.core.json.NativeResults
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.engine.CarveSession
import com.phoenix.recovery.engine.RecoveryEngine
import com.phoenix.recovery.io.ItemBytes
import kotlinx.coroutines.delay

/**
 * Modules D (file carving) and E (storage analysis) over a raw container: an SD-card image picked
 * with the Storage Access Framework, or an image this app acquired read-only (root `dd` / USB OTG).
 *
 * 1. Partition table + file systems (MBR/GPT, FAT12/16/32, exFAT; NTFS/ext4/F2FS detected only).
 * 2. Deleted directory entries of every FAT/exFAT volume, with names, validated in place.
 * 3. Carving of free clusters (allocated clusters belong to live files and are never reported as
 *    deleted). Unknown file systems are carved whole and labelled "allocation unknown".
 * 4. Results fully contained in a validated file are removed (embedded thumbnails, frames).
 */
object ImageScanner {
    suspend fun fsEntries(ctx: ScanContext) {
        val ref = ctx.session.sourceUri ?: error("no source")
        ctx.phase = "File-system entries"
        ItemBytes.openContainer(ctx.app, ref).use { pfd ->
            val vol = RecoveryEngine.volumeInfo(pfd.fd)
            ctx.bytesTotal = vol.size
            for (p in vol.partitions.filter { it.isFat }) {
                ctx.tick()
                val scan = RecoveryEngine.scanVolume(pfd.fd, p.offset)
                for (f in scan.files) {
                    if (!f.deleted || f.extents.isEmpty()) continue
                    ctx.filesExamined++
                    val thumbPath = f.path.split('/').any { it.equals(".thumbnails", true) || it.equals(".thumbs", true) }
                    val prov = Provenance(
                        RecoverySource.FS_DELETED_ENTRY,
                        locationExact = f.locationExact,
                        overlapsAllocated = f.overlapsAllocated,
                        recordedSize = f.size,
                        clusterSize = scan.clusterSize,
                        pathSaysThumbnail = thumbPath,
                        nameFormat = if (f.firstCharLost && !f.name.contains('.')) null
                        else com.phoenix.recovery.core.model.MediaFormat.fromExtension(f.name) ?: com.phoenix.recovery.core.model.MediaFormat.UNKNOWN,
                    )
                    val extJson = if (f.extents.size > 1) f.extents.joinToString(",", "[", "]") { "[${it.offset},${it.length}]" } else null
                    val notes = listOfNotNull(
                        f.fsNote.ifBlank { null },
                        if (f.firstCharLost) "first character of the 8.3 name was erased by deletion" else null,
                        if (scan.fs == "exFAT" && f.entryChecksumOk) "exFAT entry-set checksum verified" else null,
                    ).joinToString("; ")
                    ctx.sink.add(
                        ItemFactory.build(
                            ctx.session.id, f.media, prov,
                            Location.range(ref, f.extents.first().offset, f.size, extJson),
                            displayName = f.name, originalPath = "${scan.fs}${f.path}/${f.name}",
                            modifiedAt = f.modifiedEpochSec.takeIf { it > 0 }?.times(1000), extraNote = notes,
                        ),
                    )
                }
                ctx.sink.flush()
            }
        }
    }

    /** Resumable: restarts from the session checkpoint (absolute offset). */
    suspend fun carve(ctx: ScanContext, threads: Int) {
        val ref = ctx.session.sourceUri ?: error("no source")
        ctx.phase = "Carving free space"
        ItemBytes.openContainer(ctx.app, ref).use { pfd ->
            val vol = RecoveryEngine.volumeInfo(pfd.fd)
            ctx.bytesTotal = vol.size
            val regions: List<Pair<NativeResults.PartitionInfo?, LongRange>> =
                if (vol.partitions.isEmpty()) listOf(null to (0 until vol.size))
                else vol.partitions.map { it to (it.offset until it.offset + it.size) }
            val resumeFrom = ctx.session.checkpoint
            for ((part, range) in regions) {
                if (range.last < resumeFrom) continue
                val start = maxOf(range.first, resumeFrom)
                val fat = part?.isFat == true
                val opts = RecoveryEngine.CarveOptions(
                    start = start, end = range.last + 1, threads = threads,
                    partitionOffset = if (fat) part!!.offset else -1, alignment = 512,
                )
                val source = if (fat) RecoverySource.CARVED_FREE_SPACE else RecoverySource.CARVED_RAW
                RecoveryEngine.carve(pfd.fd, opts).use { s -> drive(ctx, s, ref, source, range.first, start) }
            }
            ctx.checkpoint = vol.size
            ctx.bytesDone = vol.size
        }
        ctx.sink.flush()
        removeContained(ctx)
    }

    private suspend fun drive(ctx: ScanContext, s: CarveSession, ref: String, source: RecoverySource, regionStart: Long, start: Long) {
        var lastThrottle = -1
        try {
            while (true) {
                ctx.tick()
                if (ctx.throttleMs != lastThrottle) {
                    lastThrottle = ctx.throttleMs
                    s.control(CarveSession.State.RUN, lastThrottle)
                }
                val p = s.poll()
                for (h in p.hits) {
                    val ext = if (h.extents.size > 1) h.extents.joinToString(",", "[", "]") { "[${it.offset},${it.length}]" } else null
                    ctx.sink.add(
                        ItemFactory.build(
                            ctx.session.id, h.media,
                            Provenance(source, locationExact = false),
                            Location.range(ref, h.offset, h.media.length, ext),
                            displayName = ItemFactory.carvedName(h.offset, h.media),
                        ),
                    )
                }
                ctx.bytesDone = start + p.bytesDone
                ctx.checkpoint = p.checkpoint
                ctx.filesExamined = p.candidates
                if (p.finished) break
                delay(250)
            }
        } finally {
            s.control(CarveSession.State.CANCEL)
        }
    }

    /** Drops carved results that lie inside a validated (COMPLETE) result that starts earlier. */
    private suspend fun removeContained(ctx: ScanContext) {
        val items = ctx.graph.db.items().rangesBySession(ctx.session.id).filter { it.extentsJson == null }
        var coveredEnd = -1L
        val drop = mutableListOf<Long>()
        for (it in items) {
            if (it.offset < coveredEnd && it.source != RecoverySource.FS_DELETED_ENTRY) drop += it.id
            else if (it.integrity == Integrity.COMPLETE) coveredEnd = maxOf(coveredEnd, it.offset + it.length)
        }
        if (drop.isNotEmpty()) ctx.graph.db.items().delete(drop)
    }
}
