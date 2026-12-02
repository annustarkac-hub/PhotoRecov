package com.phoenix.recovery.scan

import android.os.Build
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.device.DeviceCapabilities
import com.phoenix.recovery.device.UsbImager

/**
 * The ordered, resumable phases of each scan type. A finished phase is recorded in the session, so a
 * resumed scan continues with the next one (and carving continues from its byte checkpoint).
 */
object ScanPipeline {
    /** Source references for scans of raw devices. */
    const val ROOT_PREFIX = "root:"   // root:/dev/block/mmcblk1|<sizeBytes>
    const val USB_PREFIX = "usb:"     // usb:<UsbDevice.deviceName>

    data class Phase(val name: String, val run: suspend (ScanContext) -> Unit)

    fun phases(type: ScanType): List<Phase> {
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        return when (type) {
            ScanType.QUICK -> listOf(
                Phase("System trash") { TrashScanner.scan(it) },
                Phase("Recycle bins and thumbnails") { walk(it, StorageScanner.Mode.QUICK) },
            )
            ScanType.HIDDEN -> listOf(
                Phase("Hidden media") { walk(it, StorageScanner.Mode.HIDDEN) },
            )
            ScanType.DEEP -> listOf(
                Phase("System trash") { TrashScanner.scan(it) },
                Phase("All files") { ctx ->
                    val blobs = walk(ctx, StorageScanner.Mode.DEEP)
                    StorageScanner.carveThumbBlobs(ctx, blobs)
                },
                Phase("Duplicate detection") { DuplicateMarker.run(it) },
            )
            ScanType.IMAGE -> listOf(
                Phase("Acquire (read-only)") { acquireIfNeeded(it) },
                Phase("File-system entries") { ImageScanner.fsEntries(it) },
                Phase("Carving free space") { ImageScanner.carve(it, threads) },
            )
            ScanType.BACKUP -> listOf(
                Phase("Backup folder") { BackupScanner.scan(it) },
                Phase("Duplicate detection") { DuplicateMarker.run(it) },
            )
        }
    }

    private suspend fun walk(ctx: ScanContext, mode: StorageScanner.Mode): List<StorageScanner.ThumbBlob> {
        val caps = DeviceCapabilities.read(ctx.app)
        ctx.trashCoveredByMediaStore = Build.VERSION.SDK_INT >= 30 && caps.mediaRead
        if (!caps.canWalkStorage) {
            ctx.phase = "Skipped: needs All files access"
            return emptyList()
        }
        return StorageScanner.scan(ctx, mode)
    }

    private suspend fun acquireIfNeeded(ctx: ScanContext) {
        val ref = ctx.session.sourceUri ?: error("no source selected")
        when {
            ref.startsWith(ROOT_PREFIX) -> {
                val (dev, size) = ref.removePrefix(ROOT_PREFIX).split('|').let { it[0] to it[1].toLong() }
                Acquisition.fromRootDevice(ctx, dev, size)
            }
            ref.startsWith(USB_PREFIX) -> {
                val name = ref.removePrefix(USB_PREFIX)
                val reader = UsbImager.findReaders(ctx.app).firstOrNull { it.device.deviceName == name }
                    ?: error("USB reader $name is no longer connected")
                Acquisition.fromUsb(ctx, reader)
            }
            else -> Unit  // already an image file or a SAF document: analyze in place, read-only
        }
    }
}
