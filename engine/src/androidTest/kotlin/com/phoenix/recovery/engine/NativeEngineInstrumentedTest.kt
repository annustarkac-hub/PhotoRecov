package com.phoenix.recovery.engine

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Runs the native engine on-device against the real-encoder fixtures (engine/src/test/fixtures). */
@RunWith(AndroidJUnit4::class)
class NativeEngineInstrumentedTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().context
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fixture(name: String): File {
        val f = File(target.cacheDir, name)
        ctx.assets.open(name).use { input -> f.outputStream().use { input.copyTo(it) } }
        return f
    }

    @Test fun validatesEveryFixture() {
        val expected = mapOf(
            "baseline_420.jpg" to MediaFormat.JPEG, "image.png" to MediaFormat.PNG, "lossy.webp" to MediaFormat.WEBP,
            "image.heic" to MediaFormat.HEIC, "video.mp4" to MediaFormat.MP4, "video.mov" to MediaFormat.MOV,
            "video.3gp" to MediaFormat.THREE_GP, "video.mkv" to MediaFormat.MKV, "video.webm" to MediaFormat.WEBM,
        )
        for ((name, fmt) in expected) {
            val f = fixture(name)
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val facts = RecoveryEngine.analyze(pfd.fd)
                assertEquals(name, fmt, facts.format)
                assertEquals(name, Integrity.COMPLETE, facts.integrity)
                assertEquals(name, f.length(), facts.length)
            }
        }
    }

    @Test fun carvesFilesOutOfABlob() {
        val a = fixture("baseline_420.jpg").readBytes()
        val b = fixture("video.mp4").readBytes()
        val blob = File(target.cacheDir, "blob.img")
        blob.outputStream().use { o ->
            o.write(ByteArray(4096) { (it * 31).toByte() })
            o.write(a)
            o.write(ByteArray((512 - (4096 + a.size) % 512) % 512))
            o.write(b)
            o.write(ByteArray(8192))
        }
        ParcelFileDescriptor.open(blob, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            RecoveryEngine.carve(pfd.fd, RecoveryEngine.CarveOptions(threads = 2)).use { s ->
                val hits = mutableListOf<com.phoenix.recovery.core.json.NativeResults.CarveHit>()
                while (true) {
                    val p = s.poll()
                    hits += p.hits
                    if (p.finished) break
                    Thread.sleep(20)
                }
                assertTrue(hits.any { it.offset == 4096L && it.media.length == a.size.toLong() && it.media.integrity == Integrity.COMPLETE })
                assertTrue(hits.any { it.media.format == MediaFormat.MP4 && it.media.length == b.size.toLong() })
            }
        }
    }
}
