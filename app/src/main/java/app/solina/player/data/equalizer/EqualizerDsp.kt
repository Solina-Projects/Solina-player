package app.solina.player.data.equalizer

import app.solina.player.data.rust.SolinaCore
import timber.log.Timber

/**
 * What the software effect chain should do. Units match the UI and stored preferences:
 * band levels in dB (-15..15), strengths 0..1000, loudness gain in millibels (0..1000).
 */
data class AudioEffectsSettings(
    val equalizerEnabled: Boolean = false,
    val bandLevelsDb: List<Int> = List(EqualizerDsp.BAND_COUNT) { 0 },
    val bassBoostEnabled: Boolean = false,
    val bassBoostStrength: Int = 0,
    val virtualizerEnabled: Boolean = false,
    val virtualizerStrength: Int = 0,
    val loudnessEnabled: Boolean = false,
    val loudnessGainMb: Int = 0,
) {
    /** Any effect switched on; playback then has to stay on the PCM path (no offload). */
    val anyEnabled: Boolean
        get() = equalizerEnabled || bassBoostEnabled || virtualizerEnabled || loudnessEnabled
}

/**
 * Software effect chain run on decoded PCM by [EqualizerAudioSink]:
 * 10 peaking bands → bass low-shelf → mid/side widener → headroom + loudness gain → peak limiter.
 *
 * The DSP itself lives solely in the Rust audio engine ([SolinaCore.audio]); this class is
 * only parameter/state plumbing. There is no Kotlin DSP fallback: if the native engine is
 * unavailable or rejects a call, audio passes through unchanged ([isBypassed] reports true
 * so the sink forwards the decoder's buffer bit-exact) instead of crashing or blasting.
 * The same pass-through applies to formats the Rust engine does not cover (more than
 * [MAX_CHANNELS] channels, or a non-positive sample rate).
 *
 * Not thread-safe; owned by one playback thread.
 */
class EqualizerDsp {

    companion object {
        const val BAND_COUNT = 10
        const val MAX_BAND_DB = 15
        const val MAX_BASS_BOOST_DB = 12.0

        /** Channel cap of the Rust engine's fixed-size state. */
        private const val MAX_CHANNELS = 8

        /** Per-call sample cap of the Rust bridge; larger buffers pass through untouched. */
        private const val MAX_PROCESS_SAMPLES = 1_000_000
    }

    private var sampleRate = 0
    private var channelCount = 0
    private var appliedSettings: AudioEffectsSettings? = null

    // Rust audio engine state; null means pass-through (unconfigured, uncovered
    // format, or native failure).
    private var nativeState: DoubleArray? = null
    private var nativeFailed = false
    private var failureLogged = false

    private fun nativeParams(frameCount: Int = 0): DoubleArray {
        val settings = appliedSettings ?: AudioEffectsSettings()
        val params = DoubleArray(21)
        params[0] = sampleRate.toDouble()
        params[1] = channelCount.toDouble()
        params[2] = frameCount.toDouble()
        params[3] = if (settings.equalizerEnabled) 1.0 else 0.0
        for (b in 0 until BAND_COUNT) {
            params[4 + b] = settings.bandLevelsDb.getOrElse(b) { 0 }.toDouble()
        }
        params[14] = if (settings.bassBoostEnabled) 1.0 else 0.0
        params[15] = settings.bassBoostStrength.toDouble()
        params[16] = if (settings.virtualizerEnabled) 1.0 else 0.0
        params[17] = settings.virtualizerStrength.toDouble()
        params[18] = if (settings.loudnessEnabled) 1.0 else 0.0
        params[19] = settings.loudnessGainMb.toDouble()
        return params
    }

    private fun markNativeFailed() {
        nativeState = null
        nativeFailed = true
        if (!failureLogged) {
            failureLogged = true
            Timber.tag("EqualizerDsp")
                .w("Rust audio engine unavailable; effects bypassed, audio passes through")
        }
    }

    /** True when processing would not change the signal. */
    val isBypassed: Boolean
        get() {
            val state = nativeState ?: return true
            // False also covers a native failure here; process() then marks the
            // failure and leaves the samples unchanged, after which this
            // reports true and the sink forwards buffers untouched again.
            return SolinaCore.audio(4, DoubleArray(0), state, nativeParams())
        }

    fun configure(sampleRate: Int, channelCount: Int) {
        if (sampleRate == this.sampleRate && channelCount == this.channelCount) return
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        nativeState = null
        // Uncovered format: pass through without poisoning the engine, so a
        // later covered format can still configure natively.
        if (sampleRate <= 0 || channelCount !in 1..MAX_CHANNELS) return
        if (nativeFailed) return
        val state = DoubleArray(SolinaCore.AUDIO_STATE_LEN)
        if (SolinaCore.audio(0, DoubleArray(0), state, nativeParams())) {
            nativeState = state
        } else {
            markNativeFailed()
        }
    }

    fun update(settings: AudioEffectsSettings) {
        if (settings === appliedSettings) return
        appliedSettings = settings
        // Before configure (or in pass-through) the settings are only stored;
        // configure applies them natively when a covered format arrives.
        val state = nativeState ?: return
        if (!SolinaCore.audio(1, DoubleArray(0), state, nativeParams())) {
            markNativeFailed()
        }
    }

    /** Drops filter history (seek/flush) and jumps straight to the target settings. */
    fun reset() {
        val state = nativeState ?: return
        if (!SolinaCore.audio(3, DoubleArray(0), state, nativeParams())) {
            markNativeFailed()
        }
    }

    /** Processes [frameCount] interleaved frames in place; samples are full scale ±1. */
    fun process(samples: DoubleArray, frameCount: Int) {
        val state = nativeState ?: return
        if (frameCount <= 0) return
        val needed = frameCount.toLong() * channelCount
        // Oversized or short buffers pass through untouched rather than
        // failing the engine for every following buffer.
        if (needed > MAX_PROCESS_SAMPLES || needed > samples.size) return
        if (!SolinaCore.audio(2, samples, state, nativeParams(frameCount))) {
            // The Rust side processes a copy and writes back only on success,
            // so the samples here are still the original signal: pass-through.
            markNativeFailed()
        }
    }
}
