package io.github.leacoder0.localcast.share

import android.content.pm.ApplicationInfo
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.DirEntry
import io.github.leacoder0.localcast.protocol.VideoEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Play on TV": browse this phone's own shared folders in-process (same ids the server hands out), pick a TV
 * found over NSD, and ask it to stream the video from this phone's server.
 */
class RemoteActivity : ComponentActivity() {
    private lateinit var discovery: TvDiscovery

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        discovery = TvDiscovery(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { RemoteScreen(discovery, onClose = ::finish) }
            }
        }
    }

    // Discovery (and its MulticastLock) only while the screen is visible.
    override fun onStart() {
        super.onStart()
        discovery.start()
    }

    override fun onStop() {
        discovery.stop()
        super.onStop()
    }
}

private data class Place(val dirId: String?, val title: String)

private sealed interface SendState {
    data object Idle : SendState
    data class Sending(val tv: Tv) : SendState
    data class Done(val message: String, val error: Boolean) : SendState
}

@Composable
private fun RemoteScreen(discovery: TvDiscovery, onClose: () -> Unit) {
    val context = LocalContext.current
    val library = remember { SafLibrary(context) }
    val client = remember { TvClient() }
    val scope = rememberCoroutineScope()
    val status by ShareState.status.collectAsStateWithLifecycle()
    val tvs by discovery.tvs.collectAsStateWithLifecycle()
    val searching by discovery.searching.collectAsStateWithLifecycle()

    val stack = remember { mutableStateListOf(Place(null, context.getString(R.string.play_on_tv))) }
    val place = stack.last()
    var listing by remember { mutableStateOf<BrowseResponse?>(null) }
    var selected by remember { mutableStateOf<Pair<VideoEntry, String?>?>(null) }
    var send by remember { mutableStateOf<SendState>(SendState.Idle) }

    LaunchedEffect(place) {
        listing = null
        listing = withContext(Dispatchers.IO) {
            if (place.dirId == null) BrowseResponse(dirs = library.roots()) else library.browse(place.dirId) ?: BrowseResponse()
        }
    }
    BackHandler(enabled = stack.size > 1) { stack.removeAt(stack.lastIndex) }

    fun play(video: VideoEntry, folderId: String?, tv: Tv) {
        val host = Net.lanIpv4(context) ?: status.host
        if (!status.running || host == null) {
            send = SendState.Done(context.getString(R.string.remote_not_sharing), error = true)
            return
        }
        val request = Remote.request(host, status.port, video, folderId)
        send = SendState.Sending(tv)
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { client.play(tv, request) }
            val err = Remote.errorMessage(outcome, tv.name)
            if (err == null) Prefs.setLastTv(context, tv.key)
            send = SendState.Done(err ?: context.getString(R.string.playing_on, tv.name), error = err != null)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (stack.size > 1) stack.removeAt(stack.lastIndex) else onClose() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
            Text(place.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            TvBadge(tvs.size, searching)
        }
        (send as? SendState.Done)?.let { d ->
            Text(
                d.message,
                color = if (d.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (!status.running) {
            Text(stringResource(R.string.remote_not_sharing), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(16.dp))
        }
        HorizontalDivider()
        val l = listing
        when {
            l == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            l.dirs.isEmpty() && l.videos.isEmpty() ->
                Text(stringResource(R.string.remote_empty), modifier = Modifier.padding(16.dp))
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(l.dirs, key = { "d" + it.id }) { d -> DirRow(d) { stack.add(Place(d.id, d.name)) } }
                items(l.videos, key = { "v" + it.id }) { v ->
                    VideoRow(v, library) { selected = v to place.dirId }
                }
            }
        }
    }

    selected?.let { (video, folderId) ->
        TvPickerDialog(
            video = video,
            tvs = tvs.values,
            lastKey = remember { Prefs.lastTv(context) },
            searching = searching,
            discovery = discovery,
            onDismiss = { selected = null },
            onPlay = { tv -> selected = null; play(video, folderId, tv) },
        )
    }
    (send as? SendState.Sending)?.let { s ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text(stringResource(R.string.sending_to, s.tv.name)) },
            text = { CircularProgressIndicator() },
        )
    }
}

@Composable
private fun TvBadge(count: Int, searching: Boolean) {
    val text = when {
        count > 0 -> LocalContext.current.resources.getQuantityString(R.plurals.tv_count, count, count)
        searching -> stringResource(R.string.searching_tvs)
        else -> stringResource(R.string.no_tvs)
    }
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(end = 8.dp))
}

@Composable
private fun DirRow(d: DirEntry, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(40.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(d.name, style = MaterialTheme.typography.bodyLarge)
            Text(LocalContext.current.resources.getQuantityString(R.plurals.item_count, d.count, d.count),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun VideoRow(v: VideoEntry, library: VideoLibrary, onClick: () -> Unit) {
    val thumb by produceState<ImageBitmap?>(null, v.id) {
        value = withContext(Dispatchers.IO) {
            runCatching { library.thumbnail(v.id)?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
                .getOrNull()
        }
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 128.dp, height = 72.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
            thumb?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(v.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(Remote.duration(v.durationMs), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TvPickerDialog(
    video: VideoEntry,
    tvs: Collection<Tv>,
    lastKey: String?,
    searching: Boolean,
    discovery: TvDiscovery,
    onDismiss: () -> Unit,
    onPlay: (Tv) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val choice = Remote.choice(tvs, lastKey)
    var picked by remember { mutableStateOf<String?>(null) }
    val pickedTv = when (choice) {
        is TvChoice.Pick -> choice.tvs.firstOrNull { it.key == picked } ?: choice.preselected
        is TvChoice.Confirm -> choice.tv
        TvChoice.None -> null
    }
    var manual by remember { mutableStateOf("") }
    var manualError by remember { mutableStateOf<String?>(null) }
    val debuggable = remember { context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (choice is TvChoice.Confirm) stringResource(R.string.play_on_named_tv, choice.tv.name)
                else stringResource(R.string.play_on_which_tv),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(video.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                when (choice) {
                    TvChoice.None -> Row(verticalAlignment = Alignment.CenterVertically) {
                        if (searching) CircularProgressIndicator(Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(if (searching) R.string.searching_tvs else R.string.no_tvs_hint))
                    }
                    is TvChoice.Confirm -> Text(choice.tv.address, style = MaterialTheme.typography.bodySmall)
                    is TvChoice.Pick -> choice.tvs.forEach { tv ->
                        Row(
                            Modifier.fillMaxWidth()
                                .selectable(selected = tv == pickedTv, role = Role.RadioButton) { picked = tv.key },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = tv == pickedTv, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(tv.name)
                                Text(tv.address, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (debuggable) {
                    // Debug builds only: reach a TV NSD can't see (emulators, adb reverse, other subnets).
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = manual,
                            onValueChange = { manual = it; manualError = null },
                            label = { Text(stringResource(R.string.add_tv_by_ip)) },
                            singleLine = true,
                            isError = manualError != null,
                            supportingText = manualError?.let { e -> { Text(e) } },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            val addr = Remote.parseAddress(manual)
                            if (addr == null) {
                                manualError = context.getString(R.string.bad_address)
                            } else scope.launch {
                                val tv = withContext(Dispatchers.IO) { discovery.addManual(addr.first, addr.second) }
                                if (tv == null) manualError = context.getString(R.string.no_tv_at, "${addr.first}:${addr.second}")
                                else { picked = tv.key; manual = "" }
                            }
                        }) { Text(stringResource(R.string.add)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pickedTv != null, onClick = { pickedTv?.let(onPlay) }) {
                Text(stringResource(R.string.play))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
