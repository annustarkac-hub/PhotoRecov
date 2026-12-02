package com.phoenix.recovery.core.json

import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat

/** Typed views of the JSON documents the native engine produces (see engine recover.cpp). */
object NativeResults {
    data class Extent(val offset: Long, val length: Long)

    data class PartitionInfo(
        val offset: Long, val size: Long, val scheme: String, val index: Int, val fs: String,
        val clusterSize: Long, val clusterCount: Long, val heapOffset: Long, val freeClusters: Long,
        val label: String, val error: String,
    ) {
        val isFat: Boolean get() = fs in setOf("FAT12", "FAT16", "FAT32", "exFAT") && error.isEmpty() && clusterSize > 0
    }

    data class VolumeInfo(val size: Long, val partitions: List<PartitionInfo>)

    data class FsFile(
        val path: String, val name: String, val size: Long, val deleted: Boolean, val locationExact: Boolean,
        val firstCharLost: Boolean, val overlapsAllocated: Boolean, val entryChecksumOk: Boolean,
        val modifiedEpochSec: Long, val fsNote: String, val extents: List<Extent>, val media: MediaFacts,
    )

    data class FsScan(val fs: String, val partitionOffset: Long, val clusterSize: Long, val files: List<FsFile>)

    data class CarveHit(val offset: Long, val media: MediaFacts, val extents: List<Extent> = emptyList())

    data class CarveProgress(
        val bytesDone: Long, val total: Long, val checkpoint: Long, val candidates: Long, val finished: Boolean,
        val hits: List<CarveHit>,
    )

    fun facts(m: Map<String, Any?>): MediaFacts = MediaFacts(
        format = MediaFormat.fromNative(m.str("format")),
        integrity = Integrity.fromNative(m.str("integrity")),
        length = m.long("length"),
        width = m.int("width"),
        height = m.int("height"),
        durationMs = m.long("durationMs", -1),
        deepChecked = m.bool("deepChecked"),
        unitsVerified = m.long("unitsVerified"),
        unitsExpected = m.long("unitsExpected"),
        hasVideo = m.bool("hasVideo"),
        hasAudio = m.bool("hasAudio"),
        embeddedThumbnail = m.bool("embeddedThumbnail"),
        indexPresent = m.bool("indexPresent", true),
        codec = m.str("codec"),
        detail = m.str("detail"),
    )

    fun facts(json: String): MediaFacts = facts(MiniJson.obj(json))

    fun volume(json: String): VolumeInfo {
        val o = MiniJson.obj(json)
        return VolumeInfo(o.long("size"), o.list("partitions").mapNotNull { it as? Map<*, *> }.map {
            @Suppress("UNCHECKED_CAST") val p = it as Map<String, Any?>
            PartitionInfo(
                p.long("offset"), p.long("size"), p.str("scheme"), p.int("index"), p.str("fs"),
                p.long("clusterSize"), p.long("clusterCount"), p.long("heapOffset"), p.long("freeClusters"),
                p.str("label"), p.str("error"),
            )
        })
    }

    fun fsScan(json: String): FsScan {
        val o = MiniJson.obj(json)
        val files = o.list("files").mapNotNull { it as? Map<*, *> }.map {
            @Suppress("UNCHECKED_CAST") val f = it as Map<String, Any?>
            FsFile(
                path = f.str("path"), name = f.str("name"), size = f.long("size"), deleted = f.bool("deleted"),
                locationExact = f.bool("locationExact"), firstCharLost = f.bool("firstCharLost"),
                overlapsAllocated = f.bool("overlapsAllocated"), entryChecksumOk = f.bool("entryChecksumOk"),
                modifiedEpochSec = f.long("modified"), fsNote = f.str("fsNote"),
                extents = f.list("extents").mapNotNull { e ->
                    (e as? List<*>)?.let { Extent((it[0] as Number).toLong(), (it[1] as Number).toLong()) }
                },
                media = f.objOrNull("media")?.let { facts(it) } ?: MediaFacts.INVALID,
            )
        }
        return FsScan(o.str("fs"), o.long("partitionOffset"), o.long("clusterSize"), files)
    }

    fun carveProgress(json: String): CarveProgress {
        val o = MiniJson.obj(json)
        return CarveProgress(
            o.long("bytesDone"), o.long("total"), o.long("checkpoint"), o.long("candidates"), o.bool("finished"),
            o.list("hits").mapNotNull { it as? Map<*, *> }.map {
                @Suppress("UNCHECKED_CAST") val h = it as Map<String, Any?>
                CarveHit(h.long("offset"), facts(h), h.list("extents").mapNotNull { e ->
                    (e as? List<*>)?.let { Extent((it[0] as Number).toLong(), (it[1] as Number).toLong()) }
                })
            },
        )
    }
}
