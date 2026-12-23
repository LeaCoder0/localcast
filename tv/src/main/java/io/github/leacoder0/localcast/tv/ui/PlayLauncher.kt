package io.github.leacoder0.localcast.tv.ui

import android.util.Log
import io.github.leacoder0.localcast.tv.LocalcastApp
import io.github.leacoder0.localcast.tv.data.HostPort
import io.github.leacoder0.localcast.tv.data.PlaySession
import io.github.leacoder0.localcast.tv.data.QueueItem
import io.github.leacoder0.localcast.tv.data.QueueLogic
import io.github.leacoder0.localcast.tv.data.toQueueItem
import io.github.leacoder0.localcast.tv.data.withWake
import io.github.leacoder0.localcast.protocol.Features
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.protocol.VideoEntry
import io.github.leacoder0.localcast.tv.data.RemoteLogic
import io.github.leacoder0.localcast.tv.data.SourceLogic

/**
 * Open a video that wasn't picked inside Browse (Continue watching, Recently added, Search, Watch Next deep link):
 * fetch its folder by [folderId] so the player gets the natural-order queue (Next / auto-next),
 * falling back to a one-item queue if the folder can't be listed.
 */
suspend fun LocalcastApp.prepareFolderPlay(
    hp: HostPort,
    serverName: String,
    video: QueueItem,
    folderId: String?,
    folderName: String?,
    /** Folder listing already fetched by the caller (skips a second request). */
    listing: List<VideoEntry>? = null,
    onWaking: (Boolean) -> Unit = {},
): PlayerRoute {
    val videos = listing ?: folderId?.let { fid ->
        runCatching { withWake(onWaking) { client.browse(hp, fid) } }
            .onFailure { Log.w("LocalcastPlay", "folder listing failed: $it") }
            .getOrNull()?.videos
    }
    val items = videos?.map { it.toQueueItem() }?.let { QueueLogic.playOrder(it) }?.takeIf { list -> list.any { it.id == video.id } }
    session = if (items != null) PlaySession("${hp.key}|$folderId", items, folderId, folderName)
    else PlaySession("${hp.key}|single:${video.id}", listOf(video), folderId, folderName)
    Log.i("LocalcastPlay", "open ${video.name} with a queue of ${session?.items?.size}")
    return PlayerRoute(hp.host, hp.port, serverName, video.id, video.name, video.size, video.durationMs)
}

/**
 * Phone-as-remote: turn a validated [PlayRequest] into a player route, the same way a Watch Next deep link is opened.
 * Learns the server's name (remembering it as a source), fetches the folder queue when `folderId` is given, and
 * recovers the video's size/name (listing, `/api/video`, or history) so resume keys match Browse.
 */
suspend fun LocalcastApp.prepareRemotePlay(req: PlayRequest): PlayerRoute {
    val hp = HostPort(req.host, req.port)
    val info = runCatching { withWake { client.info(hp) } }.onFailure { Log.w("LocalcastPlay", "remote: info failed: $it") }.getOrNull()
    val server = info?.name ?: sources.sources.value.firstOrNull { it.hp == hp }?.name?.ifBlank { null } ?: hp.host
    if (info != null) sources.update { SourceLogic.upsert(it, hp, info.name, System.currentTimeMillis(), features = info.features) }
    val listing = req.folderId?.let { fid ->
        runCatching { withWake { client.browse(hp, fid) } }.onFailure { Log.w("LocalcastPlay", "remote: folder failed: $it") }.getOrNull()?.videos
    }
    val detail = if (listing?.any { it.id == req.videoId } != true && info?.has(Features.CHAPTERS) == true) {
        runCatching { client.video(hp, req.videoId) }.getOrNull()
    } else null
    val item = RemoteLogic.resolveItem(req, listing, detail, history.entries.value.values, server)
    val folderName = detail?.folderPath?.substringAfterLast('/')
    return prepareFolderPlay(hp, server, item, req.folderId ?: detail?.folderId, folderName, listing = listing)
}
