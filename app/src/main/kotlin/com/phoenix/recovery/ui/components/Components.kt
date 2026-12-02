package com.phoenix.recovery.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.phoenix.recovery.PhoenixApp
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.data.RecoveredItem
import com.phoenix.recovery.preview.PreviewCache
import com.phoenix.recovery.ui.theme.categoryColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoenixTopBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(top = 20.dp, bottom = 8.dp),
    )
}

@Composable
fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().let { if (onClick != null) it.clip(MaterialTheme.shapes.medium).clickable(onClick = onClick) else it },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
    ) { Box(Modifier.padding(16.dp)) { content() } }
}

@Composable
fun CategoryBadge(category: ConfidenceCategory, compact: Boolean = false) {
    val c = categoryColor(category)
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.16f)).border(1.dp, c.copy(alpha = 0.5f), RoundedCornerShape(50))
            .padding(horizontal = if (compact) 6.dp else 10.dp, vertical = if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(c))
        if (!compact) {
            Spacer(Modifier.width(6.dp))
            Text(category.title, style = MaterialTheme.typography.labelMedium, color = c)
        }
    }
}

@Composable
fun StatTile(label: String, value: String, accent: Color, modifier: Modifier = Modifier, sub: String? = null) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(14.dp)) {
            Box(Modifier.width(22.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(accent))
            Spacer(Modifier.height(10.dp))
            Text(value, style = MaterialTheme.typography.headlineSmall)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
            if (sub != null) Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Horizontal stacked bar of category counts (proportions of results, not recovery percentages). */
@Composable
fun CategoryBar(counts: Map<ConfidenceCategory, Int>, modifier: Modifier = Modifier) {
    val total = counts.values.sum().coerceAtLeast(1)
    Row(modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        for (c in ConfidenceCategory.entries) {
            val n = counts[c] ?: 0
            if (n > 0) Box(Modifier.weight(n.toFloat() / total).fillMaxSize().background(categoryColor(c)))
        }
    }
}

@Composable
fun CategoryLegend(counts: Map<ConfidenceCategory, Int>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (c in ConfidenceCategory.entries) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(categoryColor(c)))
                Spacer(Modifier.width(8.dp))
                Text(c.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text("${counts[c] ?: 0}", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
fun IconBubble(icon: ImageVector, tint: Color, modifier: Modifier = Modifier) {
    Box(
        modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(tint.copy(0.28f), tint.copy(0.10f)))),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint) }
}

/** Thumbnail of a result: in place for files/URIs, from the private preview cache otherwise. */
@Composable
fun ItemThumb(item: RecoveredItem, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val graph = (context.applicationContext as PhoenixApp).graph
    var model by remember(item.id) { mutableStateOf<PreviewCache.Model?>(null) }
    LaunchedEffect(item.id) { model = graph.previews.model(item) }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        val data: Any? = when (val m = model) {
            is PreviewCache.Model.OfFile -> m.file
            is PreviewCache.Model.OfUri -> m.uri
            else -> null
        }
        if (data != null) {
            AsyncImage(
                model = ImageRequest.Builder(context).data(data).size(384).apply { if (item.isVideo) videoFrameMillis(1000) }.build(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (model != null) {
            Icon(if (item.isVideo) Icons.Default.Movie else Icons.Default.BrokenImage, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
    b >= 1L shl 20 -> "%.1f MB".format(b / (1024.0 * 1024))
    b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
    else -> "$b B"
}

fun formatDuration(ms: Long): String? = if (ms <= 0) null else "%d:%02d".format(ms / 60000, (ms / 1000) % 60)
