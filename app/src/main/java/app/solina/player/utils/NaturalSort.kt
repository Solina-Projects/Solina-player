package app.solina.player.utils

import app.solina.player.data.rust.CoreEngines
import java.util.Locale

/**
 * Builds stable, database-friendly keys for natural library ordering.
 *
 * Key encoding is owned solely by the Rust sort engine ([CoreEngines.sortBatch]);
 * there is no Kotlin fallback. On native failure keys degrade to [UNKNOWN_KEY]
 * and search text to empty, so callers bucket the value last / match nothing
 * instead of crashing. On the success path stored DB sort keys are unchanged
 * (Rust keys are byte-identical to the previous encoding).
 */
object NaturalSort {

    /** Returned for blank and placeholder values; callers also bucket these values last. */
    const val UNKNOWN_KEY = "\uFFFF"

    private val unknownValues = setOf(
        "",
        "<unknown>",
        "unknown",
        "unknown artist",
        "unknown album",
        "unknown title",
        "نامشخص",
        "خوانندهٔ نامشخص",
        "خواننده نامشخص",
        "آلبوم نامشخص"
    )

    fun isUnknown(value: String?): Boolean {
        val normalized = value
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace('\u200C', ' ')
            ?.replace(Regex("\\s+"), " ")
            .orEmpty()
        return normalized in unknownValues
    }

    /**
     * Encodes [value] for ascending natural order. Unknown placeholders receive [UNKNOWN_KEY].
     */
    fun key(value: String?): String =
        CoreEngines.sortBatch(0, listOf(value))?.firstOrNull() ?: UNKNOWN_KEY

    /** Key for an effective album artist, falling back to the track artist when untagged. */
    fun albumArtistKey(albumArtist: String?, artist: String?): String {
        val effective = albumArtist
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !isUnknown(it) }
            ?: artist
        return key(effective)
    }

    /** Folder order is by folder name first, then by the full parent path for equal names. */
    fun folderKey(parentDirectoryPath: String?): String =
        CoreEngines.sortBatch(2, listOf(parentDirectoryPath))?.firstOrNull() ?: UNKNOWN_KEY

    /** File-name order ignores the directory and compares the final path segment naturally. */
    fun fileNameKey(filePath: String?): String =
        CoreEngines.sortBatch(3, listOf(filePath))?.firstOrNull() ?: UNKNOWN_KEY

    /**
     * Human-readable normalized text for search matching. Unlike [key], this keeps the actual
     * letters, while folding case, accents, Arabic/Persian variants, digits, and punctuation.
     */
    fun searchText(value: String?): String =
        CoreEngines.sortBatch(1, listOf(value))?.firstOrNull() ?: ""
}
