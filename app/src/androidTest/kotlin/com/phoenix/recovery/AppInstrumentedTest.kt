package com.phoenix.recovery

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFacts
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.Provenance
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.data.PhoenixDatabase
import com.phoenix.recovery.data.ScanSession
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.data.SessionStatus
import com.phoenix.recovery.device.ResourceGovernor
import com.phoenix.recovery.io.ItemBytes
import com.phoenix.recovery.scan.ImageScanner
import com.phoenix.recovery.scan.ItemFactory
import com.phoenix.recovery.scan.Location
import com.phoenix.recovery.scan.ScanContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AppInstrumentedTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx = InstrumentationRegistry.getInstrumentation().context

    private fun asset(name: String): File {
        val f = File(ctx.cacheDir, name)
        testCtx.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    @Test fun daoIgnoresDuplicateLocations() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ctx, PhoenixDatabase::class.java).build()
        val sid = db.sessions().insert(ScanSession(type = ScanType.QUICK, status = SessionStatus.RUNNING, title = "t", startedAt = 0))
        val facts = MediaFacts(MediaFormat.JPEG, Integrity.COMPLETE, 10, 1000, 800, deepChecked = true, unitsVerified = 1, unitsExpected = 1)
        val a = ItemFactory.build(sid, facts, Provenance(RecoverySource.FS_DELETED_ENTRY, true, recordedSize = 10), Location.range("/i", 512, 10), "a.jpg")
        val b = ItemFactory.build(sid, facts, Provenance(RecoverySource.CARVED_FREE_SPACE, false), Location.range("/i", 512, 10), "carved.jpg")
        db.items().insertAll(listOf(a))
        db.items().insertAll(listOf(b))
        val all = db.items().forSession(sid)
        assertEquals(1, all.size)
        assertEquals("a.jpg", all.single().displayName)  // the named result wins
        db.close()
    }

    @Test fun extentStreamReadsPiecesInOrder() = runBlocking {
        val f = File(ctx.cacheDir, "ext.bin")
        f.writeBytes(ByteArray(4096) { (it % 251).toByte() })
        val db = Room.inMemoryDatabaseBuilder(ctx, PhoenixDatabase::class.java).build()
        val sid = db.sessions().insert(ScanSession(type = ScanType.IMAGE, status = SessionStatus.RUNNING, title = "t", startedAt = 0))
        val item = ItemFactory.build(sid, MediaFacts(MediaFormat.JPEG, Integrity.COMPLETE, 300), Provenance(RecoverySource.CARVED_FREE_SPACE, false),
            Location.range(f.absolutePath, 100, 300, "[[100,100],[1000,200]]"), "x.jpg")
        val bytes = ItemBytes.open(ctx, item).use { it.readBytes() }
        val all = f.readBytes()
        assertArrayEquals(all.copyOfRange(100, 200) + all.copyOfRange(1000, 1200), bytes)
        db.close()
    }

    /** End to end on device: a FAT12 image with a deleted JPEG (first 8.3 character erased by deletion). */
    @Test fun imageScanFindsDeletedJpeg() = runBlocking {
        val img = asset("fat12_deleted.img")
        val app = ctx.applicationContext as PhoenixApp
        val db = app.graph.db
        val sid = db.sessions().insert(ScanSession(type = ScanType.IMAGE, status = SessionStatus.RUNNING, title = "t", startedAt = 0, sourceUri = img.absolutePath))
        val sc = ScanContext(ctx, app.graph, db.sessions().get(sid)!!, ResourceGovernor(ctx))
        ImageScanner.fsEntries(sc)
        ImageScanner.carve(sc, 2)
        val items = db.items().forSession(sid)
        val jpeg = items.firstOrNull { it.displayName == "_hoto.jpg" }
        assertTrue("deleted entry found: ${items.map { it.displayName }}", jpeg != null)
        assertEquals(ConfidenceCategory.VERIFIED_ORIGINAL, jpeg!!.category)
        val original = testCtx.assets.open("baseline_420.jpg").readBytes()
        assertArrayEquals(original, ItemBytes.open(ctx, jpeg).use { it.readBytes() })
        db.sessions().delete(sid)
    }
}
