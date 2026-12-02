package com.phoenix.recovery.ui.screens

import android.net.Uri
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.phoenix.recovery.core.classify.PathClassifier
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.engine.RecoveryEngine
import com.phoenix.recovery.report.ReportExporter
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.CategoryBar
import com.phoenix.recovery.ui.components.CategoryLegend
import com.phoenix.recovery.ui.components.Panel
import com.phoenix.recovery.ui.components.PhoenixTopBar
import com.phoenix.recovery.ui.components.SectionTitle
import com.phoenix.recovery.ui.components.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryScreen(onBack: () -> Unit, onOpen: (Long) -> Unit, onReport: (Long) -> Unit) {
    val graph = appGraph()
    val scope = rememberCoroutineScope()
    val sessions by graph.db.sessions().observeAll().collectAsState(emptyList())
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar("Scan History", onBack)
        if (sessions.isEmpty()) Text("No scans yet.", Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sessions, key = { it.id }) { s ->
                Panel(onClick = { onOpen(s.id) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${s.title} #${s.id}", style = MaterialTheme.typography.titleMedium)
                            Text(DateFormat.getDateTimeInstance().format(Date(s.startedAt)) + " · " + s.status.name.lowercase(),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (s.sourceLabel.isNotBlank()) Text(s.sourceLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = { onReport(s.id) }) { Text("Report") }
                        IconButton(onClick = { scope.launch { graph.scans.delete(s.id) } }) { Icon(Icons.Default.Delete, "Delete scan and its results list") }
                    }
                }
            }
        }
    }
}

@Composable
fun ReportScreen(id: Long, onBack: () -> Unit, onResults: (Long) -> Unit) {
    val graph = appGraph()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by graph.db.sessions().observe(id).collectAsState(null)
    val items by graph.db.items().observeSession(id).collectAsState(emptyList())
    var status by remember { mutableStateOf<String?>(null) }
    val s = session
    val onSaved: (Boolean) -> Unit = { ok -> status = if (ok) "Report saved." else "Could not save the report." }
    val json = rememberExporter("application/json", onSaved) { ReportExporter.json(s!!, items, RecoveryEngine.version) }
    val csv = rememberExporter("text/csv", onSaved) { ReportExporter.csv(items) }
    val html = rememberExporter("text/html", onSaved) { ReportExporter.html(s!!, items, RecoveryEngine.version) }
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar("Recovery Report", onBack)
        if (s == null) return@Column
        val sum = ReportExporter.summary(items)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Text("${s.title} #${s.id}", style = MaterialTheme.typography.headlineSmall)
            Text(DateFormat.getDateTimeInstance().format(Date(s.startedAt)) + " · " + s.status.name.lowercase() +
                " · ${s.filesExamined} examined" + if (s.bytesDone > 0) " · ${formatBytes(s.bytesDone)} scanned" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            s.acquisitionSha256?.let { Text("Acquired image SHA-256: $it", style = MaterialTheme.typography.labelSmall) }
            SectionTitle("Confidence")
            Panel { Column { CategoryBar(sum.byCategory); Spacer(Modifier.height(12.dp)); CategoryLegend(sum.byCategory) } }
            SectionTitle("Deleted vs existing")
            Panel {
                Column {
                    for (e in Existence.entries) Row { Text(e.title, Modifier.weight(1f)); Text("${sum.byExistence[e] ?: 0}") }
                    Spacer(Modifier.height(8.dp))
                    Text("Existing hidden/cached files and backups are never counted as recovered deleted files. No recovery percentage is estimated.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            SectionTitle("By source")
            Panel { Column { for ((k, v) in sum.bySource.entries.sortedByDescending { it.value }) Row { Text(k, Modifier.weight(1f)); Text("$v") } } }
            SectionTitle("Export (saved only where you choose)")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { json.launch("phoenix-report-${s.id}.json") }) { Text("JSON") }
                OutlinedButton(onClick = { csv.launch("phoenix-report-${s.id}.csv") }) { Text("CSV") }
                OutlinedButton(onClick = { html.launch("phoenix-report-${s.id}.html") }) { Text("HTML") }
            }
            status?.let { Text(it, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { onResults(s.id) }, Modifier.fillMaxWidth()) { Text("Open results") }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** A "save as" launcher that writes a generated report to the document the user creates. */
@Composable
private fun rememberExporter(mime: String, onDone: (Boolean) -> Unit, make: () -> String): androidx.activity.result.ActivityResultLauncher<String> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri: Uri? ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "w")!!.use { it.write(make().toByteArray()) } }.isSuccess
            }
            onDone(ok)
        }
    }
}

@Composable
fun AboutScreen(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar("How recovery works · Limits", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Para("What can come back",
                "• Items in the system trash (Android 11+, about 30 days) — complete originals.\n" +
                    "• Vendor gallery recycle bins and LOST.DIR — originals while they last.\n" +
                    "• Thumbnails of deleted photos — reduced copies, always labelled as thumbnails.\n" +
                    "• Hidden, cached and unlabelled media that still exist — listed as existing, not as deleted.\n" +
                    "• Backups in folders, archives and cloud providers you pick.\n" +
                    "• SD cards (FAT32/exFAT): deleted entries and free space, from a card image, a USB reader or root — " +
                    "including fragmented files, reassembled only when every content unit verifies.")
            Para("What cannot",
                "Internal storage of phones from Android 10 on is encrypted per file, and the flash controller erases " +
                    "freed blocks (TRIM). Deleted photos on internal storage leave no readable bytes; no app, rooted or not, " +
                    "can carve them. Phoenix never claims otherwise and never estimates a recovery percentage.")
            Para("Confidence categories",
                "Verified original — complete, and every compressed block / chunk / video sample checks out, or found intact at an exact file location.\n" +
                    "Valid but incomplete — part of the file decodes; the counts shown are measured.\n" +
                    "Thumbnail/cache — a reduced copy; never presented as the original.\n" +
                    "Unverified candidate — structurally plausible but its content cannot be verified.\n" +
                    "Invalid/corrupted — not usable (e.g. overwritten).")
            Para("Safety", "Scans only read. Restores copy to internal storage or a folder you pick. Raw devices are imaged read-only and hashed (SHA-256) before analysis. The app has no internet permission.")
            Para("Known recycle-bin locations", PathClassifier.KNOWN_BINS.joinToString("\n") { "${it.first} — ${it.second}" })
            Para("Open source",
                "Native engine: Phoenix (Apache-2.0), written for this app.\n" +
                    "libaums — USB mass storage (Apache-2.0).\n" +
                    "AndroidX, Jetpack Compose, Room, WorkManager (Apache-2.0); Coil (Apache-2.0).\n" +
                    "Studied, not linked: TestDisk/PhotoRec (GPL-2.0+, benchmark reference), eslamfaisal/android-file-recovery (MIT), " +
                    "Android-Forensic-Analysis-Toolkit (MIT); benchmark method after the RELIC dataset (CC0).\n" +
                    "Engine ${RecoveryEngine.version}")
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Para(title: String, body: String) {
    SectionTitle(title)
    Panel { Text(body, style = MaterialTheme.typography.bodyMedium) }
}
