package com.phoenix.recovery.scan

import android.content.Context
import com.phoenix.recovery.AppGraph
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.policy.ConfidencePolicy
import com.phoenix.recovery.data.LocationType
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.data.ScanSession
import com.phoenix.recovery.device.ResourceGovernor
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Thrown to stop a scan cleanly with status PAUSED (battery/thermal); resumable. */
class GovernorPause(val reason: String) : Exception(reason)

/** Shared state for one running scan. */
class ScanContext(
    val app: Context,
    val graph: AppGraph,
    var session: ScanSession,
    private val governor: ResourceGovernor,
) {
    val sink = ScanSink(graph, session.id)
    var filesExamined = 0L
    var bytesDone = 0L
    var bytesTotal = 0L
    var checkpoint = 0L
    var phase = ""
    /** MediaStore trash is queried directly: skip the same files when walking the file system. */
    var trashCoveredByMediaStore = false
    private var lastGovernorCheck = 0L
    private var lastProgressWrite = 0L
    var throttleMs = 0
        private set

    /** Call frequently from scan loops: honours cancellation, battery and thermal limits. */
    suspend fun tick() {
        coroutineContext.ensureActive()
        val now = System.currentTimeMillis()
        if (now - lastGovernorCheck > 2000) {
            lastGovernorCheck = now
            when (val d = governor.decide()) {
                is ResourceGovernor.Decision.Pause -> throw GovernorPause(d.reason)
                is ResourceGovernor.Decision.Run -> throttleMs = d.throttleMs
            }
        }
        if (throttleMs > 0 && filesExamined % 32 == 0L) delay(throttleMs.toLong())
        if (now - lastProgressWrite > 700) {
            lastProgressWrite = now
            publish()
        }
    }

    suspend fun publish() {
        sink.flush()
        graph.db.sessions().progress(session.id, bytesDone, bytesTotal, filesExamined, checkpoint, phase)
    }
}

/** Batched, de-duplicating writer of results (unique index on sessionId + locationKey). */
class ScanSink(private val graph: AppGraph, private val sessionId: Long) {
    private val buf = ArrayList<RecoveredItem>()
    var inserted = 0
        private set

    suspend fun add(item: RecoveredItem) {
        buf += item
        if (buf.size >= 64) flush()
    }

    suspend fun flush() {
        if (buf.isEmpty()) return
        val ids = graph.db.items().insertAll(buf.toList())
        inserted += ids.count { it > 0 }
        buf.clear()
    }
}

/** Where the bytes of a result are, in the form the item stores. */
data class Location(
    val type: LocationType,
    val key: String,
    val path: String? = null,
    val uri: String? = null,
    val containerUri: String? = null,
    val offset: Long = 0,
    val length: Long,
    val extentsJson: String? = null,
    val entryName: String? = null,
) {
    companion object {
        fun file(path: String, length: Long) = Location(LocationType.FILE, "file:$path", path = path, length = length)
        fun uri(uri: String, length: Long) = Location(LocationType.CONTENT_URI, "uri:$uri", uri = uri, length = length)
        fun range(container: String, offset: Long, length: Long, extentsJson: String? = null) =
            Location(LocationType.IMAGE_RANGE, "range:$container@$offset", containerUri = container, offset = offset, length = length, extentsJson = extentsJson)
        fun zip(container: String, entry: String, length: Long) =
            Location(LocationType.ZIP_ENTRY, "zip:$container!$entry", containerUri = container, entryName = entry, length = length)
    }
}

object ItemFactory {
    fun build(
        sessionId: Long,
        facts: MediaFacts,
        prov: Provenance,
        loc: Location,
        displayName: String,
        originalPath: String? = null,
        modifiedAt: Long? = null,
        trashExpiresAt: Long? = null,
        mediaStoreId: Long? = null,
        extraNote: String = "",
    ): RecoveredItem {
        val a = ConfidencePolicy.assess(facts, prov)
        val fmt = facts.format
        return RecoveredItem(
            sessionId = sessionId,
            source = prov.source,
            existence = prov.source.existence,
            category = a.category,
            reasons = a.summary,
            locationType = loc.type,
            locationKey = loc.key,
            path = loc.path,
            uri = loc.uri,
            containerUri = loc.containerUri,
            offset = loc.offset,
            length = loc.length,
            extentsJson = loc.extentsJson,
            entryName = loc.entryName,
            displayName = displayName,
            originalPath = originalPath,
            format = fmt,
            mime = fmt.mime,
            width = facts.width,
            height = facts.height,
            durationMs = facts.durationMs,
            integrity = facts.integrity,
            deepChecked = facts.deepChecked,
            unitsVerified = facts.unitsVerified,
            unitsExpected = facts.unitsExpected,
            validationDetail = listOf(facts.detail, extraNote).filter { it.isNotBlank() }.joinToString("; "),
            modifiedAt = modifiedAt,
            trashExpiresAt = trashExpiresAt,
            mediaStoreId = mediaStoreId,
            foundAt = System.currentTimeMillis(),
        )
    }

    /** File name for carved data: no name survives, so say where it came from. */
    fun carvedName(offset: Long, facts: MediaFacts) = "carved_%012x.%s".format(offset, facts.format.extension)
}
