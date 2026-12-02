package com.phoenix.recovery.ui.screens

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.device.DeviceCapabilities
import com.phoenix.recovery.device.RootAccess
import com.phoenix.recovery.device.UsbImager
import com.phoenix.recovery.scan.ScanPipeline
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.IconBubble
import com.phoenix.recovery.ui.components.Panel
import com.phoenix.recovery.ui.components.PhoenixTopBar
import com.phoenix.recovery.ui.components.SectionTitle
import com.phoenix.recovery.ui.components.formatBytes
import com.phoenix.recovery.ui.theme.Gold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun Bullet(ok: Boolean, text: String) {
    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Icon(if (ok) Icons.Default.Check else Icons.Default.Close, null,
            tint = if (ok) Color(0xFF3DDC97) else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Quick / Deep / Hidden: what will be scanned, what will not, then start. */
@Composable
fun ScanLaunchScreen(type: ScanType, onBack: () -> Unit, onStarted: (Long) -> Unit) {
    val context = LocalContext.current
    val graph = appGraph()
    val scope = rememberCoroutineScope()
    val caps = remember { DeviceCapabilities.read(context) }
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar(type.title, onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Text(type.subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SectionTitle("Will scan")
            Panel {
                Column {
                    if (type != ScanType.HIDDEN) Bullet(caps.mediaStoreTrash && caps.mediaRead, "System trash (MediaStore, Android 11+, up to 30 days)")
                    Bullet(caps.allFilesAccess, "Vendor recycle bins (Samsung, Xiaomi, Huawei, OPPO…) and LOST.DIR")
                    if (type != ScanType.HIDDEN) Bullet(caps.allFilesAccess, "Thumbnails of deleted photos (labelled as thumbnails, never as originals)")
                    if (type != ScanType.QUICK) Bullet(caps.allFilesAccess, "Hidden folders, .nomedia folders, app caches, files with missing extensions")
                    if (type == ScanType.DEEP) {
                        Bullet(caps.allFilesAccess, "Legacy .thumbdata blobs (carved byte by byte)")
                        Bullet(true, "Duplicate detection (identical content)")
                    }
                    Bullet(caps.roots.any { it.removable }, "SD card at file level" + if (caps.roots.any { it.removable }) "" else " (no SD card mounted)")
                }
            }
            SectionTitle("Cannot scan")
            Panel {
                Column {
                    Bullet(false, "Erased blocks of internal storage: encrypted per file and trimmed by the OS")
                    Bullet(false, "Android/data and Android/obb of other apps (blocked since Android 11)")
                    Bullet(false, "Deleted SD-card blocks: use SD Card Recovery (image, USB reader or root)")
                }
            }
            if (!caps.allFilesAccess) {
                Spacer(Modifier.height(12.dp))
                Text("Without All files access only the system trash can be read. Grant it from the dashboard for full coverage.",
                    style = MaterialTheme.typography.bodySmall, color = Gold)
            }
            Spacer(Modifier.height(12.dp))
            Text("Nothing is modified: scans only read. Results that exist (hidden or cached) are listed separately from deleted ones.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Button(
            onClick = { scope.launch { onStarted(graph.scans.start(type)) } },
            modifier = Modifier.fillMaxWidth().padding(18.dp).height(52.dp),
        ) { Text("Start ${type.title}") }
    }
}

/** SD card / disk image: image file (SAF), USB OTG reader, or root acquisition. */
@Composable
fun SdCardScreen(onBack: () -> Unit, onStarted: (Long) -> Unit) {
    val context = LocalContext.current
    val graph = appGraph()
    val scope = rememberCoroutineScope()
    val caps = remember { DeviceCapabilities.read(context) }
    var readers by remember { mutableStateOf(UsbImager.findReaders(context)) }
    var rootDevices by remember { mutableStateOf<List<RootAccess.BlockDevice>?>(null) }
    var rootError by remember { mutableStateOf<String?>(null) }
    var confirmRoot by remember { mutableStateOf<RootAccess.BlockDevice?>(null) }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            scope.launch { onStarted(graph.scans.start(ScanType.IMAGE, uri.toString(), uri.lastPathSegment ?: "Disk image")) }
        }
    }

    // USB permission result.
    val action = "com.phoenix.recovery.USB_PERMISSION"
    var pendingUsb by remember { mutableStateOf<UsbImager.Reader?>(null) }
    DisposableEffect(Unit) {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val r = pendingUsb ?: return
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    scope.launch { onStarted(graph.scans.start(ScanType.IMAGE, ScanPipeline.USB_PREFIX + r.device.deviceName, r.label)) }
                }
                pendingUsb = null
            }
        }
        ContextCompat.registerReceiver(context, rx, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(rx) }
    }

    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar("SD Card Recovery", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Text(
                "Deleted files on SD cards survive until their space is reused. Recovery needs raw, read-only access to the card's blocks. " +
                    "Android does not give apps that for a mounted card, so choose one of these ways:",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text("Stop using the card now: every new photo can overwrite what you want back.", style = MaterialTheme.typography.bodySmall, color = Gold)

            SectionTitle("1 · Card image (works on every phone)")
            Panel {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBubble(Icons.Default.InsertDriveFile, Gold)
                        Spacer(Modifier.width(12.dp))
                        Text("Pick a raw image (.img, .dd, .bin, fixed .vhd) of the card, made with a computer card reader " +
                            "(e.g. `dd`, Win32 Disk Imager, or Phoenix on another phone). The image is only read.",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { pickImage.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("Choose image file")
                    }
                }
            }

            SectionTitle("2 · USB OTG card reader (no root, experimental)")
            Panel {
                Column {
                    Text(
                        if (!caps.usbHost) "This phone has no USB host support."
                        else "Remove the card from the phone, put it in a USB card reader and connect it. Phoenix reads every block " +
                            "(SCSI READ only) into an image on internal storage, then analyzes the image. Not yet validated on real hardware.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (readers.isEmpty()) {
                        OutlinedButton(onClick = { readers = UsbImager.findReaders(context) }, modifier = Modifier.fillMaxWidth(), enabled = caps.usbHost) {
                            Icon(Icons.Default.Usb, null); Spacer(Modifier.width(8.dp)); Text("Look for USB readers")
                        }
                    }
                    for (r in readers) {
                        OutlinedButton(
                            onClick = {
                                val um = context.getSystemService(UsbManager::class.java)
                                if (um.hasPermission(r.device)) {
                                    scope.launch { onStarted(graph.scans.start(ScanType.IMAGE, ScanPipeline.USB_PREFIX + r.device.deviceName, r.label)) }
                                } else {
                                    pendingUsb = r
                                    val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                                    um.requestPermission(r.device, PendingIntent.getBroadcast(context, 0, Intent(action).setPackage(context.packageName), flags))
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Image ${r.label}") }
                    }
                }
            }

            SectionTitle("3 · Root (card stays in the phone)")
            Panel {
                Column {
                    Text(
                        "With root, the card's block device is read with dd (read-only) into an image on internal storage. " +
                            "Root does not make internal storage recoverable: it is encrypted per file and trimmed.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    rootError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    if (rootDevices == null) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) { RootAccess.confirm() }
                                    if (!ok) rootError = "Root was not granted (or this phone is not rooted)."
                                    else rootDevices = withContext(Dispatchers.IO) { RootAccess.listBlockDevices() }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(), enabled = caps.rootBinaryPresent,
                        ) { Icon(Icons.Default.Security, null); Spacer(Modifier.width(8.dp)); Text(if (caps.rootBinaryPresent) "Request root" else "No root on this phone") }
                    }
                    rootDevices?.let { list ->
                        if (list.isEmpty()) Text("No block devices listed.", style = MaterialTheme.typography.bodySmall)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (d in list.sortedByDescending { it.likelyRemovable }) {
                                OutlinedButton(onClick = { confirmRoot = d }, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Text("${d.name} · ${formatBytes(d.sizeBytes)}")
                                        if (d.note.isNotEmpty()) Text(d.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    confirmRoot?.let { d ->
        AlertDialog(
            onDismissRequest = { confirmRoot = null },
            title = { Text("Acquire ${d.name}?") },
            text = {
                Text("Phoenix will read ${formatBytes(d.sizeBytes)} from ${d.path} with dd (read-only) into an image on internal storage, " +
                    "hash it (SHA-256), then analyze the image. This needs that much free space." +
                    if (!d.likelyRemovable) "\n\nThis does not look like an SD card. Internal partitions are encrypted; carving them will not find usable media." else "")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRoot = null
                    scope.launch { onStarted(graph.scans.start(ScanType.IMAGE, "${ScanPipeline.ROOT_PREFIX}${d.path}|${d.sizeBytes}", d.name)) }
                }) { Text("Acquire") }
            },
            dismissButton = { TextButton(onClick = { confirmRoot = null }) { Text("Cancel") } },
        )
    }
}

/** Backup recovery from a folder or cloud provider the user picks (SAF). */
@Composable
fun BackupScreen(onBack: () -> Unit, onStarted: (Long) -> Unit) {
    val context = LocalContext.current
    val graph = appGraph()
    val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            scope.launch { onStarted(graph.scans.start(ScanType.BACKUP, uri.toString(), uri.lastPathSegment ?: "Backup folder")) }
        }
    }
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar("Backup Recovery", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Text("Copies of your photos may still exist in backups even when every trace on the phone is gone.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SectionTitle("Sources")
            Panel {
                Column {
                    Bullet(true, "A local backup folder, a USB drive, or a copy from your computer")
                    Bullet(true, "ZIP archives (exported backups, Google Takeout parts) — listed entry by entry")
                    Bullet(true, "Cloud folders of providers that appear in the system file picker (Drive, OneDrive, Dropbox, Nextcloud…)")
                }
            }
            SectionTitle("Privacy")
            Panel {
                Column {
                    Bullet(true, "Phoenix has no internet permission: it cannot upload anything")
                    Bullet(true, "Cloud files are fetched by the provider you pick, only when you pick it")
                    Bullet(true, "Backup copies are labelled as backups, not as recovered deleted files")
                }
            }
        }
        Button(onClick = { pick.launch(null) }, modifier = Modifier.fillMaxWidth().padding(18.dp).height(52.dp)) {
            Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("Choose backup folder")
        }
    }
}
