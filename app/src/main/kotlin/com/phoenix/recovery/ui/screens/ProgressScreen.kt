package com.phoenix.recovery.ui.screens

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
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.phoenix.recovery.data.SessionStatus
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.CategoryBar
import com.phoenix.recovery.ui.components.CategoryLegend
import com.phoenix.recovery.ui.components.Panel
import com.phoenix.recovery.ui.components.PhoenixTopBar
import com.phoenix.recovery.ui.components.SectionTitle
import com.phoenix.recovery.ui.components.formatBytes
import com.phoenix.recovery.ui.theme.Gold
import kotlinx.coroutines.launch

/** Live progress of one scan: phase, bytes/files, counts by confidence and by source; pause/resume/cancel. */
@Composable
fun ProgressScreen(id: Long, onBack: () -> Unit, onResults: () -> Unit, onReport: () -> Unit) {
    val graph = appGraph()
    val scope = rememberCoroutineScope()
    val session by graph.db.sessions().observe(id).collectAsState(null)
    val cats by graph.db.items().categoryCounts(id).collectAsState(emptyList())
    val sources by graph.db.items().sourceCounts(id).collectAsState(emptyList())
    val s = session
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar(s?.title ?: "Scan", onBack)
        if (s == null) return@Column
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Panel {
                Column {
                    Text(
                        when (s.status) {
                            SessionStatus.QUEUED -> "Waiting to start…"
                            SessionStatus.RUNNING -> s.phase.ifBlank { "Scanning…" }
                            SessionStatus.PAUSE_REQUESTED -> "Pausing…"
                            SessionStatus.PAUSED -> "Paused"
                            SessionStatus.COMPLETED -> "Completed"
                            SessionStatus.CANCELLED -> "Cancelled"
                            SessionStatus.FAILED -> "Failed"
                        },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (s.message.isNotBlank()) Text(s.message, style = MaterialTheme.typography.bodySmall, color = Gold)
                    Spacer(Modifier.height(12.dp))
                    if (s.status.active) {
                        if (s.bytesTotal > 0) {
                            LinearProgressIndicator(progress = { (s.bytesDone.toFloat() / s.bytesTotal).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                    }
                    val parts = buildList {
                        if (s.bytesTotal > 0) add("${formatBytes(s.bytesDone)} of ${formatBytes(s.bytesTotal)}")
                        add("${s.filesExamined} files / candidates examined")
                    }
                    Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    s.acquisitionSha256?.let {
                        Text("Image SHA-256 ${it.take(16)}…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            val counts = cats.associate { it.category to it.n }
            SectionTitle("Found · ${counts.values.sum()}")
            Panel {
                Column {
                    CategoryBar(counts)
                    Spacer(Modifier.height(12.dp))
                    CategoryLegend(counts)
                }
            }
            if (sources.isNotEmpty()) {
                SectionTitle("By source")
                Panel {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (src in sources.sortedByDescending { it.n }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(src.source.title, style = MaterialTheme.typography.bodyMedium)
                                    Text(src.source.existence.title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("${src.n}", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        Row(Modifier.fillMaxWidth().padding(18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            when (s.status) {
                SessionStatus.RUNNING, SessionStatus.QUEUED -> {
                    OutlinedButton(onClick = { scope.launch { graph.scans.pause(id) } }, Modifier.weight(1f)) { Icon(Icons.Default.Pause, null); Spacer(Modifier.width(6.dp)); Text("Pause") }
                    OutlinedButton(onClick = { scope.launch { graph.scans.cancel(id) } }, Modifier.weight(1f)) { Icon(Icons.Default.Close, null); Spacer(Modifier.width(6.dp)); Text("Cancel") }
                }
                SessionStatus.PAUSED, SessionStatus.FAILED -> {
                    Button(onClick = { scope.launch { graph.scans.resume(id) } }, Modifier.weight(1f)) { Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Resume") }
                }
                else -> OutlinedButton(onClick = onReport, Modifier.weight(1f)) { Icon(Icons.Default.Assessment, null); Spacer(Modifier.width(6.dp)); Text("Report") }
            }
            Button(onClick = onResults, Modifier.weight(1f)) { Icon(Icons.Default.PhotoLibrary, null); Spacer(Modifier.width(6.dp)); Text("Results") }
        }
    }
}
