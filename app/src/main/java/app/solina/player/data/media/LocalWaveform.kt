package app.solina.player.data.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import app.solina.player.data.rust.CoreEngines
import java.nio.ByteOrder
import kotlinx.coroutines.*
import timber.log.Timber

/** Decode only on explicit request. Keep peaks, never the full PCM stream. */
internal object LocalWaveform {
    suspend fun peaks(context: Context, uri: Uri): FloatArray = withContext(Dispatchers.IO) {
        require(uri.scheme == "content" || uri.scheme == "file")
        val source = MediaExtractor()
        try {
            source.setDataSource(context, uri, null)
            val index = (0 until source.trackCount).first {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            source.selectTrack(index)
            val format = source.getTrackFormat(index)
            val duration = format.getLong(MediaFormat.KEY_DURATION)
            require(duration in 1L..900_000_000L)
            val decoder = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                val bins = FloatArray(180)
                val started = android.os.SystemClock.elapsedRealtime()
                val info = MediaCodec.BufferInfo()
                var eof = false
                var idle = 0
                var decoded = false
                var nativeFailed = false
                while (idle++ < 500) {
                    ensureActive()
                    check(android.os.SystemClock.elapsedRealtime() - started < 90000L)
                    if (!eof) {
                        val input = decoder.dequeueInputBuffer(5000)
                        if (input >= 0) {
                            val size = source.readSampleData(checkNotNull(decoder.getInputBuffer(input)), 0)
                            eof = size < 0
                            if (eof) decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            else {
                                decoder.queueInputBuffer(input, 0, size, source.sampleTime, 0)
                                source.advance()
                            }
                        }
                    }
                    val output = decoder.dequeueOutputBuffer(info, 5000)
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val pcm = decoder.outputFormat
                        require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                            pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                    }
                    if (output < 0) continue
                    idle = 0
                    if (info.size >= 2) {
                        val samples = checkNotNull(decoder.getOutputBuffer(output)).order(ByteOrder.nativeOrder()).asShortBuffer()
                        val bin = (info.presentationTimeUs.coerceIn(0L, duration) * bins.size / duration).toInt().coerceAtMost(bins.lastIndex)
                        val chunk = FloatArray(samples.remaining()) {
                            samples.get().toInt() / 32768f
                        }
                        // Peaks come solely from the Rust engine; on native
                        // failure the bin stays at its zero value and the UI
                        // draws its minimum-height flat line for it.
                        val rustPeak = CoreEngines.waveformPeaks(chunk, 1)?.firstOrNull()
                        if (rustPeak != null) {
                            bins[bin] = maxOf(bins[bin], rustPeak)
                        } else if (!nativeFailed) {
                            nativeFailed = true
                            Timber.tag("LocalWaveform")
                                .w("Rust waveform engine unavailable; peaks stay zero")
                        }
                        decoded = true
                    }
                    decoder.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                check(decoded && idle < 500)
                bins
            } finally { decoder.release() }
        } finally { source.release() }
    }
}
