package io.github.leacoder0.localcast.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.request.ImageRequest
import io.github.leacoder0.localcast.tv.data.FramePreview
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.formatDuration

/** Which control-row button should take focus when the overlay opens. */
internal enum class Ctl { PLAY, NEXT, MENU }

/** Opaque panel colour (Browse panel, photo HUD, error screens). */
internal val PanelColor = Color(0xFF0E1116)

// ---- Player-over-video translucency: tune here --------------------------------------------------------
/** Bottom control panel and side Menu panel behind the video: ~82% opaque so the picture shows through a little. */
internal const val PLAYER_PANEL_ALPHA = 0.82f
/** Cards over the video (Up next, sleep banner, menu rows, player buttons): ~85% opaque. */
internal const val PLAYER_CARD_ALPHA = 0.85f
internal val PlayerPanelBg = PanelColor.copy(alpha = PLAYER_PANEL_ALPHA)
internal val PlayerCardBg = Color(0xFF1A1F27).copy(alpha = PLAYER_CARD_ALPHA)
/** Subtle shadow so white labels stay readable over bright frames seen through the panel. */
internal val LabelShadow = Shadow(color = Color.Black.copy(alpha = 0.8f), offset = Offset(0f, 2f), blurRadius = 4f)

/** Player button: focused = accent fill, black text, white ring and a 10 % scale-up. */
@Composable
internal fun CtlButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier,
        scale = ButtonDefaults.scale(focusedScale = 1.1f),
        colors = ButtonDefaults.colors(
            containerColor = Color(0xFF242B35).copy(alpha = PLAYER_CARD_ALPHA),
            contentColor = Color.White,
            focusedContainerColor = Accent,
            focusedContentColor = Color.Black,
        ),
        border = ButtonDefaults.border(focusedBorder = Border(BorderStroke(3.dp, Color.White))),
    ) { content() }
}

/** Everything the bottom overlay shows; kept as one value so PlayerScreen stays readable. */
internal data class OverlayState(
    val title: String,
    val position: Long,
    val duration: Long,
    val playing: Boolean,
    val buffering: Boolean,
    val ended: Boolean,
    val next: QueueItem?,
    val speed: Float,
    val speedLabel: String,
    val converted: Boolean,
    /** Seek-preview frame URL (already debounced), or null. */
    val previewUrl: String?,
    val previewAtMs: Long,
    val chapterTitle: String?,
)

@Composable
internal fun PlayerOverlay(
    s: OverlayState,
    focusTarget: Ctl?,
    onFocusTaken: () -> Unit,
    onFocusInRow: (Boolean) -> Unit,
    onBack10: () -> Unit,
    onPlayPause: () -> Unit,
    onFwd10: () -> Unit,
    onNext: () -> Unit,
    onMenu: () -> Unit,
) {
    val playFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    LaunchedEffect(focusTarget) {
        if (focusTarget != null) {
            withFrameNanos { }
            runCatching {
                when (focusTarget) {
                    Ctl.NEXT -> nextFocus.requestFocus()
                    Ctl.MENU -> menuFocus.requestFocus()
                    Ctl.PLAY -> playFocus.requestFocus()
                }
            }
            onFocusTaken()
        }
    }
    DisposableEffect(Unit) { onDispose { onFocusInRow(false) } }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(PlayerPanelBg)
                .padding(horizontal = 48.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    when { s.ended -> "Finished"; s.buffering -> "Loading…"; s.playing -> "▶"; else -> "Paused" },
                    style = MaterialTheme.typography.titleMedium.copy(shadow = LabelShadow),
                    color = Accent,
                )
                Text(
                    s.title,
                    style = MaterialTheme.typography.titleLarge.copy(shadow = LabelShadow),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                s.chapterTitle?.let { Chip(it, Color(0xFF3A4352)) }
                if (s.speed != 1f) Chip(s.speedLabel, Accent, Color.Black)
                if (s.converted) Chip("Converted", Color(0xFF2E7D5B))
            }
            val frac = if (s.duration > 0) (s.position.toFloat() / s.duration).coerceIn(0f, 1f) else 0f
            if (s.previewUrl != null) SeekPreview(s.previewUrl, s.previewAtMs, s.duration)
            Box(Modifier.fillMaxWidth().height(6.dp).background(Color(0x55FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(Accent))
            }
            Row(
                Modifier.fillMaxWidth().onFocusChanged { onFocusInRow(it.hasFocus) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    "${formatDuration(s.position)} / ${if (s.duration > 0) formatDuration(s.duration) else "--:--"}",
                    style = MaterialTheme.typography.bodyLarge.copy(shadow = LabelShadow),
                    color = Color.White,
                    modifier = Modifier.widthIn(min = 150.dp),
                )
                CtlButton(onBack10) { Text("⟲ 10") }
                CtlButton(onPlayPause, Modifier.focusRequester(playFocus)) { Text(if (s.playing) "❚❚ Pause" else "▶ Play") }
                CtlButton(onFwd10) { Text("10 ⟳") }
                if (s.next != null) {
                    // Weighted (measured last) so a long title shrinks instead of squeezing the Menu button.
                    CtlButton(onNext, Modifier.weight(1f, fill = false).focusRequester(nextFocus)) {
                        Text("Next ▸ ${s.next.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                CtlButton(onMenu, Modifier.focusRequester(menuFocus)) { Text("☰ Menu") }
            }
        }
    }
}

@Composable
private fun Chip(text: String, bg: Color, fg: Color = Color.White) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = fg,
        maxLines = 1,
        modifier = Modifier.background(bg, RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** Frame thumbnail riding above the progress bar at the seek target. */
@Composable
private fun SeekPreview(url: String, atMs: Long, durationMs: Long) {
    val ctx = LocalContext.current
    BoxWithConstraints(Modifier.fillMaxWidth().height(150.dp)) {
        val w = 240.dp
        val frac = if (durationMs > 0) (atMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        val x = (maxWidth - w) * frac
        Column(Modifier.offset(x = x), horizontalAlignment = Alignment.CenterHorizontally) {
            AsyncImage(
                model = remember(url) {
                    ImageRequest.Builder(ctx).data(url).size(FramePreview.WIDTH, FramePreview.WIDTH * 9 / 16).build()
                },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(w, 135.dp).background(Color.Black),
            )
            Text(formatDuration(atMs), style = MaterialTheme.typography.labelMedium, color = Color.White)
        }
    }
}

@Composable
internal fun UpNextCard(
    title: String,
    seconds: Int,
    playNowFocus: FocusRequester,
    aboveControls: Boolean,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 48.dp, bottom = if (aboveControls) 220.dp else 48.dp)
                .widthIn(max = 560.dp)
                .background(PlayerCardBg, RoundedCornerShape(12.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Up next in $seconds s", style = MaterialTheme.typography.titleMedium.copy(shadow = LabelShadow), color = Accent)
            Text(title, style = MaterialTheme.typography.titleLarge.copy(shadow = LabelShadow), color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CtlButton(onPlayNow, Modifier.focusRequester(playNowFocus)) { Text("Play now") }
                CtlButton(onCancel) { Text("Cancel") }
            }
        }
    }
}

/** Bottom-left "Skip intro", above the controls when they are showing. */
@Composable
internal fun SkipIntroButton(focus: FocusRequester, aboveControls: Boolean, onFocused: (Boolean) -> Unit, onSkip: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        CtlButton(
            onSkip,
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 48.dp, bottom = if (aboveControls) 220.dp else 48.dp)
                .focusRequester(focus)
                .onFocusChanged { onFocused(it.isFocused) },
        ) { Text("Skip intro ⏭") }
    }
}

@Composable
internal fun SleepBanner(secondsLeft: Long) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 48.dp)
                .background(PlayerCardBg, RoundedCornerShape(12.dp))
                .padding(horizontal = 32.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Sleep timer: paused", style = MaterialTheme.typography.headlineSmall.copy(shadow = LabelShadow), color = Accent)
            Text(
                "Leaving the player in $secondsLeft s. Press any key to stay, Play to continue.",
                color = Color.White,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Playback error, optionally offering the laptop's converted (HLS) stream. */
@Composable
internal fun ErrorPanel(
    title: String,
    videoName: String,
    detail: String?,
    hasNext: Boolean,
    offerConvert: Boolean,
    convertFocus: FocusRequester,
    onConvert: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().background(Color.Black).padding(64.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.headlineMedium, color = Color.White, textAlign = TextAlign.Center)
        Text(videoName, color = Color(0xFFB0B7C3))
        detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A919C), textAlign = TextAlign.Center) }
        if (offerConvert) {
            CtlButton(onConvert, Modifier.padding(top = 8.dp).focusRequester(convertFocus)) { Text("Play converted (laptop)") }
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { convertFocus.requestFocus() } }
            Text("The laptop converts it to H.264 while you watch; seeking only reaches the part converted so far.",
                style = MaterialTheme.typography.bodySmall, color = Color(0xFF8A919C), textAlign = TextAlign.Center)
        }
        Text(if (hasNext) "Press Back to return, or Next ▸ to skip" else "Press Back to return", color = Accent)
    }
}
