package app.solina.player.data.media

import android.content.Context
import app.solina.player.data.rust.CoreEngines
import android.net.Uri
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Prepares an external subtitle for Media3:
 *  - detects the real text encoding (UTF-8 / UTF-16 BOM / legacy Windows-1256 Persian-Arabic /
 *    Windows-1252) and rewrites the file as UTF-8, because Media3 always assumes UTF-8 and
 *    shows garbled text for the old Windows-1256 .srt files common for Persian subtitles;
 *  - optionally shifts every cue by [delayMs] (SRT / VTT / ASS-SSA) for out-of-sync subtitles.
 *
 * The converted copy lives in the app cache; the original file is never modified.
 * When no conversion is needed the original [Uri] is returned untouched.
 */
object VideoSubtitleNormalizer {

    private const val TAG = "VideoSubtitleNormalizer"
    private const val MAX_BYTES = 3 * 1024 * 1024
    private const val CACHE_DIR = "video_subs"

    private val memo = ConcurrentHashMap<String, Uri>()

    private val WINDOWS_1256: Charset? = runCatching { Charset.forName("windows-1256") }.getOrNull()
    private val WINDOWS_1252: Charset = runCatching { Charset.forName("windows-1252") }
        .getOrDefault(Charsets.ISO_8859_1)

    private val timeRegex = Regex("""(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{2,3})""")
    private val assTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})\.(\d{2})""")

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

        // Rust text engine first (encoding detection + cue shifting);
        // Kotlin decode/shift below remain the fallback.
        val rust = CoreEngines.decodeSubtitle(
            bytes,
            persianLetters = java.util.Locale.getDefault().language == "fa",
            mimeType = mimeType,
            delayMs = delayMs,
        )
        if (rust != null) {
            if (rust.wasUtf8 && delayMs == 0L) return source
            val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
            val out = File(dir, sha1("$source|$delayMs") + extensionFor(mimeType))
            out.writeText(rust.text, Charsets.UTF_8)
            return Uri.fromFile(out)
        }

        val decoded = decode(bytes)
        if (decoded.charsetWasUtf8 && delayMs == 0L) return source

        val text = if (delayMs != 0L) shift(decoded.text, mimeType, delayMs) else decoded.text
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val name = sha1("$source|$delayMs") + extensionFor(mimeType)
        val out = File(dir, name)
        out.writeText(text, Charsets.UTF_8)
        return Uri.fromFile(out)
    }

    internal class Decoded(val text: String, val charsetWasUtf8: Boolean)

    /**
     * [persianLetters]: Windows-1256 only has the Arabic forms of yeh/kaf; for a Persian
     * user convert them to the Persian letters (ی ک) so the text reads and renders correctly.
     */
    internal fun decode(
        bytes: ByteArray,
        persianLetters: Boolean = java.util.Locale.getDefault().language == "fa"
    ): Decoded {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return Decoded(String(bytes, 3, bytes.size - 3, Charsets.UTF_8), charsetWasUtf8 = false)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Decoded(String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE), charsetWasUtf8 = false)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Decoded(String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE), charsetWasUtf8 = false)
        }
        strictUtf8(bytes)?.let { return Decoded(it, charsetWasUtf8 = true) }

        // Not valid UTF-8: legacy 8-bit encoding. Prefer Windows-1256 only when the result
        // really looks Arabic/Persian, otherwise fall back to Windows-1252 (Western Europe).
        val arabic = WINDOWS_1256?.let { String(bytes, it) }
        if (arabic != null && looksArabic(arabic)) {
            val text = if (persianLetters) arabic.replace('\u064A', '\u06CC').replace('\u0643', '\u06A9') else arabic
            return Decoded(text, charsetWasUtf8 = false)
        }
        return Decoded(String(bytes, WINDOWS_1252), charsetWasUtf8 = false)
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun looksArabic(text: String): Boolean {
        var nonAscii = 0
        var arabic = 0
        for (ch in text) {
            if (ch.code > 127) {
                nonAscii++
                if (ch.code in 0x0600..0x06FF) arabic++
            }
        }
        return nonAscii > 0 && arabic * 2 >= nonAscii
    }

    internal fun shift(text: String, mimeType: String, delayMs: Long): String {
        val isAss = mimeType.contains("ssa", ignoreCase = true) || mimeType.contains("ass", ignoreCase = true)
        return text.lineSequence().joinToString("\n") { line ->
            when {
                isAss && line.startsWith("Dialogue:") -> shiftAssLine(line, delayMs)
                !isAss && line.contains("-->") -> timeRegex.replace(line) { m -> shiftTime(m, delayMs) }
                else -> line
            }
        }
    }

    private fun shiftTime(m: MatchResult, delayMs: Long): String {
        val hours = m.groupValues[1].ifEmpty { "0" }.toLong()
        val minutes = m.groupValues[2].toLong()
        val seconds = m.groupValues[3].toLong()
        val fraction = m.groupValues[4]
        val millis = if (fraction.length == 2) fraction.toLong() * 10 else fraction.toLong()
        val hadHours = m.groupValues[1].isNotEmpty()
        val total = max(0L, ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis + delayMs)
        val h = total / 3_600_000
        val mm = (total / 60_000) % 60
        val s = (total / 1000) % 60
        val ms = total % 1000
        val separator = if (m.value.contains(',')) ',' else '.'
        // Keep the original shape: SRT always has hours, VTT may omit them.
        return if (hadHours || h > 0) {
            "%02d:%02d:%02d%c%03d".format(h, mm, s, separator, ms)
        } else {
            "%02d:%02d%c%03d".format(mm, s, separator, ms)
        }
    }

    private fun shiftAssLine(line: String, delayMs: Long): String {
        val parts = line.split(",", limit = 10).toMutableList()
        if (parts.size < 10) return line
        for (i in 1..2) {
            val m = assTimeRegex.matchEntire(parts[i].trim()) ?: continue
            val total = ((m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()) * 60 +
                m.groupValues[3].toLong()) * 1000 + m.groupValues[4].toLong() * 10 + delayMs
            val t = max(0L, total)
            parts[i] = "%d:%02d:%02d.%02d".format(t / 3_600_000, (t / 60_000) % 60, (t / 1000) % 60, (t % 1000) / 10)
        }
        return parts.joinToString(",")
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
