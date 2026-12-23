package io.github.leacoder0.localcast.tv

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import io.github.leacoder0.localcast.protocol.PhotoEntry
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.LocalcastClient
import io.github.leacoder0.localcast.tv.data.PlaySession
import io.github.leacoder0.localcast.tv.data.SourceStore
import io.github.leacoder0.localcast.tv.data.TrackMemoryStore
import io.github.leacoder0.localcast.tv.data.WatchHistory
import io.github.leacoder0.localcast.tv.data.WatchNextSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.MutableSharedFlow
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.tv.remote.TvRemoteServer
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Photos of the folder the viewer was opened from (in-memory, like [PlaySession]). */
class PhotoSession(val hp: HostPort, val photos: List<PhotoEntry>)

class LocalcastApp : Application(), ImageLoaderFactory {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Media + images. */
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** JSON API: short connect timeout per attempt; [io.github.leacoder0.localcast.tv.data.withWake] adds the retries. */
    private val api: OkHttpClient by lazy {
        http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
    }
    val client by lazy { LocalcastClient(api) }
    val history by lazy { WatchHistory(this) }
    val sources by lazy { SourceStore(this) }
    val trackMemory by lazy { TrackMemoryStore(this) }
    val subtitlePrefs by lazy { io.github.leacoder0.localcast.tv.data.SubtitlePrefs(this) }
    val browsePrefs by lazy { io.github.leacoder0.localcast.tv.data.BrowsePrefs(this) }
    private val watchNext by lazy { WatchNextSync(this, sources) }

    /** Queue of the folder the current video was opened from (in-memory; see [PlaySession]). */
    @Volatile var session: PlaySession? = null
    @Volatile var photoSession: PhotoSession? = null

    /** Phone requests ("play this"), handed from the HTTP thread to the activity. */
    val remoteRequests = MutableSharedFlow<PlayRequest>(extraBufferCapacity = 4)
    val remoteServer by lazy { TvRemoteServer(this) { remoteRequests.tryEmit(it) } }

    /** Set by an open player: saves its position (used before a remote request replaces the video). */
    @Volatile var savePlayer: (() -> Unit)? = null

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()
        // Keep the launcher's Watch Next row in step with Continue watching.
        appScope.launch(Dispatchers.IO) {
            history.entries.debounce(1_500).collect { watchNext.sync(it.values) }
        }
    }

    /** Low-RAM TV: small memory cache, RGB565 thumbnails, modest disk cache. */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(http)
        .memoryCache { MemoryCache.Builder(this).maxSizeBytes(16 * 1024 * 1024).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("thumbs")).maxSizeBytes(64L * 1024 * 1024).build() }
        .allowRgb565(true)
        .crossfade(false)
        .build()
}
