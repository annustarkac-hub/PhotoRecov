package com.phoenix.recovery.ui.screens

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.core.model.RecoverySource
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.restore.RestoreManager
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.CategoryBadge
import com.phoenix.recovery.ui.components.ItemThumb
import com.phoenix.recovery.ui.components.PhoenixTopBar
import com.phoenix.recovery.ui.components.formatBytes
import com.phoenix.recovery.ui.theme.Ember
import com.phoenix.recovery.ui.theme.categoryColor
import kotlinx.coroutines.launch

private enum class KindFilter(val title: String) { ALL("All"), PHOTOS("Photos"), VIDEOS("Videos") }
private enum class ExistFilter(val title: String) { ALL("Everything"), DELETED("Deleted"), EXISTING("Hidden / cached"), BACKUP("Backups") }

@Composable
fun GalleryScreen(sessionId: Long, onBack: () -> Unit, onOpen: (Long) -> Unit) {
    val graph = appGraph()
    val context = LocalContext.current
    val all by (if (sessionId >= 0) graph.db.items().observeSession(sessionId) else graph.db.items().observeAll()).collectAsState(emptyList())
    var cat by rememberSaveable { mutableStateOf<ConfidenceCategory?>(null) }
    var kind by rememberSaveable { mutableStateOf(KindFilter.ALL) }
    var exist by rememberSaveable { mutableStateOf(ExistFilter.ALL) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var showRestore by remember { mutableStateOf(false) }
    val progress by graph.restore.progress.collectAsState()

    // Most useful first: verified originals, then partial, thumbnails, unverified, invalid; deleted
    // before existing; larger (usually originals) first.
    val items = all.sortedWith(compareBy<RecoveredItem>({ it.category.ordinal }, { it.existence.ordinal }, { -it.length })).filter { i ->
        (cat == null || i.category == cat) &&
            when (kind) { KindFilter.ALL -> true; KindFilter.PHOTOS -> !i.isVideo; KindFilter.VIDEOS -> i.isVideo } &&
            when (exist) {
                ExistFilter.ALL -> true
                ExistFilter.DELETED -> i.existence == Existence.DELETED || i.existence == Existence.UNKNOWN
                ExistFilter.EXISTING -> i.existence == Existence.EXISTING
                ExistFilter.BACKUP -> i.existence == Existence.BACKUP
            }
    }
    val chosen = all.filter { it.id in selected }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val list = chosen
            graph.appScope.launch { graph.restore.restore(list, RestoreManager.Destination.Tree(uri)) }
            selected = emptySet()
        }
    }
    val untrash = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }

    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar(if (sessionId >= 0) "Results" else "Recovery Gallery", onBack) {
            IconButton(onClick = { selected = if (selected.size == items.size) emptySet() else items.map { it.id }.toSet() }) {
                Icon(Icons.Default.SelectAll, "Select all")
            }
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChip(selected = cat == null, onClick = { cat = null }, label = { Text("All ${all.size}") }) }
            items(ConfidenceCategory.entries.size) { idx ->
                val c = ConfidenceCategory.entries[idx]
                val n = all.count { it.category == c }
                FilterChip(selected = cat == c, onClick = { cat = if (cat == c) null else c },
                    leadingIcon = { Box(Modifier.size(8.dp).clip(CircleShape).background(categoryColor(c))) },
                    label = { Text("${c.title} $n") })
            }
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(KindFilter.entries.size) { i -> val k = KindFilter.entries[i]; FilterChip(kind == k, { kind = k }, { Text(k.title) }) }
            items(ExistFilter.entries.size) { i -> val e = ExistFilter.entries[i]; FilterChip(exist == e, { exist = e }, { Text(e.title) }) }
        }
        if (progress.running || progress.total > 0) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                if (progress.running) LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total.coerceAtLeast(1) }, Modifier.fillMaxWidth())
                Text(
                    if (progress.running) "Restoring ${progress.done}/${progress.total}…"
                    else "Restored ${progress.verified} of ${progress.total} (copy verified by SHA-256)" + if (progress.failed > 0) " · ${progress.failed} failed" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (items.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(if (all.isEmpty()) "Nothing found yet." else "No results match these filters.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyVerticalGrid(GridCells.Adaptive(112.dp), Modifier.weight(1f), contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(items, key = { it.id }) { item ->
                    Cell(item, item.id in selected,
                        onClick = { if (selected.isNotEmpty()) selected = selected.toggle(item.id) else onOpen(item.id) },
                        onLongClick = { selected = selected.toggle(item.id) })
                }
            }
        }
        if (selected.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${selected.size} selected", style = MaterialTheme.typography.titleMedium)
                        Text(formatBytes(chosen.sumOf { it.length }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { selected = emptySet() }) { Text("Clear") }
                    Button(onClick = { showRestore = true }, enabled = !progress.running) { Text("Restore") }
                }
            }
        }
    }

    if (showRestore) {
        val trashed = chosen.filter { it.source == RecoverySource.MEDIASTORE_TRASH && it.uri != null }
        val weak = chosen.count { it.category == ConfidenceCategory.INVALID_CORRUPTED || it.category == ConfidenceCategory.THUMBNAIL_CACHE }
        var dest by remember { mutableStateOf(0) }
        AlertDialog(
            onDismissRequest = { showRestore = false },
            title = { Text("Restore ${chosen.size} item(s)") },
            text = {
                Column {
                    Text("Files are copied; nothing is moved or deleted from where it was found.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(dest == 0, { dest = 0 }); Text("Pictures/PhoenixRecovery & Movies/PhoenixRecovery (internal storage)")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(dest == 1, { dest = 1 }); Text("A folder I choose…") }
                    if (trashed.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(dest == 2, { dest = 2 }); Text("Untrash ${trashed.size} system-trash item(s) in place")
                        }
                    }
                    if (weak > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text("$weak selected item(s) are thumbnails or damaged. Thumbnails are saved with a THUMB_ prefix.",
                            style = MaterialTheme.typography.bodySmall, color = Ember)
                    }
                    Text("Saving onto an SD card you are still recovering from can overwrite deleted data: prefer internal storage.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showRestore = false
                    when (dest) {
                        0 -> { val list = chosen; graph.appScope.launch { graph.restore.restore(list, RestoreManager.Destination.PhoenixFolder) }; selected = emptySet() }
                        1 -> pickFolder.launch(null)
                        2 -> if (Build.VERSION.SDK_INT >= 30) {
                            val pi = MediaStore.createTrashRequest(context.contentResolver, trashed.map { Uri.parse(it.uri) }, false)
                            untrash.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                            selected = emptySet()
                        }
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { showRestore = false }) { Text("Cancel") } },
        )
    }
}

private fun Set<Long>.toggle(id: Long) = if (id in this) this - id else this + id

@Composable
private fun Cell(item: RecoveredItem, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val c = categoryColor(item.category)
    Column(
        Modifier.clip(RoundedCornerShape(14.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) Ember else c.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            ItemThumb(item, Modifier.fillMaxSize())
            Box(Modifier.padding(6.dp).align(Alignment.TopStart)) { CategoryBadge(item.category, compact = true) }
            if (item.isVideo) Icon(Icons.Default.PlayCircle, null, tint = Color.White, modifier = Modifier.align(Alignment.Center))
            if (item.restoredUri != null) Icon(Icons.Default.RestoreFromTrash, "Restored", tint = Color(0xFF3DDC97), modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(18.dp))
            if (selected) Icon(Icons.Default.CheckCircle, null, tint = Ember, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
        }
        Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainer).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(item.displayName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row {
                Text("${item.format.label} · ${formatBytes(item.length)}", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Spacer(Modifier.width(2.dp))
            }
            if (item.duplicateGroup != null) Text("duplicate", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.height(0.dp))
        }
    }
}
