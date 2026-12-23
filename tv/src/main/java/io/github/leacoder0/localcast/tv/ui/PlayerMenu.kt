package io.github.leacoder0.localcast.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import io.github.leacoder0.localcast.protocol.Chapter
import io.github.leacoder0.localcast.tv.data.AspectMode
import io.github.leacoder0.localcast.tv.data.SleepMode
import io.github.leacoder0.localcast.tv.data.SleepTimer
import io.github.leacoder0.localcast.tv.data.Speeds
import io.github.leacoder0.localcast.tv.data.SubBackground
import io.github.leacoder0.localcast.tv.data.SubColor
import io.github.leacoder0.localcast.tv.data.SubPosition
import io.github.leacoder0.localcast.tv.data.SubSize
import io.github.leacoder0.localcast.tv.data.SubtitleDelay
import io.github.leacoder0.localcast.tv.data.SubtitleStyle
import io.github.leacoder0.localcast.tv.data.TrackLogic
import io.github.leacoder0.localcast.tv.data.TrackOption
import io.github.leacoder0.localcast.tv.data.formatDuration

internal val MENU_WIDTH = 460.dp

/** Data shown in the side menu. */
internal data class MenuState(
    val audio: List<TrackOption>,
    val subtitles: List<TrackOption>,
    val subtitlesOff: Boolean,
    val subStyle: SubtitleStyle,
    val subDelayMs: Long,
    val speed: Float,
    val aspect: AspectMode,
    val chapters: List<Chapter>,
    val currentChapter: Int,
    val sleep: SleepTimer,
    val sleepRemainingMs: Long?,
    val sleepChoices: List<SleepMode>,
)

internal class MenuActions(
    val onAudio: (TrackOption) -> Unit,
    val onSubtitle: (TrackOption?) -> Unit,
    val onSubStyle: (SubtitleStyle) -> Unit,
    /** A sync step in ms, or null to reset to 0. */
    val onSubDelay: (Long?) -> Unit,
    val onSpeed: (Float) -> Unit,
    val onAspect: (AspectMode) -> Unit,
    val onChapter: (Chapter) -> Unit,
    val onSleep: (SleepMode) -> Unit,
)

/**
 * Right-hand side panel: one D-pad scrollable list with section headers
 * (Audio, Subtitles + their sync/look, Speed, Aspect, Chapters, Sleep timer). The current choice in each section has a ✓.
 * Subtitle settings are rows of chips: Left/Right moves between them, the change shows live on the video.
 */
@Composable
internal fun PlayerMenu(s: MenuState, a: MenuActions) {
    val first = remember { FocusRequester() }
    val list = rememberLazyListState()
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = list,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(MENU_WIDTH)
                .background(PlayerPanelBg),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            var firstUsed = false
            fun mod(): Modifier = if (!firstUsed) { firstUsed = true; Modifier.focusRequester(first) } else Modifier

            if (s.audio.isNotEmpty()) {
                item { PanelHeader("Audio") }
                s.audio.forEach { t ->
                    val m = mod()
                    item {
                        Row_(TrackLogic.audioLabel(t) + if (t.supported) "" else "  ·  not supported on this TV", t.selected, m) { a.onAudio(t) }
                    }
                }
            }
            if (s.subtitles.isNotEmpty()) {
                item { PanelHeader("Subtitles") }
                val m = mod()
                item { Row_("Off", s.subtitlesOff || s.subtitles.none { it.selected }, m) { a.onSubtitle(null) } }
                s.subtitles.forEach { t ->
                    item {
                        Row_(TrackLogic.subtitleLabel(t) + if (t.supported) "" else "  ·  not supported", !s.subtitlesOff && t.selected) { a.onSubtitle(t) }
                    }
                }
                val st = s.subStyle
                item { PanelHeader("Subtitle sync · ${SubtitleDelay.label(s.subDelayMs)}" + if (s.subDelayMs > 0) " later" else if (s.subDelayMs < 0) " earlier" else "") }
                item {
                    ChipRow(
                        SubtitleDelay.STEPS.map { SubtitleDelay.stepLabel(it) to false } + ("Reset" to (s.subDelayMs == 0L)),
                    ) { i -> a.onSubDelay(SubtitleDelay.STEPS.getOrNull(i)) }
                }
                item { PanelHeader("Subtitle size") }
                item { ChipRow(SubSize.entries.map { it.label to (it == st.size) }) { a.onSubStyle(st.copy(size = SubSize.entries[it])) } }
                item { PanelHeader("Subtitle colour") }
                item { ChipRow(SubColor.entries.map { it.label to (it == st.color) }) { a.onSubStyle(st.copy(color = SubColor.entries[it])) } }
                item { PanelHeader("Subtitle background") }
                item {
                    ChipRow(SubBackground.entries.map { it.label to (it == st.background) }) {
                        a.onSubStyle(st.copy(background = SubBackground.entries[it]))
                    }
                }
                item { PanelHeader("Subtitle position") }
                item {
                    ChipRow(SubPosition.entries.map { it.label to (it == st.position) }) { a.onSubStyle(st.copy(position = SubPosition.entries[it])) }
                }
            }
            item { PanelHeader("Speed") }
            Speeds.ALL.forEach { sp ->
                val m = mod()
                item { Row_(if (sp == 1f) "Normal (1×)" else Speeds.label(sp), sp == s.speed, m) { a.onSpeed(sp) } }
            }
            item { PanelHeader("Aspect") }
            AspectMode.entries.forEach { am ->
                item { Row_(am.label, am == s.aspect) { a.onAspect(am) } }
            }
            if (s.chapters.isNotEmpty()) {
                item { PanelHeader("Chapters") }
                s.chapters.forEachIndexed { i, c ->
                    item { Row_("${formatDuration(c.startMs)}   ${c.title}", i == s.currentChapter) { a.onChapter(c) } }
                }
            }
            item {
                PanelHeader("Sleep timer" + (s.sleepRemainingMs?.let { " · ${formatDuration(it)} left" }
                    ?: if (s.sleep.mode == SleepMode.END_OF_VIDEO) " · at the end of this video" else ""))
            }
            s.sleepChoices.forEach { m ->
                item { Row_(m.label, m == s.sleep.mode) { a.onSleep(m) } }
            }
        }
    }
}

@Composable
internal fun PanelHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = Accent,
        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp, start = 8.dp),
    )
}

/** Menu row: focused = accent fill with black text and a white ring, so the D-pad position is obvious. */
@Composable
internal fun PanelOption(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    containerColor: Color = Color(0xFF1A1F27),
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = containerColor,
            contentColor = Color.White,
            focusedContainerColor = Accent,
            focusedContentColor = Color.Black,
        ),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, Color.White))),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (selected) "✓" else "", modifier = Modifier.width(28.dp))
            Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A row of small options for one setting; the selected one is outlined in the accent colour. */
@Composable
private fun ChipRow(options: List<Pair<String, Boolean>>, onClick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, (label, selected) ->
            Surface(
                onClick = { onClick(i) },
                modifier = Modifier.weight(1f),
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = PlayerCardBg,
                    contentColor = Color.White,
                    focusedContainerColor = Accent,
                    focusedContentColor = Color.Black,
                ),
                border = ClickableSurfaceDefaults.border(
                    border = if (selected) Border(BorderStroke(2.dp, Accent)) else Border.None,
                    focusedBorder = Border(BorderStroke(2.dp, Color.White)),
                ),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
                )
            }
        }
    }
}

/** Player-menu row: same as [PanelOption] but translucent over the video. */
@Composable
private fun Row_(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
    PanelOption(text, selected, modifier, PlayerCardBg, onClick)
