package com.phoenix.recovery.io

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.phoenix.recovery.core.json.MiniJson
import com.phoenix.recovery.data.LocationType
import com.phoenix.recovery.data.RecoveredItem
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.ZipInputStream

/** Read-only access to the bytes of containers and results. Nothing here can write to a source. */
object ItemBytes {
    /** Opens a container (content:// URI or absolute path) read-only. */
    fun openContainer(context: Context, ref: String): ParcelFileDescriptor =
        if (ref.startsWith("content://")) {
            context.contentResolver.openFileDescriptor(Uri.parse(ref), "r") ?: throw IOException("cannot open $ref")
        } else {
            ParcelFileDescriptor.open(File(ref), ParcelFileDescriptor.MODE_READ_ONLY)
        }

    fun containerInput(context: Context, ref: String): InputStream =
        if (ref.startsWith("content://")) context.contentResolver.openInputStream(Uri.parse(ref)) ?: throw IOException("cannot open $ref")
        else FileInputStream(ref)

    fun extents(item: RecoveredItem): List<Pair<Long, Long>> {
        val json = item.extentsJson ?: return listOf(item.offset to item.length)
        return MiniJson.arr(json).map { e -> (e as List<*>).let { (it[0] as Number).toLong() to (it[1] as Number).toLong() } }
    }

    /** A stream of exactly the result's bytes (bounded to item.length). Caller closes it. */
    fun open(context: Context, item: RecoveredItem): InputStream = when (item.locationType) {
        LocationType.FILE -> Bounded(FileInputStream(item.path!!), item.length)
        LocationType.CONTENT_URI -> context.contentResolver.openInputStream(Uri.parse(item.uri))
            ?: throw IOException("cannot open ${item.uri}")
        LocationType.IMAGE_RANGE -> {
            val pfd = openContainer(context, item.containerUri!!)
            ExtentStream(pfd, extents(item), item.length)
        }
        LocationType.ZIP_ENTRY -> {
            val zis = ZipInputStream(containerInput(context, item.containerUri!!))
            var e = zis.nextEntry
            while (e != null && e.name != item.entryName) e = zis.nextEntry
            if (e == null) { zis.close(); throw IOException("entry ${item.entryName} not found") }
            Bounded(zis, item.length)
        }
    }

    private class Bounded(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (left <= 0) return -1
            val b = super.read()
            if (b >= 0) left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    /** Reads extents of a container with positional reads (pread); never seeks a shared offset. */
    private class ExtentStream(
        private val pfd: ParcelFileDescriptor,
        private val ext: List<Pair<Long, Long>>,
        total: Long,
    ) : InputStream() {
        private val channel: FileChannel = FileInputStream(pfd.fileDescriptor).channel
        private var idx = 0
        private var within = 0L
        private var left = total

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (idx < ext.size && within >= ext[idx].second) { idx++; within = 0 }
            if (left <= 0 || idx >= ext.size) return -1
            val take = minOf(len.toLong(), ext[idx].second - within, left).toInt()
            val n = channel.read(ByteBuffer.wrap(b, off, take), ext[idx].first + within)
            if (n <= 0) return -1
            within += n
            left -= n
            return n
        }

        override fun close() {
            channel.close()
            pfd.close()
        }
    }
}
