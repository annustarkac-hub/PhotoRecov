package com.phoenix.recovery.scan

import android.os.StatFs
import com.phoenix.recovery.device.RootAccess
import com.phoenix.recovery.device.UsbImager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Read-only forensic acquisition of a raw device into an image file, before any analysis.
 *
 *  - The source is only ever read (`dd if=` as root, or SCSI READ(10) over USB).
 *  - The image is written to this app's storage on the *internal* volume, never to the device being
 *    imaged; free space is checked first.
 *  - The SHA-256 of the finished image is stored with the session (chain of custody) and printed in
 *    the report, so a later re-analysis can prove it used the same bytes.
 *  - Interrupted acquisitions resume from the bytes already copied (block aligned).
 */
object Acquisition {
    fun imageDir(ctx: ScanContext): File =
        File(ctx.app.getExternalFilesDir(null) ?: ctx.app.filesDir, "acquisitions").apply { mkdirs() }

    private fun checkSpace(dir: File, needed: Long) {
        val free = StatFs(dir.absolutePath).availableBytes
        if (free < needed + (256L shl 20)) {
            throw IllegalStateException(
                "Not enough free space for a read-only image: need %.1f GB, %.1f GB free on internal storage."
                    .format(needed / 1e9, free / 1e9),
            )
        }
    }

    /** Root path: `dd` streams the block device; resumes with skip=. Returns the image path. */
    suspend fun fromRootDevice(ctx: ScanContext, devicePath: String, sizeBytes: Long): String {
        val out = File(imageDir(ctx), "session${ctx.session.id}_${devicePath.substringAfterLast('/')}.img")
        checkSpace(out.parentFile!!, sizeBytes - out.length())
        val block = 4L shl 20
        var have = (out.length() / block) * block
        ctx.phase = "Acquiring $devicePath (read-only)"
        ctx.bytesTotal = sizeBytes
        val proc = RootAccess.openDeviceStream(devicePath, skipBlocks = have / block)
        try {
            FileOutputStream(out, true).channel.use { ch ->
                ch.truncate(have)
                val input = proc.inputStream
                val buf = ByteArray(1 shl 20)
                while (true) {
                    ctx.tick()
                    val n = input.read(buf)
                    if (n < 0) break
                    ch.write(java.nio.ByteBuffer.wrap(buf, 0, n))
                    have += n
                    ctx.bytesDone = have
                }
            }
        } finally {
            proc.destroy()
        }
        return finish(ctx, out)
    }

    /** USB OTG reader path (experimental, see UsbImager). */
    suspend fun fromUsb(ctx: ScanContext, reader: UsbImager.Reader): String {
        val (driver, closer) = UsbImager.open(ctx.app, reader)
        closer.use {
            val total = driver.blocks * driver.blockSize
            val out = File(imageDir(ctx), "session${ctx.session.id}_usb.img")
            checkSpace(out.parentFile!!, total - out.length())
            val startBlock = out.length() / driver.blockSize
            ctx.phase = "Acquiring ${reader.label} (read-only)"
            ctx.bytesTotal = total
            FileOutputStream(out, true).use { os ->
                os.channel.truncate(startBlock * driver.blockSize)
                val bad = UsbImager.image(driver, os, startBlock) { done, _ ->
                    ctx.bytesDone = done
                    ctx.tick()  // cancellation, battery and thermal checks between 1 MiB reads
                }
                if (bad > 0) ctx.phase = "Acquired with $bad unreadable blocks (written as zeros)"
            }
            return finish(ctx, out)
        }
    }

    private suspend fun finish(ctx: ScanContext, image: File): String {
        ctx.phase = "Hashing image (SHA-256)"
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(image).use { s ->
            val buf = ByteArray(1 shl 20)
            var done = 0L
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                done += n
                ctx.bytesDone = done
                if (done % (64L shl 20) < buf.size) ctx.tick()
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        val s = ctx.session.copy(sourceUri = image.absolutePath, acquisitionSha256 = sha)
        ctx.graph.db.sessions().update(s)
        ctx.session = s
        return image.absolutePath
    }
}
