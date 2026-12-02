package com.phoenix.recovery.ui.screens

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.preview.PreviewCache
import com.phoenix.recovery.restore.RestoreManager
import com.phoenix.recovery.ui.appGraph
import com.phoenix.recovery.ui.components.CategoryBadge
import com.phoenix.recovery.ui.components.Panel
import com.phoenix.recovery.ui.components.PhoenixTopBar
import com.phoenix.recovery.ui.components.SectionTitle
import com.phoenix.recovery.ui.components.formatBytes
import com.phoenix.recovery.ui.components.formatDuration
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun PreviewScreen(id: Long, onBack: () -> Unit) {
    val graph = appGraph()
    val item by graph.db.items().observe(id).collectAsState(null)
    val it = item
    Column(Modifier.fillMaxSize()) {
        PhoenixTopBar(it?.displayName ?: "Preview", onBack)
        if (it == null) return@Column
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            MediaView(it, Modifier.fillMaxWidth().height(380.dp).background(Color.Black))
            Column(Modifier.padding(horizontal = 18.dp)) {
                Spacer(Modifier.height(12.dp))
                CategoryBadge(it.category)
                Spacer(Modifier.height(8.dp))
                Text(it.classification, style = MaterialTheme.typography.titleMedium)
                SectionTitle("Validation")
                Panel { Text(it.reasons, style = MaterialTheme.typography.bodyMedium) }
                SectionTitle("Details")
                Panel {
                    Column {
                        Fact("Recovery source", it.source.title)
                        Fact("Status", it.existence.title)
                        Fact("Integrity", it.integrity.name.lowercase().replaceFirstChar { c -> c.uppercase() } + if (it.deepChecked) " (content checked)" else " (structure checked)")
                        if (it.unitsExpected > 0) Fact("Verified units", "${it.unitsVerified} of ${it.unitsExpected}")
                        Fact("Format", it.format.label)
                        Fact("Size", formatBytes(it.length) + " (${it.length} bytes)")
                        it.resolution?.let { r -> Fact("Resolution", r) }
                        formatDuration(it.durationMs)?.let { d -> Fact("Duration", d) }
                        it.originalPath?.let { p -> Fact("Found at", p) }
                        it.modifiedAt?.let { m -> Fact("Last modified", DateFormat.getDateTimeInstance().format(Date(m))) }
                        it.trashExpiresAt?.let { m -> Fact("Trash expires", DateFormat.getDateInstance().format(Date(m))) }
                        if (it.duplicateGroup != null) Fact("Duplicate", "Identical content to other result(s)")
                        if (it.validationDetail.isNotBlank()) Fact("Validator notes", it.validationDetail)
                        it.restoredUri?.let { r -> Fact("Restored to", r + if (it.restoreVerified) " · copy verified" else " · NOT verified") }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
        Button(
            onClick = { graph.appScope.launch { graph.restore.restore(listOf(it), RestoreManager.Destination.PhoenixFolder) } },
            modifier = Modifier.fillMaxWidth().padding(18.dp).height(52.dp),
        ) { Text(if (it.restoredUri != null) "Restore again" else "Restore to PhoenixRecovery folder") }
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row(Modifier.padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(120.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun MediaView(item: RecoveredItem, modifier: Modifier) {
    val graph = appGraph()
    var model by remember(item.id) { mutableStateOf<PreviewCache.Model?>(null) }
    LaunchedEffect(item.id) { model = graph.previews.model(item) }
    Box(modifier, contentAlignment = Alignment.Center) {
        when (val m = model) {
            null -> CircularProgressIndicator()
            is PreviewCache.Model.TooLarge -> Text("Too large to preview (${formatBytes(m.bytes)}). Restore it to view.", color = Color.White, modifier = Modifier.padding(24.dp))
            is PreviewCache.Model.Failed -> Text("Cannot read: ${m.reason}", color = Color.White, modifier = Modifier.padding(24.dp))
            is PreviewCache.Model.OfFile, is PreviewCache.Model.OfUri -> {
                val uri = if (m is PreviewCache.Model.OfFile) Uri.fromFile(m.file) else (m as PreviewCache.Model.OfUri).uri
                if (item.isVideo) {
                    AndroidView(factory = { ctx ->
                        VideoView(ctx).apply {
                            setMediaController(MediaController(ctx).also { mc -> mc.setAnchorView(this) })
                            setVideoURI(uri)
                            setOnPreparedListener { p -> p.isLooping = false; start() }
                            setOnErrorListener { _, _, _ -> true }  // damaged video: keep the screen, show nothing
                        }
                    }, modifier = Modifier.fillMaxSize())
                } else {
                    var scale by remember { mutableFloatStateOf(1f) }
                    var offset by remember { mutableStateOf(Offset.Zero) }
                    AsyncImage(
                        model = if (m is PreviewCache.Model.OfFile) m.file else uri, contentDescription = item.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                            .pointerInput(Unit) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    scale = (scale * zoom).coerceIn(1f, 8f)
                                    offset = if (scale == 1f) Offset.Zero else offset + pan
                                }
                            }
                            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    )
                }
            }
        }
    }
}
