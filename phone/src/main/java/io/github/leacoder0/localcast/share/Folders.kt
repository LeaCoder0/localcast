package io.github.leacoder0.localcast.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The folders the user picked via SAF (`OpenDocumentTree`). The persisted list is the source of truth for
 * order; an entry only counts while its read permission is still in `persistedUriPermissions`.
 */
object Folders {
    private const val FILE = "localcast"
    private const val KEY = "tree_uris"
    private const val TAG = "localcast"
    private val listSer = ListSerializer(String.serializer())

    data class Folder(val treeUri: String, val name: String, val path: String)

    /** Tree URIs that are both stored and still granted. */
    fun trees(context: Context): List<String> {
        val granted = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        return stored(context).filter { it in granted }
    }

    fun list(context: Context): List<Folder> = trees(context).map { describe(context, it) }

    fun add(context: Context, tree: Uri) {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val s = tree.toString()
        val cur = stored(context)
        if (s !in cur) save(context, cur + s)
        SafLibrary.refreshIndexAsync(context)
    }

    fun remove(context: Context, treeUri: String) {
        save(context, stored(context) - treeUri)
        SafLibrary.refreshIndexAsync(context)
        runCatching {
            context.contentResolver.releasePersistableUriPermission(Uri.parse(treeUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { Log.w(TAG, "release $treeUri: $it") }
    }

    /** Folder display name from the provider, falling back to the last segment of the tree's document id. */
    fun describe(context: Context, treeUri: String): Folder {
        val uri = Uri.parse(treeUri)
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(treeUri)
        val path = docId.substringAfter(':', docId)
        val name = runCatching {
            context.contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(uri, docId),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: path.trimEnd('/').substringAfterLast('/').ifEmpty { docId }
        return Folder(treeUri, name, path.ifEmpty { docId })
    }

    /** "2 folders · 14 videos" ("14+ videos" when the count stopped early). */
    fun summary(context: Context, folders: Int, videos: Pair<Int, Boolean>): String {
        val r = context.resources
        val (n, capped) = videos
        val v = r.getQuantityString(R.plurals.video_count, n, n).let { if (capped) it.replaceFirst("$n", "$n+") else it }
        return r.getQuantityString(R.plurals.folder_count, folders, folders) + " · " + v
    }

    private fun stored(context: Context): List<String> =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
            ?.let { runCatching { Json.decodeFromString(listSer, it) }.getOrNull() }.orEmpty()

    private fun save(context: Context, list: List<String>) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY, Json.encodeToString(listSer, list.distinct())).apply()
    }
}
