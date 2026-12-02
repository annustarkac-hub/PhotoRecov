package com.phoenix.recovery.core

import com.phoenix.recovery.core.classify.Duplicates
import com.phoenix.recovery.core.classify.PathClassifier
import com.phoenix.recovery.core.classify.TrashedName
import com.phoenix.recovery.core.json.MiniJson
import com.phoenix.recovery.core.json.NativeResults
import com.phoenix.recovery.core.metrics.RecoveryMetrics
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.RecoverySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParsingAndClassifierTest {
    @Test fun miniJsonParsesNativeOutput() {
        val o = MiniJson.obj("""{"a":1,"b":[true,false,null],"s":"q\"\\\u0041\n","n":-2.5,"big":18446744073709}""")
        assertEquals(1L, o["a"])
        assertEquals(listOf(true, false, null), o["b"])
        assertEquals("q\"\\A\n", o["s"])
        assertEquals(-2.5, o["n"])
        assertEquals(18446744073709L, o["big"])
    }

    @Test(expected = MiniJson.ParseException::class) fun miniJsonRejectsGarbage() {
        MiniJson.parse("{\"a\":1,}")
    }

    @Test fun parsesFsScan() {
        val json = """{"fs":"exFAT","partitionOffset":0,"clusterSize":32768,"files":[{"path":"/DCIM","name":"IMG_1.jpg","size":1000,
            "deleted":true,"locationExact":true,"firstCharLost":false,"overlapsAllocated":false,"entryChecksumOk":true,"modified":1700000000,
            "fsNote":"","extents":[[1048576,1000]],"media":{"format":"JPEG","ext":"jpg","mime":"image/jpeg","integrity":"COMPLETE","length":1000,
            "width":640,"height":480,"durationMs":-1,"deepChecked":true,"unitsVerified":1200,"unitsExpected":1200,"hasVideo":false,"hasAudio":false,
            "embeddedThumbnail":true,"indexPresent":true,"codec":"baseline","detail":""}}]}"""
        val s = NativeResults.fsScan(json)
        val f = s.files.single()
        assertEquals("IMG_1.jpg", f.name)
        assertEquals(NativeResults.Extent(1048576, 1000), f.extents.single())
        assertEquals(MediaFormat.JPEG, f.media.format)
        assertEquals(Integrity.COMPLETE, f.media.integrity)
        assertEquals(1200L, f.media.unitsVerified)
        assertTrue(f.media.embeddedThumbnail)
    }

    @Test fun trashedNames() {
        val t = TrashedName.parse(".trashed-1735689600-IMG_2024.jpg")!!
        assertTrue(t.trashed)
        assertEquals(1735689600L, t.expiresAtSec)
        assertEquals("IMG_2024.jpg", t.originalName)
        assertNull(TrashedName.parse("IMG_2024.jpg"))
        assertNull(TrashedName.parse(".trashed-abc-x.jpg"))
    }

    @Test fun pathClassification() {
        assertEquals(RecoverySource.MEDIASTORE_TRASH, PathClassifier.classify("DCIM/Camera/.trashed-1735689600-a.jpg", true)!!.source)
        assertEquals(RecoverySource.RECYCLE_BIN, PathClassifier.classify("Android/.Trash/com.sec.android.gallery3d/x.jpg", true)!!.source)
        assertEquals(RecoverySource.RECYCLE_BIN, PathClassifier.classify("Pictures/.Gallery2/recycle/x.jpg", true)!!.source)
        assertEquals(RecoverySource.RECYCLE_BIN, PathClassifier.classify("LOST.DIR/1234", false)!!.source)
        assertEquals(RecoverySource.THUMBNAIL_CACHE, PathClassifier.classify("DCIM/.thumbnails/123.jpg", true)!!.source)
        assertEquals(RecoverySource.HIDDEN_FILE, PathClassifier.classify("WhatsApp/Media/.Statuses/a.mp4", true)!!.source)
        assertEquals(RecoverySource.APP_CACHE, PathClassifier.classify("Android/media/com.app/cache/9f8e7d", false)!!.source)
        assertEquals(RecoverySource.UNLABELLED_MEDIA, PathClassifier.classify("Download/photo", false)!!.source)
        assertNull(PathClassifier.classify("DCIM/Camera/IMG_1.jpg", true))
        assertNull(PathClassifier.classify("Pictures/.nomedia", false))
    }

    @Test fun hiddenAndCacheAreNeverDeleted() {
        // The core honesty rule: existing hidden/cached files never count as deleted.
        for (s in listOf(RecoverySource.HIDDEN_FILE, RecoverySource.APP_CACHE, RecoverySource.THUMBNAIL_CACHE, RecoverySource.UNLABELLED_MEDIA))
            assertEquals(Existence.EXISTING, s.existence)
        assertEquals(Existence.BACKUP, RecoverySource.BACKUP_ARCHIVE.existence)
        assertEquals(Existence.UNKNOWN, RecoverySource.CARVED_RAW.existence)
    }

    @Test fun duplicatesNeedIdenticalContent() {
        val content = mapOf("a" to "XYZ", "b" to "XYZ", "c" to "XYW", "d" to "Q")
        val items = listOf(
            Duplicates.Candidate("a", 3), Duplicates.Candidate("b", 3), Duplicates.Candidate("c", 3), Duplicates.Candidate("d", 1),
        )
        var fullReads = 0
        val groups = Duplicates.group(items, { content[it]!!.take(2) }, { fullReads++; content[it] })
        assertEquals(listOf(listOf("a", "b")), groups)
        assertEquals("d is unique by size and never hashed", 3, fullReads)
    }

    @Test fun metrics() {
        val m = RecoveryMetrics.of(setOf("a", "b", "c", "d"), listOf("a", "b", "x", "a"))
        assertEquals(2, m.truePositives)
        assertEquals(1, m.falsePositives)
        assertEquals(2, m.falseNegatives)
        assertEquals(2.0 / 3, m.precision, 1e-9)
        assertEquals(0.5, m.recall, 1e-9)
        assertEquals(4.0 / 7, m.f1, 1e-9)
    }
}
