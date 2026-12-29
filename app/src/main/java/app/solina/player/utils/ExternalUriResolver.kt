package app.solina.player.utils

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import timber.log.Timber
import java.io.File
import java.net.URLDecoder

/**
 * Resolves media URIs handed to us by other apps (ACTION_VIEW / ACTION_SEND).
 *
 * Some senders — Telegram Plus is the reported case — open their private
 * FileProvider URI through the system chooser without a usable
 * FLAG_GRANT_READ_URI_PERMISSION / ClipData grant, so ExoPlayer dies with
 * "SecurityException: Permission Denial: reading ... FileProvider uri ...
 * requires the provider be exported, or grantUriPermission()".
 *
 * Layered fallback, cheapest first:
 *  1. URI already readable (grant present) -> use as-is.
 *  2. Same display name (preferring a size match) in MediaStore -> use that
 *     content URI, after verifying it is readable. This finds copies the user
 *     saved to Downloads/Gallery.
 *  3. Filesystem path derived from FileProvider-style URI paths
 *     (e.g. /media/Android/data/... -> /storage/emulated/0/Android/data/...)
 *     -> use file:// only when the file is actually readable.
 *  4. Original URI, flagged permission-denied so the UI can explain honestly.
 *
 * Honest limit: a file inside another app's Android/data folder with no URI
 * grant cannot be read directly under scoped storage (no
 * MANAGE_EXTERNAL_STORAGE here, by design). Layers 2/3 only help when a
 * readable copy/path exists; otherwise the user must share the file to
 * Solina, save it to Downloads/Gallery, or pick it via the system picker.
 *
 * Call [resolve] off the main thread: it opens file descriptors and queries
 * MediaStore.
 */
object ExternalUriResolver {

    enum class MediaKind { VIDEO, AUDIO }

    enum class Source { ORIGINAL, MEDIA_STORE, FILE_PATH }

    data class Resolved(
        val uri: Uri,
        val source: Source,
        /** True when nothing readable was found and the original URI is denied. */
        val permissionDenied: Boolean
    )

    fun resolve(context: Context, uri: Uri, kind: MediaKind): Resolved {
        if (uri.scheme != "content" && uri.scheme != "file") {
            // http(s) and friends: nothing to resolve locally.
            return Resolved(uri, Source.ORIGINAL, permissionDenied = false)
        }
        if (isReadable(context, uri)) {
            return Resolved(uri, Source.ORIGINAL, permissionDenied = false)
        }

        val displayName = queryDisplayName(context, uri)
            ?: displayNameFromUriString(uri.toString())
        val size = querySize(context, uri)

        if (!displayName.isNullOrBlank()) {
            findInMediaStore(context, displayName, size, kind)?.let { found ->
                Timber.tag("ExternalUriResolver")
                    .d("Resolved denied URI via MediaStore copy: %s", displayName)
                return Resolved(found, Source.MEDIA_STORE, permissionDenied = false)
            }
        }

        val externalRoot = runCatching {
            Environment.getExternalStorageDirectory()?.absolutePath
        }.getOrNull() ?: "/storage/emulated/0"
        for (candidate in deriveFileCandidates(uri.toString(), externalRoot)) {
            val file = File(candidate)
            if (file.isFile && file.canRead()) {
                Timber.tag("ExternalUriResolver")
                    .d("Resolved denied URI via readable file path")
                return Resolved(Uri.fromFile(file), Source.FILE_PATH, permissionDenied = false)
            }
        }

        Timber.tag("ExternalUriResolver")
            .w("External URI is not readable and no readable copy was found")
        return Resolved(uri, Source.ORIGINAL, permissionDenied = true)
    }

    fun isReadable(context: Context, uri: Uri): Boolean = when (uri.scheme) {
        "content" -> runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        "file" -> uri.path?.let { File(it).canRead() } ?: false
        else -> true
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    private fun querySize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.SIZE),
            null, null, null
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                cursor.getLong(index).takeIf { it > 0L }
            } else null
        }
    }.getOrNull()

    private fun findInMediaStore(
        context: Context,
        displayName: String,
        size: Long?,
        kind: MediaKind
    ): Uri? {
        val collection = when (kind) {
            MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            MediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val candidates = runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIndex)
                        val rowSize = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            cursor.getLong(sizeIndex)
                        } else null
                        add(ContentUris.withAppendedId(collection, id) to rowSize)
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())

        // Prefer an exact size match when the sender exposed a size; then any
        // readable row with the same name. Never hand back an unreadable URI.
        val ordered = if (size != null) {
            candidates.sortedByDescending { it.second == size }
        } else candidates
        return ordered.firstOrNull { isReadable(context, it.first) }?.first
    }

    // ---- Pure helpers (unit-tested) ----

    /** Last path segment of a URI string, URL-decoded; null when absent. */
    fun displayNameFromUriString(uriString: String): String? {
        val withoutQuery = uriString.substringBefore('?').substringBefore('#')
        // Strip scheme + authority so content://host/ has no display name.
        val path = withoutQuery.substringAfter("://", withoutQuery)
            .substringAfter('/', "")
        val last = path.trimEnd('/').substringAfterLast('/', "")
        if (last.isBlank()) return null
        return runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
            .takeIf { it.isNotBlank() }
    }

    /**
     * Filesystem candidates for FileProvider-style content URIs.
     *
     * Examples (externalRoot = /storage/emulated/0):
     *  - content://org.telegram.plus.provider/media/Android/data/org.telegram.plus/files/x.mkv
     *      -> /storage/emulated/0/Android/data/org.telegram.plus/files/x.mkv
     *  - content://host/external_files/Download/x.mp4 -> /storage/emulated/0/Download/x.mp4
     *  - content://host/root/storage/emulated/0/Movies/x.mp4 -> /storage/emulated/0/Movies/x.mp4
     *  - content://host/Android/media/app/x.mp4 -> /storage/emulated/0/Android/media/app/x.mp4
     */
    fun deriveFileCandidates(uriString: String, externalRoot: String): List<String> {
        val withoutQuery = uriString.substringBefore('?').substringBefore('#')
        val afterScheme = withoutQuery.substringAfter("://", "")
        if (afterScheme.isEmpty()) return emptyList()
        val rawPath = afterScheme.substringAfter('/', "")
        if (rawPath.isEmpty()) return emptyList()
        val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }
            .getOrDefault(rawPath)
        val segments = decoded.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == ".." }) return emptyList()

        val root = externalRoot.trimEnd('/')
        val candidates = linkedSetOf<String>()

        // Absolute path embedded in the URI (…/storage/emulated/0/… or …/sdcard/…).
        val storageIndex = segments.indexOf("storage")
        if (storageIndex >= 0) {
            candidates += "/" + segments.drop(storageIndex).joinToString("/")
        }
        val sdcardIndex = segments.indexOf("sdcard")
        if (sdcardIndex >= 0) {
            candidates += root + "/" + segments.drop(sdcardIndex + 1).joinToString("/")
        }

        when (segments.first()) {
            // Common FileProvider root names mapped onto external storage.
            "media", "external_files", "external" -> {
                if (segments.size > 1) {
                    candidates += root + "/" + segments.drop(1).joinToString("/")
                }
            }
            "root" -> {
                if (segments.size > 1) {
                    candidates += "/" + segments.drop(1).joinToString("/")
                }
            }
            // Relative path that already starts at a well-known external folder.
            "Android", "Download", "Downloads", "Movies", "Music", "DCIM", "Pictures" -> {
                candidates += root + "/" + segments.joinToString("/")
            }
        }
        return candidates.filter { it.isNotBlank() && !it.endsWith("/") }
    }

    /** True when [error] (or any cause) is a URI permission denial. */
    fun isPermissionDeniedError(error: Throwable?): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is SecurityException) return true
            if (isPermissionDeniedMessage(current.message)) return true
            current = current.cause
        }
        return false
    }

    /** True when a raw player error message describes a permission denial. */
    fun isPermissionDeniedMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase()
        return "permission denial" in lower ||
            "permission denied" in lower ||
            "requires the provider be exported" in lower ||
            "granturipermission" in lower ||
            "securityexception" in lower
    }
}
