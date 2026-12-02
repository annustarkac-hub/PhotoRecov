package com.phoenix.recovery.scan

import com.phoenix.recovery.core.classify.Duplicates
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.io.ItemBytes
import java.security.MessageDigest

/** Marks results with identical content (size → first 64 KiB → full SHA-256). Read-only. */
object DuplicateMarker {
    suspend fun run(ctx: ScanContext) {
        ctx.phase = "Duplicate detection"
        val items = ctx.graph.db.items().forSession(ctx.session.id)
        val byId = items.associateBy { it.id }
        val groups = Duplicates.group(
            items.map { Duplicates.Candidate(it.id, it.length) },
            head = { id -> hash(ctx, byId.getValue(id), 64 * 1024) },
            full = { id -> hash(ctx, byId.getValue(id), Long.MAX_VALUE) },
        )
        for (g in groups) {
            ctx.tick()
            ctx.graph.db.items().setDuplicateGroup(g, g.min())
        }
    }

    private fun hash(ctx: ScanContext, item: RecoveredItem, limit: Long): String? = runCatching {
        ItemBytes.open(ctx.app, item).use { s ->
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 16)
            var left = limit
            while (left > 0) {
                val n = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                md.update(buf, 0, n)
                left -= n
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()
}
