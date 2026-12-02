package com.phoenix.recovery.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.data.ScanType
import com.phoenix.recovery.device.DeviceCapabilities
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.CategoryBar
import com.phoenix.recovery.ui.components.IconBubble
import com.phoenix.recovery.ui.components.Panel
import com.phoenix.recovery.ui.components.SectionTitle
import com.phoenix.recovery.ui.components.StatTile
import com.phoenix.recovery.ui.theme.Ember
import com.phoenix.recovery.ui.theme.Gold
import com.phoenix.recovery.ui.theme.categoryColor

@Composable
fun DashboardScreen(
    onLaunch: (ScanType) -> Unit,
    onGallery: () -> Unit,
    onHistory: () -> Unit,
    onAbout: () -> Unit,
    onSession: (Long) -> Unit,
) {
    val context = LocalContext.current
    val graph = appGraph()
    var caps by remember { mutableStateOf(DeviceCapabilities.read(context)) }
    LifecycleResumeEffect(Unit) {
        caps = DeviceCapabilities.read(context)
        onPauseOrDispose { }
    }
    val existence by graph.db.items().existenceCountsAll().collectAsState(emptyList())
    val categories by graph.db.items().categoryCountsAll().collectAsState(emptyList())
    val sessions by graph.db.sessions().observeAll().collectAsState(emptyList())
    val ex = existence.associate { it.existence to it.n }
    val cat = categories.associate { it.category to it.n }

    val mediaPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        caps = DeviceCapabilities.read(context)
    }
    fun requestMedia() {
        val p = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        mediaPerms.launch(p)
    }
    fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            runCatching { context.startActivity(i) }.onFailure { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else requestMedia()
    }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        item { Hero(onAbout) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile("Deleted media found", "${(ex[Existence.DELETED] ?: 0) + (ex[Existence.UNKNOWN] ?: 0)}", Ember, Modifier.weight(1f))
                StatTile("Hidden / cached (existing)", "${ex[Existence.EXISTING] ?: 0}", Color(0xFF7CC4FF), Modifier.weight(1f))
                StatTile("Backup copies", "${ex[Existence.BACKUP] ?: 0}", Gold, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            if (cat.isNotEmpty()) {
                Panel(onClick = onGallery) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Recovery Gallery", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, null)
                        }
                        Spacer(Modifier.height(10.dp))
                        CategoryBar(cat)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (c in ConfidenceCategory.entries) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(categoryColor(c)))
                                    Spacer(Modifier.width(4.dp))
                                    Text("${cat[c] ?: 0}", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
        item { SectionTitle("Recover") }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ModeCard(ScanType.QUICK, Icons.Default.Bolt, Ember, onLaunch)
                ModeCard(ScanType.DEEP, Icons.Default.TravelExplore, Color(0xFFFF9E6D), onLaunch)
                ModeCard(ScanType.IMAGE, Icons.Default.SdCard, Gold, onLaunch, title = "SD Card Recovery",
                    sub = "Deleted FAT32/exFAT files and free-space carving from a card image, USB reader or root")
                ModeCard(ScanType.HIDDEN, Icons.Default.VisibilityOff, Color(0xFF7CC4FF), onLaunch)
                ModeCard(ScanType.BACKUP, Icons.Default.Backup, Color(0xFF3DDC97), onLaunch)
            }
        }
        item { SectionTitle("This device") }
        item {
            Panel {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CapRow("All files access", caps.allFilesAccess,
                        if (caps.allFilesAccess) "Recycle bins, hidden folders and caches can be scanned"
                        else "Needed for recycle bins, hidden folders and caches. Optional.",
                        if (!caps.allFilesAccess) ("Grant" to ::requestAllFiles) else null)
                    CapRow("Media access", caps.mediaRead,
                        if (caps.mediaStoreTrash) "System trash (Android 11+) is readable" else "No system trash before Android 11",
                        if (!caps.mediaRead) ("Allow" to ::requestMedia) else null)
                    CapRow("Root", caps.rootBinaryPresent,
                        if (caps.rootBinaryPresent) "su found: raw SD-card acquisition available (asks when used)" else "Not rooted: raw block access only via a card image or USB reader",
                        null)
                    CapRow("USB OTG host", caps.usbHost, if (caps.usbHost) "USB card readers can be imaged (experimental)" else "No USB host support", null)
                    if (caps.fileBasedEncryption) {
                        Row(verticalAlignment = Alignment.Top) {
                            Icon(Icons.Default.WarningAmber, null, tint = Gold, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Internal storage is encrypted per file and freed blocks are trimmed. Deleted photos on internal storage " +
                                    "can only come back from trash, bins, caches, thumbnails or backups — never by carving, even with root.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        item { SectionTitle("Recent scans") }
        if (sessions.isEmpty()) item {
            Text("No scans yet. Start with a Quick Scan.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(sessions.take(3).size) { i ->
            val s = sessions[i]
            Panel(Modifier.padding(bottom = 8.dp), onClick = { onSession(s.id) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.titleMedium)
                        Text("${s.status.name.lowercase().replaceFirstChar { it.uppercase() }} · ${s.phase.ifBlank { s.message }}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, null)
                }
            }
        }
        item {
            Row(Modifier.padding(vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onGallery, Modifier.weight(1f)) { Icon(Icons.Default.PhotoLibrary, null); Spacer(Modifier.width(6.dp)); Text("Gallery") }
                OutlinedButton(onClick = onHistory, Modifier.weight(1f)) { Icon(Icons.Default.History, null); Spacer(Modifier.width(6.dp)); Text("History") }
            }
        }
    }
}

@Composable
private fun Hero(onAbout: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp).clip(RoundedCornerShape(26.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF3A1A0C), Color(0xFF1A1310), Color(0xFF121820)))).padding(20.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Phoenix", style = MaterialTheme.typography.displaySmall, color = Ember)
                Spacer(Modifier.width(8.dp))
                Text("Recovery", style = MaterialTheme.typography.displaySmall, color = Color(0xFFF3EDE7))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Finds what Android still holds of deleted photos and videos, validates every byte, and tells you exactly what each result is.",
                style = MaterialTheme.typography.bodyMedium, color = Color(0xFFD4CBC3),
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.WifiOff, null, tint = Gold, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Offline · no network permission · read-only scans", style = MaterialTheme.typography.labelMedium, color = Gold, modifier = Modifier.weight(1f))
                TextButton(onClick = onAbout) { Icon(Icons.Default.Info, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Limits") }
            }
        }
    }
}

@Composable
private fun ModeCard(type: ScanType, icon: ImageVector, tint: Color, onLaunch: (ScanType) -> Unit, title: String = type.title, sub: String = type.subtitle) {
    Panel(onClick = { onLaunch(type) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBubble(icon, tint)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CapRow(title: String, ok: Boolean, detail: String, action: Pair<String, () -> Unit>?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(if (ok) Icons.Default.CheckCircle else Icons.Default.WarningAmber, null,
            tint = if (ok) Color(0xFF3DDC97) else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (action != null) TextButton(onClick = action.second) { Text(action.first) }
    }
}
