package com.phoenix.recovery.device

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Optional root features. Nothing here runs unless the user explicitly starts a root acquisition.
 *
 * What root does and does not give (shown in the UI):
 *  - Raw read access to block devices, e.g. an SD card (/dev/block/mmcblk1) — so deleted FAT/exFAT
 *    entries and free space can be analyzed without removing the card.
 *  - It does NOT make internal storage recoverable on modern phones: /data is file-based encrypted
 *    (FBE) and freed blocks are TRIMmed; raw blocks are ciphertext or zeros.
 *  - Acquisition is read-only: `dd if=<device>` streams into this app; nothing is ever written to
 *    the source device, and the image is never written to the device being imaged.
 */
object RootAccess {
    private val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su", "/system_ext/bin/su")

    fun binaryPresent(): Boolean = SU_PATHS.any { File(it).exists() }

    /** Prompts the root manager; true only if a shell really runs as uid 0. */
    fun confirm(): Boolean = runCatching {
        val p = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(20, TimeUnit.SECONDS) && out.lines().lastOrNull() == "0"
    }.getOrDefault(false)

    data class BlockDevice(val name: String, val path: String, val sizeBytes: Long, val likelyRemovable: Boolean, val note: String)

    /** Lists whole block devices and partitions from /proc/partitions (readable as root). */
    fun listBlockDevices(): List<BlockDevice> {
        val text = runRoot("cat /proc/partitions") ?: return emptyList()
        return text.lines().drop(2).mapNotNull { line ->
            val c = line.trim().split(Regex("\\s+"))
            if (c.size < 4) return@mapNotNull null
            val name = c[3]
            val blocks = c[2].toLongOrNull() ?: return@mapNotNull null
            if (name.startsWith("loop") || name.startsWith("ram") || name.startsWith("zram") || name.startsWith("dm-")) return@mapNotNull null
            val removable = name.startsWith("mmcblk1") || name.startsWith("sd") && !name.startsWith("sda")
            val note = when {
                name.startsWith("mmcblk1") -> "Usually the SD card"
                name.startsWith("sd") -> "USB / UFS device"
                name.startsWith("mmcblk0") -> "Internal eMMC: user data is encrypted (FBE); carving will not find usable media"
                else -> ""
            }
            BlockDevice(name, "/dev/block/$name", blocks * 1024, removable, note)
        }
    }

    fun runRoot(cmd: String): String? = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText()
        if (p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) out else null
    }.getOrNull()

    /**
     * Starts `dd` reading the device from block [skipBlocks] (4 MiB blocks); the caller consumes
     * [Process.getInputStream]. Read-only: there is no `of=`, dd writes only to its stdout.
     */
    fun openDeviceStream(devicePath: String, skipBlocks: Long = 0): Process {
        require(devicePath.matches(Regex("^/dev/block/[A-Za-z0-9_.:/-]+$"))) { "unexpected device path" }
        require(skipBlocks >= 0)
        return ProcessBuilder("su", "-c", "dd if='$devicePath' bs=4194304 skip=$skipBlocks 2>/dev/null").start()
    }
}
