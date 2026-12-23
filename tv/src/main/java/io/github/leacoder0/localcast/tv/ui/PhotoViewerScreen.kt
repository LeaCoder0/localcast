package io.github.leacoder0.localcast.tv.ui

import android.util.Log
import android.view.KeyEvent as AKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.size.Precision
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

@Serializable
data class PhotoRoute(val serverName: String, val index: Int)

/** Slideshow interval. */
private const val SLIDE_MS = 5_000L
/** Screen-sized decode; Coil downsamples, RGB565 allowed -> ~4 MB per bitmap. */
private const val MAX_W = 1920
private const val MAX_H = 1080

/**
 * Full-screen photo viewer: Left/Right previous/next, OK toggles a 5 s slideshow, Back exits.
 * Only the current and the next image are requested (the next one is preloaded into Coil's small memory cache).
 */
@Composable
fun PhotoViewerScreen(route: PhotoRoute, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val session = ctx.app.photoSession
    if (session == null || session.photos.isEmpty()) {
        MessageState("No photos", "Open a folder with photos first.", "Back") { onExit() }
        return
    }
    val photos = session.photos
    var index by remember { mutableIntStateOf(route.index.coerceIn(0, photos.lastIndex)) }
    var playing by remember { mutableStateOf(false) }
    var hudUntil by remember { mutableLongStateOf(System.currentTimeMillis() + 3_000) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    fun url(i: Int) = LocalcastClient.imageUrl(session.hp, photos[i].id, MAX_W)
    fun request(i: Int) = ImageRequest.Builder(ctx).data(url(i)).size(MAX_W, MAX_H).precision(Precision.INEXACT).build()
    fun go(delta: Int) {
        index = (index + delta).mod(photos.size)
        hudUntil = System.currentTimeMillis() + 3_000
    }

    // Preload the next photo so Right / the slideshow shows it instantly.
    LaunchedEffect(index) {
        Log.i("LocalcastPhotos", "showing ${index + 1}/${photos.size} ${photos[index].name}")
        if (photos.size > 1) ctx.imageLoader.enqueue(request((index + 1) % photos.size))
    }
    LaunchedEffect(playing, index) {
        if (playing) { delay(SLIDE_MS); go(1) }
    }
    LaunchedEffect(Unit) { while (true) { delay(500); now = System.currentTimeMillis() } }

    val focus = remember { FocusRequester() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (it.nativeKeyEvent.keyCode) {
                    AKeyEvent.KEYCODE_DPAD_LEFT, AKeyEvent.KEYCODE_MEDIA_PREVIOUS -> { go(-1); true }
                    AKeyEvent.KEYCODE_DPAD_RIGHT, AKeyEvent.KEYCODE_MEDIA_NEXT -> { go(1); true }
                    AKeyEvent.KEYCODE_DPAD_CENTER, AKeyEvent.KEYCODE_ENTER, AKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        playing = !playing
                        hudUntil = System.currentTimeMillis() + 3_000
                        Log.i("LocalcastPhotos", "slideshow ${if (playing) "on" else "off"}")
                        true
                    }
                    AKeyEvent.KEYCODE_DPAD_UP, AKeyEvent.KEYCODE_DPAD_DOWN -> { hudUntil = System.currentTimeMillis() + 3_000; true }
                    else -> false
                }
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        AsyncImage(
            model = remember(index) { request(index) },
            contentDescription = photos[index].name,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        if (now < hudUntil || !playing) {
            Text(
                "${index + 1} / ${photos.size}  ·  ${photos[index].name}  ·  " +
                    if (playing) "▶ Slideshow (OK to pause)" else "❚❚ OK to start slideshow · ◀ ▶ browse",
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp)
                    .background(PanelColor, RoundedCornerShape(8.dp)).padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}
