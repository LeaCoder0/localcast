package io.github.leacoder0.localcast.tv.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.LocalcastApp
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.data.SavedSource
import io.github.leacoder0.localcast.tv.data.toQueueItem
import io.github.leacoder0.localcast.tv.data.withWake
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
object SearchRoute

sealed interface SourceResults {
    data object Loading : SourceResults
    data object Waking : SourceResults
    data class Done(val videos: List<VideoEntry>) : SourceResults
    data class Failed(val message: String) : SourceResults
}

class SearchViewModel(private val app: LocalcastApp) : ViewModel() {
    /** Sources that advertise `search` (features cached from their last health check). */
    val searchable get() = app.sources.sources.value.filter { Features.SEARCH in it.features }
    val results = MutableStateFlow<List<Pair<SavedSource, SourceResults>>>(emptyList())
    val busy = MutableStateFlow<String?>(null)
    val pendingPlay = MutableStateFlow<PlayerRoute?>(null)
    private var job: Job? = null

    /** [only] = one source (wake-tolerant); null = every searchable source in parallel. */
    fun search(q: String, only: SavedSource?) {
        val query = q.trim()
        job?.cancel()
        if (query.isEmpty()) { results.value = emptyList(); return }
        val targets = only?.let { listOf(it) } ?: searchable
        results.value = targets.map { it to SourceResults.Loading }
        Log.i("LocalcastSearch", "search \"$query\" on ${targets.map { it.label }}")
        job = viewModelScope.launch {
            targets.forEach { s ->
                launch {
                    val r = runCatching {
                        withWake({ waking -> if (waking) set(s, SourceResults.Waking) }) { app.client.search(s.hp, query) }
                    }.fold({ SourceResults.Done(it) }, { SourceResults.Failed(it.message ?: "failed") })
                    set(s, r)
                }
            }
        }
    }

    private fun set(s: SavedSource, r: SourceResults) = results.update { l -> l.map { if (it.first.id == s.id) s to r else it } }

    fun open(s: SavedSource, v: VideoEntry) {
        viewModelScope.launch {
            busy.value = "Opening ${v.name}…"
            pendingPlay.value = app.prepareFolderPlay(s.hp, s.label, v.toQueueItem(), v.folderId, v.folderPath?.substringAfterLast('/')) {
                busy.value = if (it) "Waking ${s.label}…" else "Opening ${v.name}…"
            }
            busy.value = null
        }
    }
}

@Composable
fun SearchScreen(onPlay: (PlayerRoute) -> Unit) {
    val app = LocalContext.current.app
    val vm: SearchViewModel = viewModel { SearchViewModel(app) }
    val results by vm.results.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val pending by vm.pendingPlay.collectAsStateWithLifecycle()
    LaunchedEffect(pending) { pending?.let { vm.pendingPlay.value = null; onPlay(it) } }
    val history by app.history.entries.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    var scopeId by rememberSaveable { mutableStateOf<String?>(null) }
    var fieldFocused by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val searchable = remember { vm.searchable }
    fun run() = vm.search(text, searchable.firstOrNull { it.id == scopeId })

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Search", style = MaterialTheme.typography.headlineMedium)
                Text(
                    busy ?: if (searchable.isEmpty()) "No source supports search yet (they need localcast v2)." else "Type, then press the keyboard's search key.",
                    color = if (busy != null) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { run() }, onDone = { run() }),
                modifier = Modifier
                    .width(720.dp)
                    .focusRequester(fieldFocus)
                    .onFocusChanged { fieldFocused = it.isFocused }
                    // A single-line field would swallow D-pad Down; on a TV it must move on to the source chips.
                    .onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) {
                            focusManager.moveFocus(FocusDirection.Down)
                        } else false
                    }
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    .border(if (fieldFocused) 3.dp else 1.dp, if (fieldFocused) Accent else MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(8.dp))
                    .padding(16.dp),
                decorationBox = { inner ->
                    Box {
                        if (text.isEmpty()) Text("Video name…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        inner()
                    }
                },
            )
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 6.dp)) {
                item { Chip("All sources", scopeId == null) { scopeId = null; run() } }
                items(searchable, key = { it.id }) { s -> Chip(s.label, scopeId == s.id) { scopeId = s.id; run() } }
            }
        }
        results.forEach { (s, r) ->
            item(key = "h:${s.id}") {
                Text(
                    s.label + when (r) {
                        SourceResults.Loading -> " · searching…"
                        SourceResults.Waking -> " · Waking ${s.label}…"
                        is SourceResults.Done -> " · ${r.videos.size} result" + if (r.videos.size == 1) "" else "s"
                        is SourceResults.Failed -> " · couldn't search (${r.message})"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    color = Accent,
                )
            }
            if (r is SourceResults.Done && r.videos.isNotEmpty()) {
                item(key = "r:${s.id}") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(8.dp)) {
                        items(r.videos, key = { it.id }) { v ->
                            val e = history[ResumePolicy.key(s.label, v.id, v.size)]
                            VideoCard(
                                thumbUrl = LocalcastClient.thumbUrl(s.hp, v.id),
                                title = v.name.substringBeforeLast('.'),
                                durationMs = v.durationMs,
                                progress = ResumePolicy.progress(e?.positionMs?.takeIf { it > 0 }, v.durationMs),
                                watched = e?.watched == true,
                                subtitle = v.folderPath ?: "",
                                modifier = Modifier.width(300.dp),
                            ) { vm.open(s, v) }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    CtlButton(onClick) { Text((if (selected) "✓ " else "") + text) }
}
