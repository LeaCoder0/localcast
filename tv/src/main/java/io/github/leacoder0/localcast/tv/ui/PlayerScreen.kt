package io.github.leacoder0.localcast.tv.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.graphics.Color as AColor
import android.util.Log
import android.view.KeyEvent as AKeyEvent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.leacoder0.localcast.protocol.Chapter
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.SubtitleEntry
import io.github.leacoder0.localcast.protocol.Subtitles
import io.github.leacoder0.localcast.tv.data.AspectMode
import io.github.leacoder0.localcast.tv.data.ChapterLogic
import io.github.leacoder0.localcast.tv.data.ConvertLogic
import io.github.leacoder0.localcast.tv.data.FramePreview
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.QueueLogic
import io.github.leacoder0.localcast.tv.data.ResumePolicy
import io.github.leacoder0.localcast.tv.data.SeekLogic
import io.github.leacoder0.localcast.tv.data.SleepMode
import io.github.leacoder0.localcast.tv.data.SleepTimer
import io.github.leacoder0.localcast.tv.data.Speeds
import io.github.leacoder0.localcast.tv.data.SubtitleDelay
import io.github.leacoder0.localcast.tv.data.SubtitleStyle
import io.github.leacoder0.localcast.tv.data.TrackChoice
import io.github.leacoder0.localcast.tv.data.TrackLogic
import io.github.leacoder0.localcast.tv.data.TrackMemoryStore
import io.github.leacoder0.localcast.tv.data.TrackOption
import io.github.leacoder0.localcast.tv.data.WatchMeta
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlinx.serialization.Serializable

@Serializable
data class PlayerRoute(
    val host: String,
    val port: Int,
    val serverName: String,
    val videoId: String,
    val title: String,
    val size: Long,
    val durationMs: Long,
)

private const val TAG = "LocalcastPlayer"
private const val SEEK_STEP_MS = SeekLogic.STEP_MS
private const val SAVE_EVERY_MS = 5_000L
/** Overlay auto-hides after this long without input while playing. */
private const val OVERLAY_MS = 4_000L
/** Seek-preview frame stays up this long after the last seek press. */
private const val PREVIEW_MS = 2_500L
/** Format id prefix of sidecar subtitle tracks (Media3 may prepend its own "N:"). */
private const val SIDECAR_ID = "sidecar:"
/** How long opening a video may wait for the server's feature list / sidecar subtitle list. */
private const val SIDECAR_WAIT_MS = 2_500L

/** A playback failure; [decode] = the TV can't decode/parse it, so a converted stream may help. */
private data class PlayError(val title: String, val detail: String?, val decode: Boolean)

private fun describe(e: PlaybackException): PlayError {
    val detail = "${e.errorCodeName}${e.cause?.message?.let { ": $it" } ?: ""}"
    return when (e.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> PlayError("This TV can't decode this format.", detail, true)
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
            PlayError("This file's container isn't supported or is damaged.", detail, true)
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> PlayError("Lost the connection to the server.", detail, false)
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            PlayError("The server couldn't serve this file (was it moved or deleted?).", detail, false)
        else -> PlayError("Playback failed.", detail, false)
    }
}

/** Where a supported track lives in Media3 `Tracks`, so a [TrackOption] can be turned into an override. */
private class TrackRef(val group: Tracks.Group, val index: Int)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(route: PlayerRoute, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.app
    val hp = remember(route) { HostPort(route.host, route.port) }
    val debuggable = remember { (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }

    // Folder queue handed over by Browse (natural name order); falls back to just this video.
    val session = remember(route) { app.session?.takeIf { s -> s.items.any { it.id == route.videoId } } }
    val queue = remember(route) { session?.items ?: listOf(QueueItem(route.videoId, route.title, route.size, route.durationMs)) }
    /** Track memory is per folder ("series"). */
    val memoryKey = remember(route) { "${route.serverName}|${session?.folderKey ?: "single:${route.videoId}"}" }
    var current by remember { mutableStateOf(queue.first { it.id == route.videoId }) }
    val next = QueueLogic.nextAfter(queue, current.id)
    fun resumeKey(item: QueueItem) = ResumePolicy.key(route.serverName, item.id, item.size)
    fun meta(item: QueueItem, durationMs: Long = item.durationMs) = WatchMeta(
        route.serverName, route.host, route.port, item.id, item.name, item.size, durationMs,
        session?.folderId, session?.folderName,
    )

    val subClock = remember { SubtitleClock() }
    val player = remember {
        ExoPlayer.Builder(ctx)
            .setRenderersFactory(SubtitleRenderersFactory(ctx, subClock))
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(app.http)))
            .setSeekBackIncrementMs(SEEK_STEP_MS)
            .setSeekForwardIncrementMs(SEEK_STEP_MS)
            .build()
    }

    // ---- state -------------------------------------------------------------------------------------------
    var features by remember { mutableStateOf<Set<String>>(emptySet()) } // v1 server = empty -> v2 UI hidden
    var isPlaying by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<PlayError?>(null) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(route.durationMs) }
    var overlayUntil by remember { mutableLongStateOf(0L) }
    var ended by remember { mutableStateOf(false) }
    var upNextDismissed by remember { mutableStateOf(false) }
    var focusTarget by remember { mutableStateOf<Ctl?>(null) }
    var controlsFocused by remember { mutableStateOf(false) }
    var pendingSeekTarget by remember { mutableStateOf<Long?>(null) }
    var lastSeekAt by remember { mutableLongStateOf(0L) }
    var previewTarget by remember { mutableStateOf<Long?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var audioOptions by remember { mutableStateOf<List<TrackOption>>(emptyList()) }
    var textOptions by remember { mutableStateOf<List<TrackOption>>(emptyList()) }
    var textOff by remember { mutableStateOf(false) }
    val trackRefs = remember { HashMap<Pair<Int, Int>, TrackRef>() } // (type, ordinal) -> ref
    var tracksAppliedFor by remember { mutableStateOf<String?>(null) }
    var speed by remember { mutableFloatStateOf(1f) }
    var aspect by remember { mutableStateOf(AspectMode.FIT) }
    var chapters by remember { mutableStateOf<List<Chapter>>(emptyList()) }
    var introEnteredAt by remember { mutableStateOf<Pair<Int, Long>?>(null) } // (chapter index, position)
    var skipFocused by remember { mutableStateOf(false) }
    var converted by remember { mutableStateOf(false) }
    var convertWantedMs by remember { mutableStateOf<Long?>(null) }
    var lastGoodPosition by remember { mutableLongStateOf(0L) }
    var sleep by remember { mutableStateOf(SleepTimer()) }
    val owner = LocalLifecycleOwner.current
    /** A video was loaded while the app wasn't visible: start it once we are. */
    var playOnStart by remember { mutableStateOf(false) }
    var sleepFiredAt by remember { mutableStateOf<Long?>(null) }
    var lastInputAt by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val scope = rememberCoroutineScope()
    val featuresReady = remember(hp) { CompletableDeferred<Set<String>>() }
    /** Sidecar subtitle files attached to the current media item. */
    var sidecars by remember { mutableStateOf<List<SubtitleEntry>>(emptyList()) }
    var subStyle by remember { mutableStateOf(app.subtitlePrefs.style) }
    var subDelay by remember { mutableLongStateOf(0L) }
    /** Between `load` and the new media item being set the player still holds the previous file: don't save it. */
    var loading by remember { mutableStateOf(false) }
    val loadJob = remember { arrayOfNulls<Job>(1) }

    /** While converting, the HLS timeline only covers what's converted so far; trust the server's duration. */
    fun knownDuration(): Long {
        val d = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        return if (converted) current.durationMs.takeIf { it > 0 } ?: d ?: 0 else d ?: current.durationMs
    }

    fun savePosition() {
        if (error != null || loading) return
        if (ended) { app.history.finished(meta(current), QueueLogic.nextAfter(queue, current.id)?.let { meta(it) }); return }
        val pos = player.currentPosition
        app.history.record(meta(current), pos, knownDuration())
        Log.i(TAG, "saved resume ${current.name} ${pos}ms / ${knownDuration()}ms")
    }

    // ---- tracks ------------------------------------------------------------------------------------------
    fun readTracks(tracks: Tracks) {
        trackRefs.clear()
        val audio = ArrayList<TrackOption>()
        val text = ArrayList<TrackOption>()
        for (g in tracks.groups) {
            val out = when (g.type) { C.TRACK_TYPE_AUDIO -> audio; C.TRACK_TYPE_TEXT -> text; else -> null } ?: continue
            for (i in 0 until g.length) {
                // Unsupported tracks are listed too (greyed, with a reason) so the user knows they exist.
                val f = g.getTrackFormat(i)
                val opt = TrackOption(
                    ordinal = out.size,
                    language = f.language,
                    label = f.label,
                    mimeType = f.sampleMimeType,
                    channels = f.channelCount.coerceAtLeast(0),
                    forced = (f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                    selected = g.isTrackSelected(i),
                    supported = g.isTrackSupported(i),
                    external = f.id?.contains(SIDECAR_ID) == true,
                )
                trackRefs[g.type to opt.ordinal] = TrackRef(g, i)
                out += opt
            }
        }
        audioOptions = audio
        textOptions = text
        textOff = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
    }

    fun selectTrack(type: Int, opt: TrackOption) {
        val ref = trackRefs[type to opt.ordinal] ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.index))
            .build()
        val label = if (type == C.TRACK_TYPE_AUDIO) TrackLogic.audioLabel(opt) else TrackLogic.subtitleLabel(opt)
        Log.i(TAG, "${if (type == C.TRACK_TYPE_AUDIO) "audio" else "subtitles"} selected: #${opt.ordinal} $label (${opt.language})")
    }

    fun subtitlesOff() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        Log.i(TAG, "subtitles selected: off")
    }

    fun userAudio(opt: TrackOption) {
        if (!opt.supported) { Log.i(TAG, "audio ${TrackLogic.audioLabel(opt)} not supported by this TV's decoders"); return }
        selectTrack(C.TRACK_TYPE_AUDIO, opt)
        app.trackMemory.put(memoryKey, TrackMemoryStore.AUDIO, TrackLogic.choiceFor(opt))
    }

    fun userSubtitle(opt: TrackOption?) {
        if (opt?.supported == false) return
        if (opt == null) subtitlesOff() else selectTrack(C.TRACK_TYPE_TEXT, opt)
        app.trackMemory.put(memoryKey, TrackMemoryStore.TEXT, opt?.let { TrackLogic.choiceFor(it) } ?: TrackChoice.OFF)
    }

    /** Apply the folder's remembered audio/subtitle choice to a newly opened video. */
    fun applyRememberedTracks() {
        app.trackMemory.get(memoryKey, TrackMemoryStore.AUDIO)?.let { c ->
            TrackLogic.pick(c, audioOptions)?.let { if (!it.selected) selectTrack(C.TRACK_TYPE_AUDIO, it) }
            Log.i(TAG, "remembered audio for folder: ${c.encode()}")
        }
        // A subtitle file made for this video (recognised by name) beats the folder's habit, e.g. "off" in Downloads.
        val auto = Subtitles.preferred(current.name, sidecars, Locale.getDefault().language)
        if (auto != null) {
            textOptions.firstOrNull { it.external && it.label == auto.name }?.let { selectTrack(C.TRACK_TYPE_TEXT, it) }
            Log.i(TAG, "auto-picked subtitle file ${auto.name}")
            return
        }
        app.trackMemory.get(memoryKey, TrackMemoryStore.TEXT)?.let { c ->
            if (c.off) subtitlesOff() else TrackLogic.pick(c, textOptions)?.let { selectTrack(C.TRACK_TYPE_TEXT, it) }
            Log.i(TAG, "remembered subtitles for folder: ${c.encode()}")
        }
    }

    // ---- loading -----------------------------------------------------------------------------------------
    /** Sidecar subtitle files for [videoId]; empty when the server doesn't offer them or is slow to answer. */
    suspend fun fetchSidecars(videoId: String): List<SubtitleEntry> {
        val f = withTimeoutOrNull(SIDECAR_WAIT_MS) { featuresReady.await() } ?: return emptyList()
        if (Features.SUBTITLES !in f) return emptyList()
        return withTimeoutOrNull(SIDECAR_WAIT_MS) {
            runCatching { app.client.subtitles(hp, videoId) }.onFailure { Log.w(TAG, "subtitles: $it") }.getOrNull()
        }.orEmpty()
    }

    /**
     * The media item with [subs] attached. The [Subtitles.preferred] file (same name as the video, …) is flagged
     * default so it shows without a trip to the menu.
     */
    fun mediaItem(url: String, mime: String?, subs: List<SubtitleEntry>, videoName: String): MediaItem {
        val preferred = Subtitles.preferred(videoName, subs, Locale.getDefault().language)
        val configs = subs.map { s ->
            val t = Subtitles.tags(videoName, s.name)
            val flags = (if (s == preferred) C.SELECTION_FLAG_DEFAULT else 0) or (if (t.forced) C.SELECTION_FLAG_FORCED else 0)
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(LocalcastClient.subtitleUrl(hp, s.id)))
                .setId(SIDECAR_ID + s.id)
                .setMimeType(Subtitles.mimeType(s.format))
                .setLanguage(t.language)
                .setLabel(s.name)
                .setSelectionFlags(flags)
                .build()
        }
        if (subs.isNotEmpty()) Log.i(TAG, "sidecar subtitles: ${subs.map { it.name }} default=${preferred?.name}")
        return MediaItem.Builder().setUri(url).apply { if (mime != null) setMimeType(mime) }
            .setSubtitleConfigurations(configs).build()
    }

    /** Load [item] into the single player instance, from its own resume point. */
    fun load(item: QueueItem) {
        current = item
        app.session?.lastPlayedId = item.id
        ended = false
        upNextDismissed = false
        pendingSeekTarget = null
        previewTarget = null
        error = null
        converted = false
        convertWantedMs = null
        introEnteredAt = null
        tracksAppliedFor = null
        duration = item.durationMs
        position = 0
        // Overrides point at the previous file's track groups; the folder memory is re-applied once tracks arrive.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        val start = ResumePolicy.startPosition(app.history.resumePosition(resumeKey(item)), item.durationMs)
        subDelay = app.subtitlePrefs.delay(resumeKey(item))
        subClock.delayUs = subDelay * 1000
        sidecars = emptyList()
        Log.i(TAG, "opening ${item.name} at ${start}ms (subtitle delay ${subDelay}ms)")
        loading = true
        player.stop()
        loadJob[0]?.cancel()
        loadJob[0] = scope.launch {
            val subs = fetchSidecars(item.id)
            sidecars = subs
            loading = false
            player.setMediaItem(mediaItem(LocalcastClient.mediaUrl(hp, item.id), null, subs, item.name), start)
            player.prepare()
            // Never start sound behind another app (e.g. a phone request while the TV shows its launcher):
            // if we're not visible, wait for ON_START.
            val visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            player.playWhenReady = visible
            playOnStart = !visible
        }
    }

    /** Switch the same player to the laptop's HLS transcode of the current video. */
    fun playConverted() {
        val wanted = lastGoodPosition
        error = null
        converted = true
        convertWantedMs = wanted
        val url = LocalcastClient.hlsUrl(hp, current.id)
        Log.i(TAG, "playing converted stream $url (wanted ${wanted}ms)")
        player.setMediaItem(mediaItem(url, MimeTypes.APPLICATION_M3U8, sidecars, current.name), 0)
        player.prepare()
        player.playWhenReady = true
    }

    /** Next button / MEDIA_NEXT / Play now / auto-advance. Saves (or clears) the current position first. */
    fun playNext() {
        val n = QueueLogic.nextAfter(queue, current.id) ?: return
        savePosition()
        load(n)
    }

    fun exitToHome() {
        Log.i(TAG, "sleep timer: no input for ${SleepTimer.EXIT_AFTER_MS / 1000}s, leaving the player")
        savePosition()
        onExit()
        ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun fireSleep() {
        player.pause()
        savePosition()
        sleepFiredAt = System.currentTimeMillis()
        Log.i(TAG, "sleep timer fired (${sleep.mode}): paused")
        sleep = SleepTimer()
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) sleepFiredAt = null
            }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    duration = knownDuration()
                    convertWantedMs?.let { wanted ->
                        convertWantedMs = null
                        val available = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
                        val start = ConvertLogic.startAt(wanted, available)
                        Log.i(TAG, "converted stream ready: ${available}ms available, starting at ${start}ms")
                        if (start > 0) player.seekTo(start)
                    }
                }
                if (state == Player.STATE_ENDED) {
                    ended = true
                    app.history.finished(meta(current), QueueLogic.nextAfter(queue, current.id)?.let { meta(it) })
                    if (sleep.firesNow(System.currentTimeMillis(), videoEnded = true)) { fireSleep(); return }
                    val hasNext = QueueLogic.nextAfter(queue, current.id) != null
                    if (QueueLogic.autoAdvanceOnEnd(hasNext, upNextDismissed || sleep.blocksAutoNext)) {
                        Log.i(TAG, "auto-next after ${current.name}")
                        playNext()
                    }
                }
            }
            override fun onPlayerError(e: PlaybackException) {
                Log.w(TAG, "playback error ${e.errorCodeName}", e)
                error = describe(e).let { if (converted) it.copy(decode = false) else it }
            }
            override fun onTracksChanged(tracks: Tracks) {
                val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                if (video.isNotEmpty() && video.none { it.isSupported }) {
                    val mime = video.first().getTrackFormat(0).sampleMimeType
                    error = PlayError("This TV can't decode this format.", "video codec $mime not supported by this TV", !converted)
                    player.pause()
                    return
                }
                readTracks(tracks)
                if (tracksAppliedFor != current.id && (audioOptions.isNotEmpty() || textOptions.isNotEmpty())) {
                    tracksAppliedFor = current.id
                    applyRememberedTracks()
                }
            }
        }
        player.addListener(listener)
        load(current)
        val saver = { savePosition() }
        app.savePlayer = saver
        onDispose {
            if (app.savePlayer === saver) app.savePlayer = null
            savePosition()
            player.removeListener(listener)
            player.release()
        }
    }

    // Server capabilities: a v1 server has no `features`, so all v2 UI stays hidden.
    LaunchedEffect(hp) {
        features = runCatching { app.client.info(hp).features.toSet() }.getOrDefault(emptySet())
        featuresReady.complete(features)
        Log.i(TAG, "server features: $features")
    }

    // Chapters: fetched once per opened video (laptop sources only).
    LaunchedEffect(current.id, features) {
        chapters = emptyList()
        if (Features.CHAPTERS in features) {
            chapters = runCatching { app.client.video(hp, current.id).chapters.orEmpty() }
                .onFailure { Log.w(TAG, "chapters: $it") }.getOrDefault(emptyList())
            Log.i(TAG, "chapters for ${current.name}: ${chapters.map { "${it.title}@${it.startMs}" }}")
        }
    }

    // Pause + save when the app is backgrounded (HOME, input switch).
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) { savePosition(); player.pause() }
            if (e == Lifecycle.Event.ON_START && playOnStart) { playOnStart = false; player.play() }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    // UI clock, periodic resume save, sleep timer.
    LaunchedEffect(player) {
        var sinceSave = 0L
        while (true) {
            position = player.currentPosition
            if (error == null) lastGoodPosition = position
            delay(250)
            sinceSave += 250
            now = System.currentTimeMillis()
            // Keep the displayed time on the seek target until the player has caught up with it.
            pendingSeekTarget?.let { if (now - lastSeekAt < SeekLogic.ACCUMULATE_WINDOW_MS) position = it }
            if (sinceSave >= SAVE_EVERY_MS) {
                sinceSave = 0
                if (player.isPlaying) savePosition()
            }
            if (sleep.firesNow(now, videoEnded = false)) fireSleep()
            sleepFiredAt?.let { if (SleepTimer().shouldExit(it, lastInputAt, now)) { sleepFiredAt = null; exitToHome() } }
        }
    }

    // Seek-preview frame: debounced so rapid ±10 s presses fetch only the final target.
    LaunchedEffect(pendingSeekTarget, lastSeekAt) {
        val t = pendingSeekTarget ?: return@LaunchedEffect
        delay(FramePreview.DEBOUNCE_MS)
        previewTarget = t
    }

    BackHandler { savePosition(); onExit() }

    fun flashOverlay() { overlayUntil = System.currentTimeMillis() + OVERLAY_MS }

    /** ±10 s from buttons, D-pad (when focus is on the video) and media keys; quick presses add up. */
    fun seekBy(delta: Long) {
        if (error != null) return
        val t = System.currentTimeMillis()
        val target = SeekLogic.target(player.currentPosition, pendingSeekTarget, t - lastSeekAt, delta, knownDuration())
        pendingSeekTarget = target
        lastSeekAt = t
        player.seekTo(target)
        position = target
        ended = false
        flashOverlay()
        Log.i(TAG, "seek ${if (delta > 0) "+" else ""}${delta / 1000}s -> ${target}ms")
    }

    /** Show the controls and put focus on [ctl] (Next falls back to Play/Pause on the last video). */
    fun openControls(ctl: Ctl) {
        flashOverlay()
        focusTarget = if (ctl == Ctl.NEXT && QueueLogic.nextAfter(queue, current.id) == null) Ctl.PLAY else ctl
    }

    fun togglePlay() {
        if (error != null) return
        if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0); ended = false; player.play() }
        else if (player.isPlaying) player.pause() else player.play()
    }

    fun openMenu() { if (error == null) menuOpen = true }
    fun closeMenu() { menuOpen = false; openControls(Ctl.MENU) }
    // Declared after the player's BackHandler so it wins while the menu is open.
    BackHandler(enabled = menuOpen) { closeMenu() }

    // ---- derived UI state --------------------------------------------------------------------------------
    val err = error
    val showControls = err == null && !menuOpen &&
        (!isPlaying || buffering || ended || now < overlayUntil || System.currentTimeMillis() < overlayUntil)
    val showUpNext = err == null && !menuOpen &&
        QueueLogic.showUpNext(next != null, upNextDismissed || sleep.blocksAutoNext, ended, position, duration.takeIf { it > 0 } ?: 0)
    val introIdx = if (err == null) ChapterLogic.introAt(chapters, position, duration) else -1
    LaunchedEffect(introIdx) { introEnteredAt = if (introIdx >= 0) introIdx to position else null }
    val introEnd = if (introIdx >= 0) ChapterLogic.endOf(chapters, introIdx, duration) else 0
    val showSkip = err == null && !menuOpen && introIdx >= 0 &&
        introEnteredAt?.let { (i, at) -> i == introIdx && ChapterLogic.skipVisible(at, position, introEnd) } == true
    val previewUrl = previewTarget?.takeIf { Features.FRAMES in features && System.currentTimeMillis() - lastSeekAt < PREVIEW_MS }
        ?.let { FramePreview.url(hp.baseUrl, current.id, it) }
    val chapterIdx = ChapterLogic.indexAt(chapters, position, duration)

    val rootFocus = remember { FocusRequester() }
    val playNowFocus = remember { FocusRequester() }
    val skipFocus = remember { FocusRequester() }
    val convertFocus = remember { FocusRequester() }
    // Keep focus somewhere valid as the buttons, cards and menu come and go.
    LaunchedEffect(showUpNext) {
        if (menuOpen) return@LaunchedEffect
        withFrameNanos { }
        runCatching { if (showUpNext) playNowFocus.requestFocus() else if (!controlsFocused) rootFocus.requestFocus() }
    }
    LaunchedEffect(showSkip) {
        if (menuOpen || showUpNext) return@LaunchedEffect
        withFrameNanos { }
        runCatching { if (showSkip) skipFocus.requestFocus() else if (skipFocused) rootFocus.requestFocus() }
    }
    LaunchedEffect(showControls) {
        if (!showControls && !showUpNext && !menuOpen && !(showSkip && skipFocused)) runCatching { rootFocus.requestFocus() }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent {
                // Handle Back here rather than only via BackHandler: with a button or menu row focused, Compose
                // would otherwise spend the first Back press clearing focus (needing a second press).
                if (it.nativeKeyEvent.keyCode == AKeyEvent.KEYCODE_BACK) {
                    if (it.type == KeyEventType.KeyUp) {
                        if (menuOpen) closeMenu() else { savePosition(); onExit() }
                    }
                    return@onPreviewKeyEvent true
                }
                if (it.type == KeyEventType.KeyDown) {
                    lastInputAt = System.currentTimeMillis()
                    // Any key while the controls are up restarts their 4 s auto-hide.
                    if (showControls) flashOverlay()
                }
                false
            }
            // Keys not consumed by a focused button bubble up to here.
            // Left/Right: when focus is on the video they seek; when it is in the control row, the Up-next card,
            // Skip intro or the menu they are left unconsumed so Compose moves focus between buttons.
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                val code = ev.nativeKeyEvent.keyCode
                if (menuOpen) {
                    return@onKeyEvent when (code) {
                        AKeyEvent.KEYCODE_MENU -> { closeMenu(); true }
                        AKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); true }
                        else -> false
                    }
                }
                if (err != null) return@onKeyEvent if (code == AKeyEvent.KEYCODE_MEDIA_NEXT) { playNext(); true } else false
                val inButtons = controlsFocused || showUpNext || (showSkip && skipFocused)
                when (code) {
                    AKeyEvent.KEYCODE_MENU -> { openMenu(); true }
                    AKeyEvent.KEYCODE_MEDIA_NEXT -> { playNext(); true }
                    AKeyEvent.KEYCODE_DPAD_CENTER, AKeyEvent.KEYCODE_ENTER, AKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (inButtons) false else { togglePlay(); openControls(Ctl.PLAY); true }
                    }
                    AKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, AKeyEvent.KEYCODE_SPACE -> { togglePlay(); true }
                    AKeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); true }
                    AKeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); true }
                    AKeyEvent.KEYCODE_DPAD_LEFT -> if (inButtons) false else { seekBy(-SEEK_STEP_MS); true }
                    AKeyEvent.KEYCODE_DPAD_RIGHT -> if (inButtons) false else { seekBy(SEEK_STEP_MS); true }
                    AKeyEvent.KEYCODE_MEDIA_REWIND, AKeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> { seekBy(-SEEK_STEP_MS); true }
                    AKeyEvent.KEYCODE_MEDIA_FAST_FORWARD, AKeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> { seekBy(SEEK_STEP_MS); true }
                    AKeyEvent.KEYCODE_DPAD_DOWN -> if (inButtons) !(showSkip && skipFocused) else { openControls(Ctl.NEXT); true }
                    AKeyEvent.KEYCODE_DPAD_UP -> {
                        when {
                            showUpNext || (showSkip && skipFocused) -> false
                            controlsFocused -> { runCatching { rootFocus.requestFocus() }; true } // back to the video
                            else -> { openControls(Ctl.PLAY); true }
                        }
                    }
                    else -> false
                }
            }
            .focusRequester(rootFocus)
            .focusable(),
    ) {
        AndroidView(
            factory = {
                PlayerView(it).apply {
                    useController = false
                    isFocusable = false
                    keepScreenOn = true
                    setShutterBackgroundColor(AColor.BLACK)
                    this.player = player
                }
            },
            update = {
                it.subtitleView?.let { sv ->
                    sv.applyStyle(subStyle, aboveControls = showControls)
                    // With the menu open, keep the subtitle (the live preview of its settings) clear of the panel.
                    val right = if (menuOpen) (MENU_WIDTH.value * sv.resources.displayMetrics.density).toInt() else 0
                    if (sv.paddingRight != right) sv.setPadding(0, 0, right, 0)
                }
                it.resizeMode = when (aspect) {
                    AspectMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    AspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    AspectMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                }
            },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )

        if (showControls) {
            PlayerOverlay(
                OverlayState(
                    title = current.name,
                    position = position,
                    duration = duration,
                    playing = isPlaying,
                    buffering = buffering,
                    ended = ended,
                    next = next,
                    speed = speed,
                    speedLabel = Speeds.label(speed),
                    converted = converted,
                    previewUrl = previewUrl,
                    previewAtMs = previewTarget ?: 0,
                    chapterTitle = chapters.getOrNull(chapterIdx)?.title,
                ),
                focusTarget = focusTarget,
                onFocusTaken = { focusTarget = null },
                onFocusInRow = { controlsFocused = it },
                onBack10 = { seekBy(-SEEK_STEP_MS) },
                onPlayPause = { togglePlay() },
                onFwd10 = { seekBy(SEEK_STEP_MS) },
                onNext = { playNext() },
                onMenu = { openMenu() },
            )
        }
        if (showSkip) {
            SkipIntroButton(skipFocus, aboveControls = showControls, onFocused = { skipFocused = it }) {
                Log.i(TAG, "skip intro -> ${introEnd}ms")
                player.seekTo(introEnd)
                position = introEnd
                skipFocused = false
                runCatching { rootFocus.requestFocus() }
            }
        }
        if (showUpNext && next != null) {
            UpNextCard(
                title = next.name,
                seconds = QueueLogic.countdownSeconds(position, duration),
                playNowFocus = playNowFocus,
                aboveControls = showControls,
                onPlayNow = { playNext() },
                onCancel = { upNextDismissed = true },
            )
        }
        sleepFiredAt?.let { fired ->
            val left = ((SleepTimer.EXIT_AFTER_MS - (now - maxOf(fired, lastInputAt))) / 1000).coerceAtLeast(0)
            SleepBanner(left)
        }
        if (menuOpen) {
            PlayerMenu(
                MenuState(
                    audio = audioOptions,
                    subtitles = textOptions,
                    subtitlesOff = textOff,
                    subStyle = subStyle,
                    subDelayMs = subDelay,
                    speed = speed,
                    aspect = aspect,
                    chapters = chapters,
                    currentChapter = chapterIdx,
                    sleep = sleep,
                    sleepRemainingMs = sleep.remainingMs(now),
                    sleepChoices = SleepMode.choices(debuggable),
                ),
                MenuActions(
                    onAudio = { userAudio(it) },
                    onSubtitle = { userSubtitle(it) },
                    onSubStyle = { s: SubtitleStyle ->
                        subStyle = s
                        app.subtitlePrefs.style = s
                        Log.i(TAG, "subtitle style $s")
                    },
                    onSubDelay = { step: Long? ->
                        subDelay = if (step == null) 0 else SubtitleDelay.adjust(subDelay, step)
                        subClock.delayUs = subDelay * 1000
                        app.subtitlePrefs.setDelay(resumeKey(current), subDelay)
                        Log.i(TAG, "subtitle delay ${subDelay}ms")
                    },
                    onSpeed = {
                        speed = it
                        player.setPlaybackSpeed(it)
                        Log.i(TAG, "speed ${Speeds.label(it)}")
                    },
                    onAspect = { aspect = it; Log.i(TAG, "aspect $it") },
                    onChapter = { c -> player.seekTo(c.startMs); position = c.startMs; Log.i(TAG, "chapter ${c.title} -> ${c.startMs}ms") },
                    onSleep = { m ->
                        sleep = SleepTimer.start(m, System.currentTimeMillis())
                        Log.i(TAG, "sleep timer: ${m.label}")
                    },
                ),
            )
        }
        if (err != null) {
            ErrorPanel(
                title = err.title,
                videoName = current.name,
                detail = err.detail,
                hasNext = next != null,
                offerConvert = err.decode && Features.TRANSCODE in features && !converted,
                convertFocus = convertFocus,
                onConvert = { playConverted() },
            )
        }
    }
    LaunchedEffect(Unit) { rootFocus.requestFocus() }
}
