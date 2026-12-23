package io.github.leacoder0.localcast.tv.ui

import android.view.KeyEvent as AKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.PhotoEntry
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.LocalcastApp
import io.github.leacoder0.localcast.tv.PhotoSession
import io.github.leacoder0.localcast.tv.data.BrowseLogic
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.HttpStatusException
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import io.github.leacoder0.localcast.tv.data.PlaySession
import io.github.leacoder0.localcast.tv.data.QueueLogic
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.data.SortMode
import io.github.leacoder0.localcast.tv.data.VideoGroup
import io.github.leacoder0.localcast.tv.data.WatchEntry
import io.github.leacoder0.localcast.tv.data.toQueueItem
import io.github.leacoder0.localcast.tv.data.withWake
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.IOException

@Serializable
data class BrowseRoute(
    val host: String,
    val port: Int,
    val serverName: String,
    val dir: String?,
    /** Breadcrumb shown in the title, e.g. "laptop / Videos / Screencasts". */
    val path: String,
) {
    val hp get() = HostPort(host, port)
    /** Identifies this folder for the play queue / focus hand-back. */
    val folderKey get() = "${hp.key}|${dir.orEmpty()}"
    val folderName get() = path.substringAfterLast(" / ")
}

sealed interface BrowseState {
    data class Loading(val waking: Boolean = false) : BrowseState
    data class Error(val title: String, val detail: String?) : BrowseState
    data class Loaded(val data: BrowseResponse) : BrowseState
}

class BrowseViewModel(private val app: LocalcastApp, private val route: BrowseRoute) : ViewModel() {
    val state = MutableStateFlow<BrowseState>(BrowseState.Loading())
    /** Last focused card key, so focus returns to it after playback. */
    var lastFocused: String? = null

    init { load() }

    fun load() {
        state.value = BrowseState.Loading()
        viewModelScope.launch {
            state.value = try {
                BrowseState.Loaded(withWake({ waking -> if (state.value is BrowseState.Loading) state.value = BrowseState.Loading(waking) }) {
                    app.client.browse(route.hp, route.dir)
                })
            } catch (e: HttpStatusException) {
                BrowseState.Error("${route.serverName} couldn't list this folder", e.message)
            } catch (e: IOException) {
                BrowseState.Error("Couldn't reach ${route.serverName} (${route.hp.key})", e.message)
            } catch (e: Exception) {
                BrowseState.Error("The server sent something unexpected", e.message)
            }
        }
    }
}

/** Grid sections in display order. */
private sealed interface Section {
    data class Header(val title: String) : Section
    data class Dirs(val dirs: List<io.github.leacoder0.localcast.protocol.DirEntry>) : Section
    data class Videos(val videos: List<VideoEntry>) : Section
    data class Photos(val photos: List<PhotoEntry>) : Section
}

private fun buildSections(data: BrowseResponse, sort: SortMode, hideWatched: Boolean, isWatched: (VideoEntry) -> Boolean): List<Section> {
    val out = ArrayList<Section>()
    if (data.dirs.isNotEmpty()) out += Section.Dirs(data.dirs)
    val videos = if (hideWatched) BrowseLogic.hideWatched(data.videos, isWatched) else data.videos
    val photos = data.photos.sortedWith(compareBy(QueueLogic.naturalOrder) { it.name })
    val groups: List<VideoGroup> = BrowseLogic.groupSeries(videos) { BrowseLogic.sort(it, sort) }
        ?: if (videos.isEmpty()) emptyList() else listOf(VideoGroup(null, BrowseLogic.sort(videos, sort)))
    val needHeaders = data.dirs.isNotEmpty() || photos.isNotEmpty() || groups.size > 1 || groups.firstOrNull()?.title != null
    groups.forEach { g ->
        if (needHeaders) out += Section.Header(g.title ?: "Videos")
        out += Section.Videos(g.videos)
    }
    if (photos.isNotEmpty()) {
        if (out.isNotEmpty()) out += Section.Header("Photos")
        out += Section.Photos(photos)
    }
    return out
}

@Composable
fun BrowseScreen(
    route: BrowseRoute,
    onOpenDir: (BrowseRoute) -> Unit,
    onPlay: (PlayerRoute) -> Unit,
    onPhoto: (PhotoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.app
    val vm: BrowseViewModel = viewModel { BrowseViewModel(app, route) }
    val state by vm.state.collectAsStateWithLifecycle()
    val history by app.history.entries.collectAsStateWithLifecycle()
    var sort by remember { mutableStateOf(app.browsePrefs.sort) }
    var hideWatched by remember { mutableStateOf(app.browsePrefs.hideWatched) }
    var panelOpen by remember { mutableStateOf(false) }
    val optionsFocus = remember { FocusRequester() }

    Box(
        Modifier.fillMaxSize().onPreviewKeyEvent {
            val code = it.nativeKeyEvent.keyCode
            when {
                code == AKeyEvent.KEYCODE_MENU && it.type == KeyEventType.KeyDown -> { panelOpen = !panelOpen; true }
                // One Back press closes the panel / goes up (Compose would otherwise first clear focus).
                code == AKeyEvent.KEYCODE_BACK -> {
                    if (it.type == KeyEventType.KeyUp) { if (panelOpen) panelOpen = false else onBack() }
                    true
                }
                else -> false
            }
        },
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(route.path, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val sub = when (val s = state) {
                        is BrowseState.Loaded -> listOfNotNull(
                            s.data.dirs.size.takeIf { it > 0 }?.let { "$it folder" + if (it == 1) "" else "s" },
                            s.data.videos.size.takeIf { it > 0 }?.let { "$it video" + if (it == 1) "" else "s" },
                            s.data.photos.size.takeIf { it > 0 }?.let { "$it photo" + if (it == 1) "" else "s" },
                        ).joinToString(" · ")
                        else -> ""
                    }
                    Text(
                        listOf(route.hp.key, sub, "Sort: ${sort.label}" + if (hideWatched) " · watched hidden" else "")
                            .filter { it.isNotEmpty() }.joinToString("  ·  "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CtlButton({ panelOpen = true }, Modifier.focusRequester(optionsFocus)) { Text("☰ Sort & filter") }
            }
            Box(Modifier.fillMaxSize().padding(top = 16.dp)) {
                when (val s = state) {
                    is BrowseState.Loading -> MessageState(if (s.waking) "Waking ${route.serverName}…" else "Loading…",
                        if (s.waking) "It may be asleep; retrying for up to 25 s." else null)
                    is BrowseState.Error -> MessageState(s.title, s.detail, "Retry") { vm.load() }
                    is BrowseState.Loaded -> {
                        fun watched(v: VideoEntry) = history[ResumePolicy.key(route.serverName, v.id, v.size)]?.let { it.watched && it.positionMs == 0L } == true
                        val sections = remember(s.data, sort, hideWatched, history) { buildSections(s.data, sort, hideWatched, ::watched) }
                        if (sections.isEmpty()) {
                            MessageState(
                                if (hideWatched && s.data.videos.isNotEmpty()) "Everything here is watched" else "This folder is empty",
                                if (hideWatched && s.data.videos.isNotEmpty()) "Turn off \"Hide watched\" in Sort & filter." else "No videos, photos or sub-folders here.",
                            )
                        } else {
                            // A new sort/filter starts at the top with the first card focused.
                            androidx.compose.runtime.key(sort, hideWatched) {
                                BrowseGrid(route, s.data, sections, vm, history, panelOpen, onOpenDir, onPlay, onPhoto)
                            }
                        }
                    }
                }
            }
        }
        if (panelOpen) {
            BrowsePanel(
                sort = sort,
                hideWatched = hideWatched,
                onSort = { sort = it; app.browsePrefs.sort = it; vm.lastFocused = null },
                onHideWatched = { hideWatched = it; app.browsePrefs.hideWatched = it; vm.lastFocused = null },
            )
        }
    }
    LaunchedEffect(panelOpen) { if (!panelOpen && state !is BrowseState.Loaded) runCatching { optionsFocus.requestFocus() } }
}

@Composable
private fun BrowsePanel(sort: SortMode, hideWatched: Boolean, onSort: (SortMode) -> Unit, onHideWatched: (Boolean) -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(420.dp).background(PanelColor),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item { PanelHeader("Sort by") }
            SortMode.entries.forEachIndexed { i, m ->
                item { PanelOption(m.label, m == sort, if (i == 0) Modifier.focusRequester(first) else Modifier) { onSort(m) } }
            }
            item { PanelHeader("Filter") }
            item { PanelOption("Hide watched", hideWatched) { onHideWatched(!hideWatched) } }
        }
    }
}

@Composable
private fun BrowseGrid(
    route: BrowseRoute,
    data: BrowseResponse,
    sections: List<Section>,
    vm: BrowseViewModel,
    history: Map<String, WatchEntry>,
    /** Sort panel open: don't pull focus into the grid until it closes. */
    holdFocus: Boolean,
    onOpenDir: (BrowseRoute) -> Unit,
    onPlay: (PlayerRoute) -> Unit,
    onPhoto: (PhotoRoute) -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.app
    val gridState = rememberLazyGridState()
    // Coming back from the player (possibly after auto-next): focus the video that was last playing.
    remember {
        app.session?.takeIf { it.folderKey == route.folderKey }?.let { s ->
            s.lastPlayedId?.let { vm.lastFocused = "v:$it" }
            s.lastPlayedId = null // consume: only the return from the player moves focus
        }
    }
    var focusPending by remember { mutableStateOf(true) }
    // Flat list of focusable keys in display order (headers excluded) -> grid index, for focus + scroll restore.
    val keys = remember(sections) {
        val out = ArrayList<Pair<String, Int>>()
        var idx = 0
        sections.forEach { s ->
            when (s) {
                is Section.Header -> idx++
                is Section.Dirs -> s.dirs.forEach { out += "d:${it.id}" to idx++ }
                is Section.Videos -> s.videos.forEach { out += "v:${it.id}" to idx++ }
                is Section.Photos -> s.photos.forEach { out += "p:${it.id}" to idx++ }
            }
        }
        out
    }
    val target = vm.lastFocused?.takeIf { k -> keys.any { it.first == k } } ?: keys.firstOrNull()?.first

    @Composable
    fun Modifier.focusHooks(key: String): Modifier {
        var m = this.onFocusChanged { if (it.isFocused) vm.lastFocused = key }
        if (focusPending && key == target) {
            val fr = remember { FocusRequester() }
            m = m.focusRequester(fr)
            LaunchedEffect(holdFocus) {
                if (holdFocus) return@LaunchedEffect
                withFrameNanos { }
                runCatching { fr.requestFocus() }
                focusPending = false
            }
        }
        return m
    }

    LaunchedEffect(Unit) {
        val idx = keys.firstOrNull { it.first == target }?.second ?: return@LaunchedEffect
        if (gridState.layoutInfo.visibleItemsInfo.none { it.index == idx }) gridState.scrollToItem(idx)
    }

    fun play(v: VideoEntry) {
        app.session = PlaySession(
            route.folderKey, QueueLogic.playOrder(data.videos.map { it.toQueueItem() }), route.dir, route.folderName,
        )
        onPlay(PlayerRoute(route.host, route.port, route.serverName, v.id, v.name, v.size, v.durationMs))
    }

    val photosAll = remember(data) { data.photos.sortedWith(compareBy(QueueLogic.naturalOrder) { it.name }) }

    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        sections.forEachIndexed { si, s ->
            when (s) {
                is Section.Header -> item(key = "h:$si:${s.title}", span = { GridItemSpan(maxLineSpan) }) {
                    Text(s.title, style = MaterialTheme.typography.titleLarge, color = Accent, modifier = Modifier.padding(top = 8.dp))
                }
                is Section.Dirs -> items(s.dirs, key = { "d:${it.id}" }) { d ->
                    FolderCard(d, Modifier.focusHooks("d:${d.id}")) {
                        onOpenDir(route.copy(dir = d.id, path = "${route.path} / ${d.name}"))
                    }
                }
                is Section.Videos -> videoItems(s.videos, route, history, { focusHooks(it) }) { play(it) }
                is Section.Photos -> items(s.photos, key = { "p:${it.id}" }) { p ->
                    PhotoCard(LocalcastClient.thumbUrl(route.hp, p.id), p.name, Modifier.focusHooks("p:${p.id}")) {
                        app.photoSession = PhotoSession(route.hp, photosAll)
                        onPhoto(PhotoRoute(route.serverName, photosAll.indexOfFirst { it.id == p.id }.coerceAtLeast(0)))
                    }
                }
            }
        }
    }
}

private fun LazyGridScope.videoItems(
    videos: List<VideoEntry>,
    route: BrowseRoute,
    history: Map<String, WatchEntry>,
    hooks: @Composable Modifier.(String) -> Modifier,
    onPlay: (VideoEntry) -> Unit,
) {
    items(videos, key = { "v:${it.id}" }) { v ->
        val e = history[ResumePolicy.key(route.serverName, v.id, v.size)]
        VideoCard(
            thumbUrl = LocalcastClient.thumbUrl(route.hp, v.id),
            title = v.name.substringBeforeLast('.'),
            durationMs = v.durationMs,
            progress = ResumePolicy.progress(e?.positionMs?.takeIf { it > 0 }, v.durationMs),
            watched = e?.watched == true,
            modifier = Modifier.fillMaxWidth().hooks("v:${v.id}"),
        ) { onPlay(v) }
    }
}
