package app.solina.player.utils

import app.solina.player.data.rust.CoreEngines
import java.text.Normalizer
import java.util.Locale

/**
 * Builds stable, database-friendly keys for natural library ordering.
 *
 * The encoded key is deliberately plain ASCII so SQLite and Kotlin compare it in exactly the
 * same way. Digit runs sort by numeric value, Latin letters sort A-Z, and Persian/Arabic
 * letters sort by the Persian alphabet rather than by Unicode code point. Leading brackets,
 * quotes, and other symbols are ignored, so "[Intro]" belongs with the I titles instead of in
 * a punctuation block at the top of the library.
 */
object NaturalSort {

    /** Returned for blank and placeholder values; callers also bucket these values last. */
    const val UNKNOWN_KEY = "\uFFFF"

    private const val PERSIAN_ALPHABET = "ابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی"

    private val persianRank: Map<Char, Int> = PERSIAN_ALPHABET
        .mapIndexed { index, char -> char to index }
        .toMap()

    private val foldedChars: Map<Char, Char> = mapOf(
        'آ' to 'ا',
        'أ' to 'ا',
        'إ' to 'ا',
        'ٱ' to 'ا',
        'ؤ' to 'و',
        'ئ' to 'ی',
        'ة' to 'ه',
        'ۀ' to 'ه',
        'ھ' to 'ه',
        'ي' to 'ی',
        'ى' to 'ی',
        'ے' to 'ی',
        'ك' to 'ک',
        'ڪ' to 'ک',
        'ګ' to 'گ',
        'ڬ' to 'گ',
        'ڮ' to 'گ',
        'ڳ' to 'گ',
        'ڱ' to 'گ',
        'ڲ' to 'گ',
        'ں' to 'ن',
        'ڻ' to 'ن',
        'ۂ' to 'ه',
        'ۃ' to 'ه',
        'ۄ' to 'و',
        'ۅ' to 'و',
        'ۆ' to 'و',
        'ۇ' to 'و',
        'ۈ' to 'و',
        'ۉ' to 'و',
        'ۊ' to 'و',
        'ۋ' to 'و',
        'ۍ' to 'ی',
        'ێ' to 'ی',
        'ې' to 'ی',
        'ۑ' to 'ی',
        'ۓ' to 'ی',
        'ڕ' to 'ر',
        'ڑ' to 'ر',
        'ړ' to 'ر',
        'ږ' to 'ژ',
        'ڒ' to 'ز',
        'ڙ' to 'ز',
        'ڗ' to 'ژ',
        'ښ' to 'ش',
        'ڜ' to 'ش',
        'ڝ' to 'ص',
        'ڞ' to 'ص',
        'ڟ' to 'ط',
        'ڠ' to 'ع',
        'ڦ' to 'ق',
        'ڧ' to 'ق',
        'ڨ' to 'ق'
    )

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
    fun key(value: String?): String {
        // Rust sort engine first (byte-identical keys); Kotlin below is fallback.
        CoreEngines.sortBatch(0, listOf(value))?.firstOrNull()?.let { return it }
        if (isUnknown(value)) return UNKNOWN_KEY
        val normalized = normalize(value.orEmpty())
        if (normalized.isBlank()) return UNKNOWN_KEY

        val result = StringBuilder(normalized.length * 3)
        var index = 0
        var pendingSpace = false
        while (index < normalized.length) {
            val char = normalized[index]
            when {
                char.isWhitespace() -> {
                    pendingSpace = result.isNotEmpty()
                    index++
                }
                char in '0'..'9' -> {
                    if (pendingSpace) result.append(' ')
                    pendingSpace = false
                    val start = index
                    while (index < normalized.length && normalized[index] in '0'..'9') {
                        index++
                    }
                    val digits = normalized.substring(start, index).trimStart('0').ifEmpty { "0" }
                    // Length first makes 2 < 10 < 1001 without a fixed padding width.
                    result.append('0')
                    result.append(digits.length.toString().padStart(2, '0'))
                    result.append(digits)
                }
                char in 'a'..'z' -> {
                    if (pendingSpace) result.append(' ')
                    pendingSpace = false
                    result.append('1')
                    result.append(char)
                    index++
                }
                persianRank.containsKey(char) -> {
                    if (pendingSpace) result.append(' ')
                    pendingSpace = false
                    result.append('2')
                    result.append(persianRank.getValue(char).toString().padStart(2, '0'))
                    index++
                }
                char.isLetter() -> {
                    if (pendingSpace) result.append(' ')
                    pendingSpace = false
                    // Other scripts keep a stable code-point order after Latin and Persian.
                    result.append('3')
                    result.append(char.code.toString(16).padStart(6, '0'))
                    index++
                }
                else -> {
                    // Internal punctuation behaves like a word separator. Leading punctuation
                    // never reaches here because normalize() trims it.
                    pendingSpace = result.isNotEmpty()
                    index++
                }
            }
        }
        return result.toString().ifBlank { UNKNOWN_KEY }
    }

    /** Key for an effective album artist, falling back to the track artist when untagged. */
    fun albumArtistKey(albumArtist: String?, artist: String?): String {
        val effective = albumArtist
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !isUnknown(it) }
            ?: artist
        return key(effective)
    }

    /** Folder order is by folder name first, then by the full parent path for equal names. */
    fun folderKey(parentDirectoryPath: String?): String {
        CoreEngines.sortBatch(2, listOf(parentDirectoryPath))?.firstOrNull()?.let { return it }
        val parent = parentDirectoryPath?.trim().orEmpty()
        if (parent.isBlank()) return UNKNOWN_KEY
        val folderName = parent.trimEnd('/', '\\')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { parent }
        return key(folderName) + "\u0001" + key(parent)
    }

    /** File-name order ignores the directory and compares the final path segment naturally. */
    fun fileNameKey(filePath: String?): String {
        CoreEngines.sortBatch(3, listOf(filePath))?.firstOrNull()?.let { return it }
        val path = filePath?.trim().orEmpty()
        if (path.isBlank()) return UNKNOWN_KEY
        val fileName = path.trimEnd('/', '\\')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { path }
        return key(fileName)
    }

    /**
     * Human-readable normalized text for search matching. Unlike [key], this keeps the actual
     * letters, while folding case, accents, Arabic/Persian variants, digits, and punctuation.
     */
    fun searchText(value: String?): String {
        CoreEngines.sortBatch(1, listOf(value))?.firstOrNull()?.let { return it }
        if (value.isNullOrBlank()) return ""
        return normalize(value)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    private fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value, Normalizer.Form.NFD)
        val result = StringBuilder(decomposed.length)
        decomposed.forEach { rawChar ->
            when {
                rawChar == '\u200C' || rawChar == '\u200D' || rawChar == '\u0640' -> {
                    result.append(' ')
                }
                Character.getType(rawChar) == Character.NON_SPACING_MARK.toInt() -> Unit
                rawChar in '۰'..'۹' -> result.append('0' + (rawChar - '۰'))
                rawChar in '٠'..'٩' -> result.append('0' + (rawChar - '٠'))
                else -> {
                    val folded = foldedChars[rawChar] ?: rawChar
                    result.append(folded.lowercaseChar())
                }
            }
        }
        return result.toString()
            .trim { !it.isLetterOrDigit() }
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
