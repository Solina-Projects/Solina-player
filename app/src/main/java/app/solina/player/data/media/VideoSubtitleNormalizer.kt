package app.solina.player.data.media

import android.content.Context
import android.net.Uri
import app.solina.player.data.rust.CoreEngines
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Prepares an external subtitle for Media3 via the Rust text engine, the
 * sole decode/shift path:
 *  - detects the real text encoding (UTF-8 / UTF-16 BOM / legacy Windows-1256 Persian-Arabic /
 *    Windows-1252) and rewrites the file as UTF-8, because Media3 always assumes UTF-8 and
 *    shows garbled text for the old Windows-1256 .srt files common for Persian subtitles;
 *  - optionally shifts every cue by [delayMs] (SRT / VTT / ASS-SSA) for out-of-sync subtitles.
 *
 * The converted copy lives in the app cache; the original file is never modified.
 * When no conversion is needed, or the native engine is unavailable, the
 * original [Uri] is returned untouched.
 */
object VideoSubtitleNormalizer {

    private const val TAG = "VideoSubtitleNormalizer"
    private const val MAX_BYTES = 3 * 1024 * 1024
    private const val CACHE_DIR = "video_subs"

    private val memo = ConcurrentHashMap<String, Uri>()

    fun prepare(context: Context, source: Uri, mimeType: String, delayMs: Long = 0L): Uri {
        val key = "$source|$delayMs"
        memo[key]?.let { cached ->
            if (cached == source || cached.path?.let { File(it).exists() } == true) return cached
        }
        val result = runCatching { convert(context, source, mimeType, delayMs) }
            .onFailure { Timber.tag(TAG).w(it, "Subtitle normalisation failed for %s", source) }
            .getOrDefault(source)
        memo[key] = result
        return result
    }

    private fun convert(context: Context, source: Uri, mimeType: String, delayMs: Long): Uri {
        val bytes = context.contentResolver.openInputStream(source)?.use { input ->
            val buffer = ByteArray(MAX_BYTES + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            if (total > MAX_BYTES) return source
            buffer.copyOf(total)
        } ?: return source

        val rust = CoreEngines.decodeSubtitle(
            bytes,
            persianLetters = Locale.getDefault().language == "fa",
            mimeType = mimeType,
            delayMs = delayMs,
        )
        if (rust == null) {
            Timber.tag(TAG).w("Rust subtitle engine unavailable; using original subtitle")
            return source
        }
        if (rust.wasUtf8 && delayMs == 0L) return source
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val out = File(dir, sha1("$source|$delayMs") + extensionFor(mimeType))
        out.writeText(rust.text, Charsets.UTF_8)
        return Uri.fromFile(out)
    }

    internal class Decoded(val text: String, val charsetWasUtf8: Boolean)

    /**
     * Decodes subtitle [bytes] via the Rust engine. [persianLetters]:
     * Windows-1256 only has the Arabic forms of yeh/kaf; for a Persian user
     * convert them to the Persian letters so the text reads and renders
     * correctly. Native failure yields empty text rather than a Kotlin
     * charset decode.
     */
    internal fun decode(
        bytes: ByteArray,
        persianLetters: Boolean = Locale.getDefault().language == "fa"
    ): Decoded {
        val rust = CoreEngines.decodeSubtitle(
            bytes,
            persianLetters = persianLetters,
            mimeType = "",
            delayMs = 0L,
        )
        if (rust == null) {
            Timber.tag(TAG).w("Rust subtitle engine unavailable; returning empty subtitle text")
            return Decoded(text = "", charsetWasUtf8 = false)
        }
        return Decoded(text = rust.text, charsetWasUtf8 = rust.wasUtf8)
    }

    /**
     * Shifts every cue in [text] by [delayMs] via the Rust engine. Native
     * failure returns [text] unchanged rather than shifting in Kotlin.
     */
    internal fun shift(text: String, mimeType: String, delayMs: Long): String {
        val rust = CoreEngines.decodeSubtitle(
            text.toByteArray(Charsets.UTF_8),
            persianLetters = false,
            mimeType = mimeType,
            delayMs = delayMs,
        )
        if (rust == null) {
            Timber.tag(TAG).w("Rust subtitle engine unavailable; subtitle timing unchanged")
            return text
        }
        return rust.text
    }

    private fun extensionFor(mimeType: String): String = when {
        mimeType.contains("vtt", ignoreCase = true) -> ".vtt"
        mimeType.contains("ssa", ignoreCase = true) || mimeType.contains("ass", ignoreCase = true) -> ".ass"
        else -> ".srt"
    }

    private fun sha1(value: String): String =
        MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
