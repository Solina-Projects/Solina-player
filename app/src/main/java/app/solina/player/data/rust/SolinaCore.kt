package app.solina.player.data.rust

import timber.log.Timber
import java.io.ByteArrayOutputStream

/**
 * Bridge to the bounded Rust engines in `rust/solina-core`.
 *
 * The Rust engines are the sole implementation of their operations (no
 * Kotlin fallback duplicates). If the native library is missing
 * (unsupported ABI, stripped build) or an engine rejects its input, calls
 * return null/false and callers surface an empty/error result. Nothing
 * here may crash playback or app startup.
 */
object SolinaCore {

    const val OP_LYRICS = 1
    const val OP_SUBTITLE = 2
    const val OP_M3U_PARSE = 3
    const val OP_M3U_GENERATE = 4
    const val OP_METADATA = 5
    const val OP_SORT_BATCH = 6
    const val OP_SEARCH_RANK = 7
    const val OP_BACKUP_DETECT = 8
    const val OP_SHA256 = 9
    const val OP_MANIFEST_VALIDATE = 10
    const val OP_ZIP_SCAN = 11
    const val OP_MODULE_PAYLOAD_VALIDATE = 12
    const val OP_CROSSFADE_GAINS = 13
    const val OP_WAVEFORM = 14
    const val OP_ROMANIZE = 15
    const val OP_TTML = 16
    const val OP_LYRICS_MATCH = 17
    const val OP_INTENT = 18
    const val OP_GENRE = 19
    const val OP_MODULE_DETAILED = 20
    const val OP_SANITIZE = 21
    const val OP_RESTORE_PLAN = 22
    const val OP_LEGACY_MODULES = 23
    const val OP_MIX_GENERATE = 24
    const val OP_MIX_PARSE = 25
    const val OP_MIX_RANK = 26
    const val OP_MIX_INDEX = 27
    const val OP_MIX_SUGGEST = 28
    const val OP_MIX_SELECT = 29
    const val OP_MIX_UTILITY = 30
    const val OP_STATS_SUMMARY = 31
    const val OP_STATS_RECAP = 32
    const val OP_STATS_YEAR_TOTALS = 33
    const val OP_STATS_SANITIZE = 34
    const val OP_STATS_MATH = 35
    const val OP_NAVIDROME_PARSE = 36
    const val OP_JELLYFIN_PARSE = 37
    const val OP_QUEUE = 38
    const val OP_SCAN = 39
    const val OP_METADATA_WRITE = 40

    /** Must match `audio::STATE_LEN` in the Rust crate. */
    const val AUDIO_STATE_LEN = 512

    val available: Boolean by lazy {
        runCatching { System.loadLibrary("solina_core") }
            .onFailure { Timber.tag("SolinaCore").w(it, "Rust core unavailable; Rust-backed features will report errors") }
            .isSuccess
    }

    @JvmStatic
    private external fun nativeCall(op: Int, input: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeAudio(
        op: Int,
        samples: DoubleArray,
        state: DoubleArray,
        params: DoubleArray,
    ): Boolean

    fun call(op: Int, input: ByteArray): ByteArray? {
        if (!available) return null
        return runCatching { nativeCall(op, input) }
            .onFailure { Timber.tag("SolinaCore").w(it, "Rust op %d failed", op) }
            .getOrNull()
    }

    /**
     * Audio engine call. [state] is the persistent engine state owned by the
     * caller (one per playback chain); [params] follows the layout documented
     * in the Rust JNI layer. Returns false when native is unavailable;
     * the caller passes audio through unprocessed.
     */
    fun audio(op: Int, samples: DoubleArray, state: DoubleArray, params: DoubleArray): Boolean {
        if (!available) return false
        return runCatching { nativeAudio(op, samples, state, params) }
            .onFailure { Timber.tag("SolinaCore").w(it, "Rust audio op %d failed", op) }
            .getOrDefault(false)
    }
}

/** Little-endian length-prefixed writer matching the Rust protocol. */
class CoreWriter {
    private val out = ByteArrayOutputStream()

    fun u8(v: Int): CoreWriter = apply { out.write(v and 0xFF) }
    fun bool(v: Boolean): CoreWriter = u8(if (v) 1 else 0)
    fun i32(v: Int): CoreWriter = apply {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
    }
    fun i64(v: Long): CoreWriter = apply {
        for (shift in 0 until 64 step 8) out.write(((v shr shift) and 0xFF).toInt())
    }
    fun f64(v: Double): CoreWriter = i64(v.toRawBits())
    fun bytes(v: ByteArray): CoreWriter = apply { i32(v.size); out.write(v) }
    fun string(v: String): CoreWriter = bytes(v.toByteArray(Charsets.UTF_8))
    fun optString(v: String?): CoreWriter = if (v == null) bool(false) else bool(true).string(v)
    fun build(): ByteArray = out.toByteArray()
}

/** Reader matching the Rust protocol; throws on malformed input (caught by callers). */
class CoreReader(private val buf: ByteArray) {
    private var pos = 0

    private fun take(n: Int): ByteArray {
        require(n >= 0 && pos + n <= buf.size) { "truncated core payload" }
        val slice = buf.copyOfRange(pos, pos + n)
        pos += n
        return slice
    }

    fun u8(): Int = take(1)[0].toInt() and 0xFF
    fun bool(): Boolean = u8() != 0
    fun i32(): Int {
        val b = take(4)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)
    }
    fun i64(): Long {
        val b = take(8)
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xFF)
        return v
    }
    fun f64(): Double = Double.fromBits(i64())
    fun bytes(): ByteArray = take(i32())
    fun string(): String = String(bytes(), Charsets.UTF_8)
    fun optString(): String? = if (bool()) string() else null
    fun count(cap: Int = 200_000): Int {
        val n = i32()
        require(n in 0..cap) { "core count out of range" }
        return n
    }
}
