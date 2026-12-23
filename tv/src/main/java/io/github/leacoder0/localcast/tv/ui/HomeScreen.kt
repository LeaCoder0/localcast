package io.github.leacoder0.localcast.tv.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import io.github.leacoder0.localcast.tv.data.NsdDiscovery
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.data.SavedSource
import io.github.leacoder0.localcast.tv.data.SourceLogic
import io.github.leacoder0.localcast.tv.data.WatchEntry
import io.github.leacoder0.localcast.tv.data.WatchLogic
import io.github.leacoder0.localcast.tv.data.toQueueItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
object HomeRoute

enum class Health { CHECKING, ONLINE, SLEEPING }

/** Per-source health; keyed by host:port. */
data class SourceStatus(val health: Health = Health.CHECKING, val failures: Int = 0, val nextCheckAt: Long = 0, val platform: String? = null)

class HomeViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val a = app.app
    private val nsd = NsdDiscovery(app, viewModelScope)
    val status = MutableStateFlow<Map<String, SourceStatus>>(emptyMap())
    val recent = MutableStateFlow<Map<String, List<VideoEntry>>>(emptyMap())
    /** "Waking laptop…" / "Opening …" line under the title. */
    val busy = MutableStateFlow<String?>(null)
    /** Player route to navigate to (consumed by the screen). */
    val pendingPlay = MutableStateFlow<PlayerRoute?>(null)
    var lastFocused: String? = null
    private val inFlight = HashSet<String>()
    private var loop: Job? = null

    init {
        viewModelScope.launch {
            nsd.services.collect { found -> found.values.forEach { check(it, force = true) } }
        }
    }

    /** Health check: one quick attempt; sleeping sources back off 5, 10, 20, then 30 s. */
    private fun check(hp: HostPort, force: Boolean = false) {
        if (!inFlight.add(hp.key)) return
        if (force) status.update { it + (hp.key to (it[hp.key] ?: SourceStatus()).copy(nextCheckAt = Long.MAX_VALUE)) }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val info = runCatching { a.client.info(hp) }.getOrNull()
            if (info != null) {
                a.sources.update { SourceLogic.upsert(it, hp, info.name, now, features = info.features) }
                val was = status.value[hp.key]?.health
                status.update { it + (hp.key to SourceStatus(Health.ONLINE, 0, now + 60_000, info.platform)) }
                if (was != Health.ONLINE) Log.i(TAG, "${info.name} (${hp.key}) is online")
                if (Features.RECENT in info.features && (was != Health.ONLINE || recent.value[hp.key] == null)) loadRecent(hp)
            } else {
                val fails = (status.value[hp.key]?.failures ?: 0) + 1
                val wait = SourceLogic.backoffMs(fails)
                status.update { it + (hp.key to SourceStatus(Health.SLEEPING, fails, now + wait)) }
                Log.i(TAG, "${hp.key} not answering (#$fails), next try in ${wait / 1000}s")
            }
            inFlight.remove(hp.key)
        }
    }

    private fun loadRecent(hp: HostPort) = viewModelScope.launch {
        runCatching { a.client.recent(hp, 20) }.onSuccess { list -> recent.update { it + (hp.key to list) } }
    }

    fun onStart() {
        nsd.start()
        // Recheck everything now, then keep a 1 s tick that honours each source's backoff while Home is visible.
        status.update { m -> m.mapValues { it.value.copy(nextCheckAt = 0) } }
        loop?.cancel()
        loop = viewModelScope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                a.sources.sources.value.forEach { s ->
                    val st = status.value[s.hp.key]
                    if (st == null || now >= st.nextCheckAt) check(s.hp)
                }
                delay(1_000)
            }
        }
    }

    fun onStop() {
        nsd.stop()
        loop?.cancel()
    }

    fun remove(s: SavedSource) {
        a.sources.update { SourceLogic.remove(it, s.id) }
        status.update { it - s.hp.key }
        recent.update { it - s.hp.key }
    }

    /** Continue watching / Recently added: open with the folder queue (wake-tolerant). */
    fun open(hp: HostPort, server: String, video: QueueItem, folderId: String?, folderName: String?) {
        viewModelScope.launch {
            busy.value = "Opening ${video.name}…"
            val route = a.prepareFolderPlay(hp, server, video, folderId, folderName) { waking ->
                busy.value = if (waking) "Waking $server…" else "Opening ${video.name}…"
            }
            busy.value = null
            pendingPlay.value = route
        }
    }

    fun dismiss(e: WatchEntry) = a.history.dismiss(e.key)

    override fun onCleared() = nsd.stop()

    private companion object { const val TAG = "LocalcastHome" }
}

@Composable
fun HomeScreen(
    onBrowse: (BrowseRoute) -> Unit,
    onAdd: () -> Unit,
    onSearch: () -> Unit,
    onPlay: (PlayerRoute) -> Unit,
) {
    val app = androidx.compose.ui.platform.LocalContext.current.app
    val vm: HomeViewModel = viewModel()
    val sources by app.sources.sources.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val recent by vm.recent.collectAsStateWithLifecycle()
    val history by app.history.entries.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val pending by vm.pendingPlay.collectAsStateWithLifecycle()
    LaunchedEffect(pending) { pending?.let { vm.pendingPlay.value = null; onPlay(it) } }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) vm.onStart()
            if (e == Lifecycle.Event.ON_STOP) vm.onStop()
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    fun hpFor(server: String, fallback: HostPort) = sources.firstOrNull { it.name == server }?.hp ?: fallback
    val continueRow = remember(history) { WatchLogic.continueRow(history.values) }
    val recentRows = sources.mapNotNull { s ->
        recent[s.hp.key]?.takeIf { it.isNotEmpty() && status[s.hp.key]?.health == Health.ONLINE }?.let { s to it }
    }

    // Focus: restore the last focused card (by key) when coming back, else the first card.
    val allKeys = buildList {
        sources.forEach { add("s:${it.id}") }; add("add")
        continueRow.forEach { add("c:${it.key}") }
        recentRows.forEach { (s, l) -> l.forEach { add("r:${s.id}:${it.id}") } }
        add("search")
    }
    val target = vm.lastFocused?.takeIf { it in allKeys } ?: allKeys.first()
    var focusPending by remember { mutableStateOf(true) }

    @Composable
    fun Modifier.hooks(key: String): Modifier {
        var m = this.onFocusChanged { if (it.isFocused) vm.lastFocused = key }
        if (focusPending && key == target) {
            val fr = remember { FocusRequester() }
            m = m.focusRequester(fr)
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { fr.requestFocus() }; focusPending = false }
        }
        return m
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Column {
                Text("localcast", style = MaterialTheme.typography.displaySmall, color = Accent)
                Text(
                    busy ?: if (sources.isEmpty()) "Searching for sources on your network…" else "Pick a source, or carry on watching",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (busy != null) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "overlay-hint") { OverlayHintCard() }
        item { RowTitle("Sources") }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(8.dp)) {
                items(sources, key = { "s:${it.id}" }) { s ->
                    val st = status[s.hp.key]
                    InfoCard(
                        title = s.label,
                        lines = listOf(
                            s.hp.key,
                            listOfNotNull(
                                when (st?.health) {
                                    Health.ONLINE -> st.platform ?: "online"
                                    Health.SLEEPING -> "Sleeping · retrying"
                                    else -> "checking…"
                                },
                                if (s.manual) "added by IP" else null,
                            ).joinToString(" · "),
                        ),
                        dimmed = st?.health == Health.SLEEPING,
                        onClick = { onBrowse(BrowseRoute(s.hp.host, s.hp.port, s.label, null, s.label)) },
                        onLongClick = { vm.remove(s) },
                        modifier = Modifier.width(300.dp).hooks("s:${s.id}"),
                    )
                }
                item(key = "add") {
                    InfoCard("+  Add by IP", listOf("host[:port]", "for routers that block discovery"), onAdd,
                        Modifier.width(300.dp).hooks("add"))
                }
            }
        }
        if (continueRow.isNotEmpty()) {
            item { RowTitle("Continue watching") }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(8.dp)) {
                    items(continueRow, key = { "c:${it.key}" }) { e ->
                        val hp = hpFor(e.server, HostPort(e.host, e.port))
                        VideoCard(
                            thumbUrl = LocalcastClient.thumbUrl(hp, e.videoId),
                            title = e.name.orEmpty().substringBeforeLast('.'),
                            durationMs = e.durationMs,
                            progress = ResumePolicy.progress(e.positionMs.takeIf { it > 0 }, e.durationMs),
                            watched = false,
                            subtitle = listOfNotNull(if (e.upNext) "Next episode" else null, e.folderName, e.server).joinToString(" · "),
                            onLongClick = { vm.dismiss(e) },
                            modifier = Modifier.width(300.dp).hooks("c:${e.key}"),
                        ) { vm.open(hp, e.server, QueueItem(e.videoId, e.name.orEmpty(), e.size, e.durationMs), e.folderId, e.folderName) }
                    }
                }
            }
        }
        recentRows.forEach { (s, list) ->
            item(key = "rt:${s.id}") { RowTitle("Recently added · ${s.label}") }
            item(key = "rr:${s.id}") {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(8.dp)) {
                    items(list, key = { "r:${s.id}:${it.id}" }) { v ->
                        val e = history[ResumePolicy.key(s.label, v.id, v.size)]
                        VideoCard(
                            thumbUrl = LocalcastClient.thumbUrl(s.hp, v.id),
                            title = v.name.substringBeforeLast('.'),
                            durationMs = v.durationMs,
                            progress = ResumePolicy.progress(e?.positionMs?.takeIf { it > 0 }, v.durationMs),
                            watched = e?.watched == true,
                            subtitle = v.folderPath ?: s.label,
                            modifier = Modifier.width(300.dp).hooks("r:${s.id}:${v.id}"),
                        ) { vm.open(s.hp, s.label, v.toQueueItem(), v.folderId, v.folderPath?.substringAfterLast('/')) }
                    }
                }
            }
        }
        item {
            InfoCard("⌕  Search", listOf("Find videos on one source or all of them"), onSearch,
                Modifier.width(300.dp).padding(top = 8.dp).hooks("search"))
        }
    }
}

@Composable
private fun RowTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
}

/**
 * One-time, non-blocking hint: without "Display over other apps" a phone's "Play on TV" can't bring the app to the
 * front while it's in the background. Re-checked on every resume; hidden once granted or dismissed.
 */
@Composable
private fun OverlayHintCard() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("hints", android.content.Context.MODE_PRIVATE) }
    var granted by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(ctx)) }
    var dismissed by remember { mutableStateOf(prefs.getBoolean("overlayHintDismissed", false)) }
    var noSettingsScreen by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) granted = android.provider.Settings.canDrawOverlays(ctx)
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val mode = io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.hint(granted, dismissed, noSettingsScreen)
    if (mode == io.github.leacoder0.localcast.tv.data.OverlayHint.HIDDEN) return
    Column(
        Modifier
            .padding(vertical = 4.dp)
            .background(MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "To let your phone start videos on this TV, allow \u2018Display over other apps\u2019 for localcast.",
            style = MaterialTheme.typography.titleMedium,
        )
        if (mode == io.github.leacoder0.localcast.tv.data.OverlayHint.ADB_TEXT) {
            Text(
                "This TV has no settings screen for it. From a computer, run:\n${io.github.leacoder0.localcast.tv.data.RemoteLaunchLogic.ADB_GRANT}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (mode == io.github.leacoder0.localcast.tv.data.OverlayHint.BUTTON) {
                CtlButton({
                    try {
                        ctx.startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:${ctx.packageName}"),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (e: android.content.ActivityNotFoundException) {
                        Log.i("LocalcastHome", "overlay settings screen missing; showing the adb command")
                        noSettingsScreen = true
                    }
                }) { Text("Open settings") }
            }
            CtlButton({
                dismissed = true
                prefs.edit().putBoolean("overlayHintDismissed", true).apply()
            }) { Text("Not now") }
        }
    }
}
