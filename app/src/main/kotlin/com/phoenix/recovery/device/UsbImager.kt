package com.phoenix.recovery.device

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.driver.BlockDeviceDriverFactory
import me.jahnen.libaums.core.usb.UsbCommunicationFactory
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Raw, read-only access to USB mass-storage devices (OTG card readers) without root, through the
 * Android USB host API and libaums' SCSI Bulk-Only-Transport driver (Apache-2.0).
 *
 * EXPERIMENTAL: implemented against libaums 0.10.0's public API and the USB Mass Storage BOT spec,
 * but not yet validated on physical hardware in this project (see docs/LIMITATIONS.md). Only SCSI READ
 * commands are issued; [BlockDeviceDriver.write] is never called.
 */
object UsbImager {
    data class Reader(val device: UsbDevice, val iface: UsbInterface, val inEp: UsbEndpoint, val outEp: UsbEndpoint) {
        val label: String get() = listOfNotNull(device.manufacturerName, device.productName).joinToString(" ").ifBlank { device.deviceName }
    }

    fun findReaders(context: Context): List<Reader> {
        val um = context.getSystemService(UsbManager::class.java) ?: return emptyList()
        val out = mutableListOf<Reader>()
        for (d in um.deviceList.values) {
            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)
                // Mass storage, SCSI transparent command set, Bulk-Only Transport.
                if (itf.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE || itf.interfaceSubclass != 6 || itf.interfaceProtocol != 80) continue
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
                if (inEp != null && outEp != null) out += Reader(d, itf, inEp, outEp)
            }
        }
        return out
    }

    /** Opens the block device of LUN 0. Requires USB permission for the device. */
    fun open(context: Context, r: Reader): Pair<BlockDeviceDriver, AutoCloseable> {
        val um = context.getSystemService(UsbManager::class.java)
        val comm = UsbCommunicationFactory.createUsbCommunication(um, r.device, r.iface, r.outEp, r.inEp)
        val driver = BlockDeviceDriverFactory.createBlockDevice(comm, 0)
        driver.init()
        return driver to AutoCloseable { runCatching { comm.close() } }
    }

    /**
     * Copies every block from [startBlock] to [out] (an image file on other storage). Unreadable
     * blocks are written as zeros and counted. Returns the number of unreadable blocks.
     */
    suspend fun image(
        driver: BlockDeviceDriver,
        out: OutputStream,
        startBlock: Long = 0,
        onProgress: suspend (bytesDone: Long, total: Long) -> Unit,
    ): Long {
        val bs = driver.blockSize
        val total = driver.blocks * bs
        val perRead = maxOf(1, (1 shl 20) / bs)
        val buf = ByteBuffer.allocate(perRead * bs)
        var block = startBlock
        var bad = 0L
        while (block < driver.blocks) {
            val n = minOf(perRead.toLong(), driver.blocks - block).toInt()
            buf.clear()
            buf.limit(n * bs)
            try {
                driver.read(block, buf)
            } catch (e: Exception) {
                bad += n
                buf.clear(); buf.limit(n * bs)
                buf.put(ByteArray(n * bs))
            }
            val arr = buf.array()
            out.write(arr, 0, n * bs)
            block += n
            onProgress(block * bs, total)
        }
        return bad
    }
}
