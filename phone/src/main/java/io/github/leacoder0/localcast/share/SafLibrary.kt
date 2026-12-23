package io.github.leacoder0.localcast.share

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Point
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import android.util.LruCache
import io.github.leacoder0.localcast.protocol.BrowseResponse
import io.github.leacoder0.localcast.protocol.DirEntry
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.SubtitleEntry
import io.github.leacoder0.localcast.protocol.Subtitles
import io.github.leacoder0.localcast.protocol.VideoEntry
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [VideoLibrary] over Storage Access Framework trees picked by the user ([Folders]).
 * Every id is checked against the currently granted trees on every request (before any cache), so removing a
 * folder immediately makes its ids 404.
 */
class SafLibrary(context: Context) : VideoLibrary {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val meta = metaCache(app)
    private val thumbs = DiskCache(File(app.cacheDir, "thumbs"), 64L shl 20)
    private val frames = DiskCache(File(app.cacheDir, "frames"), 64L shl 20)

    override val features = listOf(Features.FRAMES, Features.SEARCH, Features.RECENT, Features.PHOTOS, Features.SUBTITLES)

    // ---------------------------------------------------------------- ids

    private fun trusted(): List<String> = Folders.trees(app)

    private fun treeDocId(treeUri: String): String? =
        runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)) }.getOrNull()

    private fun resolve(id: String): Ids.Doc? = Ids.resolve(id, trusted(), ::treeDocId)

    private fun docUri(doc: Ids.Doc): Uri =
        DocumentsContract.buildDocumentUriUsingTree(Uri.parse(doc.treeUri), doc.docId)

    /** Resolve + stat + kind check in one go; null → 404. */
    private fun resolveFile(id: String, accept: (DocRow) -> Boolean): Pair<Ids.Doc, DocRow>? {
        val doc = resolve(id) ?: return null
        val row = stat(doc) ?: return null
        return if (!row.isDir && accept(row)) doc to row else null
    }

    private fun isVideo(r: DocRow) = Media.isVideo(r.name, r.mime)
    private fun isPhoto(r: DocRow) = Media.isPhoto(r.name, r.mime)

    // ---------------------------------------------------------------- queries

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
    )

    /** One document's row, or null (missing, outside the tree → provider SecurityException, …). */
    private fun stat(doc: Ids.Doc): DocRow? = try {
        resolver.query(docUri(doc), columns, null, null, null)?.use { c -> if (c.moveToFirst()) c.row() else null }
    } catch (e: Exception) {
        Log.w(TAG, "stat ${doc.docId}: $e")
        null
    }

    private fun children(doc: Ids.Doc): List<DocRow>? = try {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(doc.treeUri), doc.docId)
        resolver.query(uri, columns, null, null, null)?.use { c -> buildList { while (c.moveToNext()) add(c.row()) } }
    } catch (e: Exception) {
        Log.w(TAG, "children ${doc.docId}: $e")
        null
    }

    private fun android.database.Cursor.row() = DocRow(
        docId = getString(0),
        name = getString(1) ?: "",
        mime = getString(2),
        size = if (isNull(3)) 0 else getLong(3),
        lastModified = if (isNull(4)) 0 else getLong(4),
    )

    private fun dirEntry(doc: Ids.Doc, name: String): DirEntry {
        val count = children(doc)?.let { Mapping.children(it).count } ?: 0
        return DirEntry(Ids.encode(doc.treeUri, doc.docId), name, count)
    }

    // ---------------------------------------------------------------- v1

    override fun roots(): List<DirEntry> = trusted().mapNotNull { tree ->
        val docId = treeDocId(tree) ?: return@mapNotNull null
        dirEntry(Ids.Doc(tree, docId), Folders.describe(app, tree).name)
    }

    override fun browse(dirId: String): BrowseResponse? {
        val doc = resolve(dirId) ?: return null
        val self = stat(doc) ?: return null
        if (!self.isDir) return null
        val rows = children(doc) ?: return null
        val kids = Mapping.children(rows)
        val dirEntries = kids.dirs.map { dirEntry(Ids.Doc(doc.treeUri, it.docId), it.name) }
        val videos = withMeta(kids.videos.map { Ids.Doc(doc.treeUri, it.docId) to it }, budgetMs = Long.MAX_VALUE)
            .map { (d, row, m) -> Mapping.video(Ids.encode(d.treeUri, d.docId), row, m) }
        val photos = kids.photos.map { Mapping.photo(Ids.encode(doc.treeUri, it.docId), it) }
        return BrowseResponse(dirs = dirEntries, videos = Mapping.sortVideos(videos), photos = Mapping.sortPhotos(photos))
    }

    override fun media(id: String): MediaFile? {
        val (doc, row) = resolveFile(id, ::isVideo) ?: return null
        val pfd = try {
            resolver.openFileDescriptor(docUri(doc), "r")
        } catch (e: Exception) {
            Log.w(TAG, "open ${doc.docId}: $e")
            null
        } ?: return null
        val size = pfd.statSize.takeIf { it >= 0 } ?: row.size
        val mime = Media.mimeFor(row.name, row.mime)
        return object : MediaFile {
            override val size = size
            override val mime = mime
            override fun open(start: Long, length: Long): InputStream {
                val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                if (start > 0) stream.channel.position(start)
                return BoundedInputStream(stream, length)
            }

            override fun close() = pfd.close()
        }
    }

    override fun thumbnail(id: String): ByteArray? {
        val (doc, row) = resolveFile(id) { isVideo(it) || isPhoto(it) } ?: return null // authorise before caches
        memThumbs.get(id)?.let { return it }
        val uri = docUri(doc)
        val key = Mapping.cacheKey(uri.toString(), row.size, row.lastModified)
        thumbs.get(key)?.let { memThumbs.put(id, it); return it }
        val bitmap = if (isPhoto(row)) {
            decodeImage(uri, THUMB_W)
        } else {
            providerThumb(uri) ?: frameThumb(uri, metaOf(doc, row).durationMs)
        } ?: return null
        val jpeg = bitmap.toJpeg()
        thumbs.put(key, jpeg)
        meta.save()
        memThumbs.put(id, jpeg)
        return jpeg
    }

    // ---------------------------------------------------------------- v2: frames

    override fun frame(id: String, tMs: Long, width: Int): ByteArray? {
        val (doc, row) = resolveFile(id, ::isVideo) ?: return null
        val uri = docUri(doc)
        val bucket = Params.frameBucket(tMs)
        val key = Mapping.cacheKey(uri.toString(), row.size, row.lastModified) + "|frame|$bucket|$width"
        frames.get(key)?.let { return it }
        val m = metaOf(doc, row)
        val height = if (m.width > 0 && m.height > 0) maxOf(1, (width.toLong() * m.height / m.width).toInt()) else width
        val bitmap = retrievers.use(uri.toString(), { openRetriever(uri) }) { mmr ->
            frameAt(mmr, bucket * 1000, width, height)
        } ?: return null
        return bitmap.toJpeg().also { frames.put(key, it) }
    }

    // ---------------------------------------------------------------- v2: search / recent / video

    override fun search(query: String, limit: Int): List<VideoEntry> =
        listed(IndexQuery.search(index().entries, query, limit, trusted().toSet()))

    override fun recent(limit: Int): List<VideoEntry> =
        listed(IndexQuery.recent(index().entries, limit, trusted().toSet()))

    override fun video(id: String): VideoEntry? {
        val (doc, row) = resolveFile(id, ::isVideo) ?: return null
        val hit = index().entries.firstOrNull { it.id == id }
        val v = Mapping.video(id, row, metaOf(doc, row))
        return v.copy(folderId = hit?.folderId, folderPath = hit?.folderPath)
    }

    /** Index entries → VideoEntry with folder; metadata from cache, probing the rest within a time budget. */
    private fun listed(entries: List<IndexEntry>): List<VideoEntry> {
        val byId = entries.associateBy { it.id }
        return withMeta(entries.map { Ids.Doc(it.treeUri, it.row.docId) to it.row }, budgetMs = LIST_PROBE_BUDGET_MS)
            .map { (d, row, m) ->
                val id = Ids.encode(d.treeUri, d.docId)
                val e = byId.getValue(id)
                Mapping.video(id, row, m).copy(folderId = e.folderId, folderPath = e.folderPath)
            }
    }

    // ---------------------------------------------------------------- v2: subtitles

    override fun subtitles(videoId: String): List<SubtitleEntry>? {
        val (doc, row) = resolveFile(videoId, ::isVideo) ?: return null
        val parent = parentOf(doc, videoId) ?: return emptyList()
        val found = ArrayList<Subtitles.Candidate<Ids.Doc>>()
        for (r in children(parent).orEmpty()) {
            if (Media.isHidden(r.name)) continue
            if (!r.isDir && Subtitles.isSubtitle(r.name)) found += Subtitles.Candidate(Ids.Doc(doc.treeUri, r.docId), r.name)
            if (r.isDir && Subtitles.isSubDir(r.name)) {
                for (s in children(Ids.Doc(doc.treeUri, r.docId)).orEmpty()) {
                    if (!s.isDir && Subtitles.isSubtitle(s.name)) found += Subtitles.Candidate(Ids.Doc(doc.treeUri, s.docId), s.name, r.name)
                    if (s.isDir) children(Ids.Doc(doc.treeUri, s.docId)).orEmpty().filter { !it.isDir && Subtitles.isSubtitle(it.name) }
                        .forEach { found += Subtitles.Candidate(Ids.Doc(doc.treeUri, it.docId), it.name, "${r.name}/${s.name}") }
                }
            }
        }
        return Subtitles.select(row.name, found).map { (c, matched) ->
            SubtitleEntry(Ids.encode(c.item.treeUri, c.item.docId), c.displayName, Subtitles.ext(c.name), matched)
        }
    }

    override fun subtitle(id: String): Pair<String, String>? {
        val (doc, row) = resolveFile(id) { Subtitles.isSubtitle(it.name) && it.size in 0..MAX_SUBTITLE_BYTES } ?: return null
        val bytes = runCatching { resolver.openInputStream(docUri(doc))?.use { it.readBytes() } }
            .onFailure { Log.w(TAG, "subtitle ${doc.docId}: $it") }.getOrNull() ?: return null
        return Subtitles.decode(bytes) to Subtitles.ext(row.name)
    }

    /** The folder holding [doc]: from a path-style id (`primary:Download/x.mkv`), else the index, else the provider. */
    private fun parentOf(doc: Ids.Doc, id: String): Ids.Doc? {
        val root = treeDocId(doc.treeUri) ?: return null
        // Only ExternalStorageProvider-style trees (`primary:Download`) have ids that are paths; others are opaque
        // (DownloadsProvider: root `downloads`, children `msf:123` / `raw:/storage/…`).
        if (':' in root && doc.docId != root && doc.docId.startsWith(root.substringBefore(':') + ":")) {
            val p = if ('/' in doc.docId.substringAfter(':')) doc.docId.substringBeforeLast('/') else doc.docId.substringBefore(':') + ":"
            if (Ids.isInside(root, p)) return Ids.Doc(doc.treeUri, p)
        }
        index().entries.firstOrNull { it.id == id }?.let { e -> Ids.decode(e.folderId)?.let { return it } }
        return runCatching {
            DocumentsContract.findDocumentPath(resolver, docUri(doc))?.path?.let { it.getOrNull(it.size - 2) }
        }.getOrNull()?.let { Ids.Doc(doc.treeUri, it) }
    }

    /** Video count from the index: (count, capped). Call off the main thread: may walk the folders. */
    fun countVideos(): Pair<Int, Boolean> = index(rebuildIfFoldersChanged = true).let { idx ->
        val t = trusted().toSet()
        idx.entries.count { it.treeUri in t } to idx.capped
    }

    /**
     * The process-wide tree index. Built synchronously only when none exists; refreshed in the background when
     * older than [INDEX_MAX_AGE_MS] or built for a different folder set (results are filtered by the current
     * folders anyway, so a removed folder never leaks).
     */
    private fun index(rebuildIfFoldersChanged: Boolean = false): TreeIndex {
        val trees = trusted().toSet()
        val cur = currentIndex
        if (cur == null || (rebuildIfFoldersChanged && cur.trees != trees)) {
            return synchronized(indexLock) {
                currentIndex?.takeIf { it.trees == trees } ?: buildIndex().also { currentIndex = it }
            }
        }
        if (cur.trees != trees || SystemClock.elapsedRealtime() - cur.builtAt > INDEX_MAX_AGE_MS) refreshIndexAsync(app)
        return cur
    }

    private fun buildIndex(): TreeIndex {
        val started = SystemClock.elapsedRealtime()
        val trees = trusted()
        val entries = ArrayList<IndexEntry>()
        var seen = 0
        // One BFS queue over all trees, so a huge first folder can't starve the others completely.
        val queue = ArrayDeque<Pair<Ids.Doc, String>>()
        for (t in trees) {
            val root = treeDocId(t) ?: continue
            queue.addLast(Ids.Doc(t, root) to Folders.describe(app, t).name)
        }
        var capped = false
        while (queue.isNotEmpty()) {
            if (seen >= INDEX_CAP) { capped = true; break }
            val (doc, path) = queue.removeFirst()
            val rows = children(doc) ?: continue
            seen += rows.size
            val kids = Mapping.children(rows)
            val folderId = Ids.encode(doc.treeUri, doc.docId)
            kids.videos.forEach { entries += IndexEntry(Ids.encode(doc.treeUri, it.docId), doc.treeUri, it, folderId, path) }
            kids.dirs.forEach { queue.addLast(Ids.Doc(doc.treeUri, it.docId) to "$path/${it.name}") }
        }
        Log.i(TAG, "index: ${entries.size} videos, $seen entries, ${trees.size} folders, capped=$capped " +
            "in ${SystemClock.elapsedRealtime() - started} ms")
        return TreeIndex(trees.toSet(), SystemClock.elapsedRealtime(), entries, capped)
    }

    // ---------------------------------------------------------------- metadata

    private data class WithMeta(val doc: Ids.Doc, val row: DocRow, val meta: Meta)

    /** Attach metadata: cached values directly, uncached ones probed on [probePool] for at most [budgetMs]. */
    private fun withMeta(items: List<Pair<Ids.Doc, DocRow>>, budgetMs: Long): List<WithMeta> {
        val keyed = items.map { (d, r) -> Triple(d, r, Mapping.cacheKey(docUri(d).toString(), r.size, r.lastModified)) }
        val missing = keyed.filter { meta.get(it.third) == null }
        if (missing.isNotEmpty()) {
            val tasks = missing.map { (d, r, _) -> Callable { metaOf(d, r) } }
            runCatching {
                if (budgetMs == Long.MAX_VALUE) probePool.invokeAll(tasks)
                else probePool.invokeAll(tasks, budgetMs, TimeUnit.MILLISECONDS)
            }
            meta.save()
        }
        return keyed.map { (d, r, k) -> WithMeta(d, r, meta.get(k) ?: Meta()) }
    }

    private fun metaOf(doc: Ids.Doc, row: DocRow): Meta {
        val uri = docUri(doc)
        val key = Mapping.cacheKey(uri.toString(), row.size, row.lastModified)
        return meta.get(key) ?: probe(uri).also { meta.put(key, it) }
    }

    private fun probe(uri: Uri): Meta {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(app, uri)
            fun int(k: Int) = mmr.extractMetadata(k)?.toLongOrNull() ?: 0L
            val (w, h) = Mapping.displaySize(
                int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt(),
                int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt(),
                int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt(),
            )
            Meta(int(MediaMetadataRetriever.METADATA_KEY_DURATION), w, h)
        } catch (e: Exception) {
            Log.w(TAG, "probe $uri: $e")
            Meta()
        } finally {
            runCatching { mmr.release() }
        }
    }

    // ---------------------------------------------------------------- video thumbnails & frames

    private fun providerThumb(uri: Uri): Bitmap? = try {
        DocumentsContract.getDocumentThumbnail(resolver, uri, Point(THUMB_W, THUMB_H), null)
    } catch (_: Exception) {
        null // provider doesn't support thumbnails for this document (e.g. not indexed by MediaStore)
    }

    private fun openRetriever(uri: Uri) = MediaMetadataRetriever().apply { setDataSource(app, uri) }

    private fun frameThumb(uri: Uri, durationMs: Long): Bitmap? = try {
        retrievers.use(uri.toString(), { openRetriever(uri) }) { mmr ->
            // Retry from the first frame: some files can't be decoded after a seek.
            listOf(Mapping.thumbTimeUs(durationMs), 0L).distinct()
                .firstNotNullOfOrNull { t -> frameAt(mmr, t, THUMB_W, THUMB_H) }
        }
    } catch (e: Exception) {
        Log.w(TAG, "frame $uri: $e")
        null
    }

    /** Frame scaled to fit [w]x[h], aspect kept. */
    private fun frameAt(mmr: MediaMetadataRetriever, timeUs: Long, w: Int, h: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 27) {
            mmr.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
        } else {
            mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { full ->
                val scale = minOf(w.toFloat() / full.width, h.toFloat() / full.height, 1f)
                Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
                    .also { if (it !== full) full.recycle() }
            }
        }
    }.getOrNull()

    // ---------------------------------------------------------------- photos

    override fun image(id: String, width: Int): ByteArray? {
        val (doc, row) = resolveFile(id, ::isPhoto) ?: return null
        val uri = docUri(doc)
        val key = Mapping.cacheKey(uri.toString(), row.size, row.lastModified) + "|$width"
        memImages.get(key)?.let { return it }
        val jpeg = decodeImage(uri, width)?.toJpeg() ?: return null
        memImages.put(key, jpeg)
        return jpeg
    }

    /** Decode at most [maxWidth] px wide (aspect kept, EXIF orientation applied), or null. */
    private fun decodeImage(uri: Uri, maxWidth: Int): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // compress() can't read HARDWARE bitmaps
                val (w, h) = Imaging.fitWidth(info.size.width, info.size.height, maxWidth)
                if (w != info.size.width) decoder.setTargetSize(w, h)
            }
        } else {
            decodeLegacy(uri, maxWidth)
        }
    } catch (e: Exception) {
        Log.w(TAG, "decode $uri: $e")
        null
    }

    private fun decodeLegacy(uri: Uri, maxWidth: Int): Bitmap? {
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
        }.getOrNull() ?: 1
        val (rotation, mirror) = Imaging.exif(orientation)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        // Width after rotation is what must fit maxWidth.
        val srcW = if (rotation % 180 == 0) bounds.outWidth else bounds.outHeight
        val srcH = if (rotation % 180 == 0) bounds.outHeight else bounds.outWidth
        if (srcW <= 0 || srcH <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = Imaging.sampleSize(srcW, maxWidth) }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val (tw, _) = Imaging.fitWidth(srcW / opts.inSampleSize, srcH / opts.inSampleSize, maxWidth)
        val m = Matrix().apply {
            if (rotation != 0) postRotate(rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
            val rw = if (rotation % 180 == 0) raw.width else raw.height
            postScale(tw.toFloat() / rw, tw.toFloat() / rw)
        }
        if (m.isIdentity) return raw
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
    }

    private fun Bitmap.toJpeg(): ByteArray = ByteArrayOutputStream().use { out ->
        compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        recycle()
        out.toByteArray()
    }

    companion object {
        private const val TAG = "localcast"
        private const val THUMB_W = 480
        private const val MAX_SUBTITLE_BYTES = 8L shl 20
        private const val THUMB_H = 270
        private const val JPEG_QUALITY = 85
        private const val INDEX_CAP = 5000
        private const val INDEX_MAX_AGE_MS = 60_000L
        private const val LIST_PROBE_BUDGET_MS = 3_000L

        /** Thumbnail JPEGs by id, bounded by total size; shared by all instances. */
        private val memThumbs = object : LruCache<String, ByteArray>(8 shl 20) {
            override fun sizeOf(key: String, value: ByteArray) = value.size
        }

        /** Downscaled photo JPEGs by doc|size|mtime|width. */
        private val memImages = object : LruCache<String, ByteArray>(24 shl 20) {
            override fun sizeOf(key: String, value: ByteArray) = value.size
        }

        private fun daemon(name: String) = ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } }

        /** Small pool for MediaMetadataRetriever probes (they're I/O + decoder heavy). */
        private val probePool = Executors.newFixedThreadPool(3, daemon("localcast-probe"))
        private val indexExecutor = Executors.newSingleThreadExecutor(daemon("localcast-index"))
        private val retrievers = RetrieverPool(max = 2, idleMs = 15_000)

        private val indexLock = Any()
        @Volatile private var currentIndex: TreeIndex? = null
        private val refreshing = AtomicBoolean()

        /** Rebuild the index in the background (folder added/removed, or stale). */
        fun refreshIndexAsync(context: Context) {
            if (!refreshing.compareAndSet(false, true)) return
            val app = context.applicationContext
            indexExecutor.execute {
                try {
                    val built = SafLibrary(app).buildIndex()
                    synchronized(indexLock) { currentIndex = built }
                } catch (e: Exception) {
                    Log.w(TAG, "index refresh: $e")
                } finally {
                    refreshing.set(false)
                }
            }
        }

        @Volatile private var sharedMeta: MetaCache? = null
        private fun metaCache(app: Context): MetaCache =
            sharedMeta ?: synchronized(this) { sharedMeta ?: MetaCache(File(app.filesDir, "meta.json")).also { sharedMeta = it } }
    }
}

private class TreeIndex(val trees: Set<String>, val builtAt: Long, val entries: List<IndexEntry>, val capped: Boolean)

/**
 * A couple of open MediaMetadataRetrievers, reused for consecutive frame requests on the same video (opening one
 * over SAF is the slow part). Access is serialised; idle ones are released after [idleMs].
 */
private class RetrieverPool(private val max: Int, private val idleMs: Long) {
    private class Slot(val mmr: MediaMetadataRetriever, var lastUsed: Long)

    private val slots = LinkedHashMap<String, Slot>(4, 0.75f, true)
    private val sweeper = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "localcast-mmr-sweep").apply { isDaemon = true }
    }.apply { scheduleWithFixedDelay({ sweep() }, idleMs, idleMs / 3, TimeUnit.MILLISECONDS) }

    @Synchronized
    fun <T> use(key: String, open: () -> MediaMetadataRetriever, block: (MediaMetadataRetriever) -> T): T {
        val slot = slots[key] ?: Slot(open(), 0).also { s ->
            slots[key] = s
            while (slots.size > max) {
                val eldest = slots.entries.first()
                slots.remove(eldest.key)
                runCatching { eldest.value.mmr.release() }
            }
        }
        slot.lastUsed = SystemClock.elapsedRealtime()
        return try {
            block(slot.mmr)
        } catch (e: Exception) {
            slots.remove(key)
            runCatching { slot.mmr.release() }
            throw e
        }
    }

    @Synchronized
    private fun sweep() {
        val now = SystemClock.elapsedRealtime()
        slots.entries.removeAll { (_, s) ->
            (now - s.lastUsed > idleMs).also { if (it) runCatching { s.mmr.release() } }
        }
    }
}

/** Files keyed by sha1(key) in [dir], trimmed (oldest first) to [maxBytes] every few writes. */
private class DiskCache(private val dir: File, private val maxBytes: Long) {
    private val writes = AtomicInteger()

    init {
        dir.mkdirs()
    }

    private fun file(key: String) = File(dir, sha1(key) + ".jpg")

    fun get(key: String): ByteArray? = file(key).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

    fun put(key: String, bytes: ByteArray) {
        runCatching {
            val f = file(key)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(f)
            if (writes.incrementAndGet() % 20 == 0) trim()
        }
    }

    @Synchronized
    private fun trim() {
        val files = dir.listFiles()?.filter { it.name.endsWith(".jpg") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }

    private fun sha1(s: String) =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Persistent `key → Meta` map (JSON in filesDir), keyed by [Mapping.cacheKey]. */
private class MetaCache(private val file: File) {
    private val ser = MapSerializer(String.serializer(), Meta.serializer())
    private val data: MutableMap<String, Meta> = runCatching {
        Json.decodeFromString(ser, file.readText()).toMutableMap()
    }.getOrElse { mutableMapOf() }
    private var dirty = false

    @Synchronized fun get(key: String): Meta? = data[key]

    @Synchronized fun put(key: String, meta: Meta) {
        data[key] = meta
        dirty = true
    }

    @Synchronized fun save() {
        if (!dirty) return
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(Json.encodeToString(ser, data))
            tmp.renameTo(file)
            dirty = false
        }
    }
}
