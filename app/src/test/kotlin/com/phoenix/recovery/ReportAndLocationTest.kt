package com.phoenix.recovery

import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.core.json.MiniJson
import com.phoenix.recovery.data.ScanSession
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.data.SessionStatus
import com.phoenix.recovery.report.ReportExporter
import com.phoenix.recovery.scan.ItemFactory
import com.phoenix.recovery.scan.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportAndLocationTest {
    private val session = ScanSession(id = 7, type = ScanType.IMAGE, status = SessionStatus.COMPLETED, title = "SD", startedAt = 0, sourceLabel = "card \"A\"")

    private fun item(source: RecoverySource, w: Int = 4000, integrity: Integrity = Integrity.COMPLETE) = ItemFactory.build(
        7, MediaFacts(MediaFormat.JPEG, integrity, 1000, w, w * 3 / 4, deepChecked = true, unitsVerified = 10, unitsExpected = 10),
        Provenance(source, locationExact = false), Location.range("/img", 4096, 1000), displayName = "a\"b.jpg",
    )

    @Test fun itemsCarryTheAssessment() {
        val i = item(RecoverySource.CARVED_FREE_SPACE)
        assertEquals(ConfidenceCategory.VERIFIED_ORIGINAL, i.category)
        assertEquals(Existence.DELETED, i.existence)
        assertTrue(i.reasons.isNotBlank())
        val t = item(RecoverySource.CARVED_FREE_SPACE, w = 320)
        assertEquals(ConfidenceCategory.THUMBNAIL_CACHE, t.category)
        assertTrue(t.classification.contains("not the original"))
    }

    @Test fun locationKeysDeduplicateTheSameBytes() {
        // A deleted entry and a carved hit at the same offset of the same container collapse into one row.
        assertEquals(Location.range("/img", 4096, 10).key, Location.range("/img", 4096, 999).key)
        assertNotEquals(Location.range("/img", 4096, 10).key, Location.range("/other", 4096, 10).key)
        assertNotEquals(Location.file("/a", 1).key, Location.uri("/a", 1).key)
    }

    @Test fun jsonReportIsValidAndHonest() {
        val items = listOf(item(RecoverySource.CARVED_FREE_SPACE), item(RecoverySource.HIDDEN_FILE))
        val json = ReportExporter.json(session, items, "test")
        val o = MiniJson.obj(json)
        assertEquals(2, (o["items"] as List<*>).size)
        @Suppress("UNCHECKED_CAST") val ex = (o["counts"] as Map<String, Any?>)["byExistence"] as Map<String, Any?>
        assertEquals(1L, ex["DELETED"])
        assertEquals(1L, ex["EXISTING"])
        assertFalse("no recovery percentage", json.contains("%"))
    }

    @Test fun csvAndHtmlEscape() {
        val items = listOf(item(RecoverySource.CARVED_FREE_SPACE))
        assertTrue(ReportExporter.csv(items).contains("\"a\"\"b.jpg\""))
        val html = ReportExporter.html(session, items, "test")
        assertTrue(html.contains("card \"A\"") || html.contains("card &quot;A&quot;") || html.contains("card \"A\""))
        assertFalse(html.contains("<script"))
    }
}
