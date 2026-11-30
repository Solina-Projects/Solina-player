package app.solina.player.data.media

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import timber.log.Timber

/**
 * Finds subtitle files inside a folder the user picked with the Storage Access Framework.
 *
 * Android 11+ blocks plain `File` access to non-media files such as .srt, so the folder is
 * granted once (persistable read permission) and searched here through DocumentsContract.
 * The folder is indexed up to [MAX_DEPTH] levels / [MAX_ENTRIES] entries and the index is
 * cached for [TTL_MS], so starting several videos in a row does not rescan the storage.
 */
object VideoSubtitleTreeSearcher {

    private const val TAG = "VideoSubtitleTree"
    private const val MAX_DEPTH = 3
    private const val MAX_ENTRIES = 4000
    private const val TTL_MS = 60_000L

    private class Index(val builtAt: Long, val files: Map<String, Uri>)

    private val cache = HashMap<String, Index>()

    private val subtitleExtensions = setOf("srt", "vtt", "ass", "ssa")

    /** @param candidateNames lower-case file names in priority order, e.g. "movie.fa.srt". */
    @Synchronized
    fun find(context: Context, treeUri: Uri, candidateNames: List<String>): Uri? {
        val key = treeUri.toString()
        val now = System.currentTimeMillis()
        val index = cache[key]?.takeIf { now - it.builtAt < TTL_MS }
            ?: Index(now, buildIndex(context, treeUri)).also { cache[key] = it }
        return candidateNames.firstNotNullOfOrNull { index.files[it.lowercase()] }
    }

    private fun buildIndex(context: Context, treeUri: Uri): Map<String, Uri> {
        val result = LinkedHashMap<String, Uri>()
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return result
        var scanned = 0

        fun walk(parentDocId: String, depth: Int) {
            if (depth > MAX_DEPTH || scanned >= MAX_ENTRIES) return
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val subFolders = ArrayList<String>()
            runCatching {
                context.contentResolver.query(
                    children,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext() && scanned < MAX_ENTRIES) {
                        scanned++
                        val docId = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2).orEmpty()
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            subFolders += docId
                        } else if (name.substringAfterLast('.', "").lowercase() in subtitleExtensions) {
                            result.putIfAbsent(
                                name.lowercase(),
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            )
                        }
                    }
                }
            }.onFailure { Timber.tag(TAG).w(it, "Listing %s failed", parentDocId) }
            subFolders.forEach { walk(it, depth + 1) }
        }

        walk(rootId, 0)
        return result
    }
}
