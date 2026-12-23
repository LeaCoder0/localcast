package io.github.leacoder0.localcast.tv.ui

import android.view.KeyEvent as AKeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.request.ImageRequest
import io.github.leacoder0.localcast.protocol.DirEntry
import io.github.leacoder0.localcast.tv.data.formatDuration

@Composable
internal fun tileBorder() = CardDefaults.border(focusedBorder = Border(BorderStroke(3.dp, Accent)))

/** MENU key on a focused card -> [onMenu] (the remote's "options" for remove etc.). */
internal fun Modifier.onMenuKey(onMenu: (() -> Unit)?): Modifier = if (onMenu == null) this else onKeyEvent {
    if (it.nativeKeyEvent.keyCode == AKeyEvent.KEYCODE_MENU && it.type == KeyEventType.KeyDown) { onMenu(); true } else false
}

@Composable
internal fun FolderCard(d: DirEntry, modifier: Modifier, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        scale = CardDefaults.scale(focusedScale = 1.08f),
        border = tileBorder(),
        colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column {
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Folder, contentDescription = null, tint = Accent, modifier = Modifier.size(56.dp))
            }
            CardText(d.name, if (d.count > 0) "${d.count} item" + (if (d.count == 1) "" else "s") else "folder")
        }
    }
}

/**
 * Video tile: thumbnail (decoded at card size), duration badge, ✓ when watched, resume bar,
 * optional second line (folder / source), long-press and MENU actions.
 */
@Composable
internal fun VideoCard(
    thumbUrl: String,
    title: String,
    durationMs: Long,
    progress: Float?,
    watched: Boolean,
    modifier: Modifier,
    subtitle: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val ctx = LocalContext.current
    Card(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.onMenuKey(onLongClick),
        scale = CardDefaults.scale(focusedScale = 1.08f),
        border = tileBorder(),
        colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                AsyncImage(
                    model = remember(thumbUrl) { ImageRequest.Builder(ctx).data(thumbUrl).size(384, 216).build() },
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (watched) {
                    Text(
                        "✓ Watched",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Black,
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                            .background(Color(0xFF7BD88F), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (durationMs > 0) {
                    Text(
                        formatDuration(durationMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                            .background(Color(0xB0000000), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (progress != null) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Accent))
                    }
                }
            }
            CardText(title, subtitle)
        }
    }
}

@Composable
internal fun PhotoCard(thumbUrl: String, title: String, modifier: Modifier, onClick: () -> Unit) {
    val ctx = LocalContext.current
    Card(
        onClick = onClick,
        modifier = modifier,
        scale = CardDefaults.scale(focusedScale = 1.08f),
        border = tileBorder(),
        colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column {
            AsyncImage(
                model = remember(thumbUrl) { ImageRequest.Builder(ctx).data(thumbUrl).size(384, 216).build() },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black),
            )
            CardText(title, null)
        }
    }
}

/** Source / action tile (Sources row, Add by IP, Search). [dimmed] = sleeping source. */
@Composable
internal fun InfoCard(
    title: String,
    lines: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dimmed: Boolean = false,
    onLongClick: (() -> Unit)? = null,
) {
    Card(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.height(130.dp).onMenuKey(onLongClick),
        scale = CardDefaults.scale(focusedScale = 1.06f),
        border = tileBorder(),
        colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Box(Modifier.fillMaxSize().padding(16.dp).alpha(if (dimmed) 0.45f else 1f), contentAlignment = Alignment.CenterStart) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                lines.filter { it.isNotEmpty() }.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun CardText(title: String, sub: String?) {
    Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (sub != null) {
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
