package com.phoenix.recovery.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.storage.StorageManager
import androidx.core.content.ContextCompat
import java.io.File

/** A storage root the file-level scanners can walk. */
data class StorageRoot(val dir: File, val label: String, val removable: Boolean)

/** What this device + grant set allows. Shown on the dashboard so limits are never hidden. */
data class Capabilities(
    val sdk: Int,
    val allFilesAccess: Boolean,
    val mediaRead: Boolean,
    val mediaStoreTrash: Boolean,
    val notifications: Boolean,
    val usbHost: Boolean,
    val rootBinaryPresent: Boolean,
    val roots: List<StorageRoot>,
    val fileBasedEncryption: Boolean,
) {
    val canWalkStorage: Boolean get() = allFilesAccess
}

object DeviceCapabilities {
    fun read(context: Context): Capabilities {
        val sdk = Build.VERSION.SDK_INT
        val allFiles = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        val media = if (sdk >= 33) {
            granted(context, Manifest.permission.READ_MEDIA_IMAGES) && granted(context, Manifest.permission.READ_MEDIA_VIDEO)
        } else granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        val notif = sdk < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)
        return Capabilities(
            sdk = sdk,
            allFilesAccess = allFiles,
            mediaRead = media || allFiles,
            mediaStoreTrash = sdk >= 30,
            notifications = notif,
            usbHost = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST),
            rootBinaryPresent = RootAccess.binaryPresent(),
            roots = storageRoots(context),
            // Android 10+ devices launched with FBE: deleted blocks of internal storage are unreadable
            // ciphertext even with root, and TRIM usually discards them.
            fileBasedEncryption = sdk >= 29,
        )
    }

    private fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED

    fun storageRoots(context: Context): List<StorageRoot> {
        val out = mutableListOf<StorageRoot>()
        val sm = context.getSystemService(StorageManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
            for (v in sm.storageVolumes) {
                val dir = v.directory ?: continue
                out += StorageRoot(dir, v.getDescription(context), v.isRemovable)
            }
        } else {
            @Suppress("DEPRECATION")
            out += StorageRoot(Environment.getExternalStorageDirectory(), "Internal shared storage", false)
            // Removable volumes: the part of an app-specific dir before "/Android/".
            context.getExternalFilesDirs(null).drop(1).filterNotNull().forEach { f ->
                val root = f.absolutePath.substringBefore("/Android/")
                out += StorageRoot(File(root), "SD card", true)
            }
        }
        return out.distinctBy { it.dir.absolutePath }
    }
}

/**
 * Battery and thermal management for long scans. Returns a per-block throttle delay, or asks the
 * scan to pause. Never runs a heavy scan on a hot or nearly empty phone.
 */
class ResourceGovernor(context: Context) {
    sealed interface Decision {
        data class Run(val throttleMs: Int) : Decision
        data class Pause(val reason: String) : Decision
    }

    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)

    fun decide(): Decision {
        val pct = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val charging = battery?.isCharging ?: true
        if (pct in 0..9 && !charging) return Decision.Pause("Paused: battery below 10 %. Connect a charger and resume.")
        if (Build.VERSION.SDK_INT >= 29 && power != null) {
            return when (power.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT -> Decision.Run(0)
                PowerManager.THERMAL_STATUS_MODERATE -> Decision.Run(25)
                PowerManager.THERMAL_STATUS_SEVERE -> Decision.Run(150)
                else -> Decision.Pause("Paused: the device is too hot. Resume when it has cooled down.")
            }
        }
        return Decision.Run(if (power?.isPowerSaveMode == true) 25 else 0)
    }
}
