package app.solina.player.data.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A local video file found through MediaStore.Video, kept completely separate
 * from [Song] (music). Video and music libraries never mix: they are scanned,
 * counted, listed and played through separate paths.
 *
 * dateAdded / dateModified are MediaStore seconds since epoch (not millis).
 */
@Parcelize
data class VideoItem(
    val id: Long,
    val title: String,
    val durationMs: Long,
    val dateAddedSec: Long,
    val dateModifiedSec: Long,
    val mimeType: String?,
    /** Content URI string, e.g. content://media/external/video/media/42 */
    val contentUriString: String,
    val path: String?,
    val width: Int,
    val height: Int,
    val sizeBytes: Long
) : Parcelable {

    /** File name fallback when the MediaStore title is blank. */
    val displayTitle: String
        get() = title.ifBlank {
            path?.substringAfterLast('/')?.ifBlank { contentUriString } ?: contentUriString
        }

    /** Clean container label for list rows (MKV, MP4, …), never the raw MIME type. */
    val formatLabel: String?
        get() {
            val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            val fromMime = when (mime) {
                "video/x-matroska" -> "MKV"
                "video/mp4" -> "MP4"
                "video/webm" -> "WEBM"
                "video/x-msvideo" -> "AVI"
                "video/quicktime" -> "MOV"
                "video/3gpp" -> "3GP"
                "video/x-flv" -> "FLV"
                "video/mpeg" -> "MPEG"
                "video/mp2t" -> "TS"
                "video/x-ms-wmv" -> "WMV"
                else -> mime?.substringAfter('/')?.removePrefix("x-")
                    ?.takeIf { it.isNotBlank() && it != "*" }?.uppercase()
            }
            if (fromMime != null) return fromMime
            return path?.substringAfterLast('.', "")
                ?.takeIf { it.isNotBlank() && it.length <= 5 }?.uppercase()
        }

    /** True for portrait / vertical video. */
    val isPortrait: Boolean
        get() = height > width && width > 0
}
