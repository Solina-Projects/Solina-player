package app.solina.player.video

import app.solina.player.data.media.VideoSubtitleNormalizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.Charset

class VideoSubtitleNormalizerTest {

    // Windows-1256 has no Persian yeh, so the fixture uses the Arabic yeh (U+064A).
    private val persian = "سلام دنيا"

    @Test
    fun `valid utf8 is kept and flagged as utf8`() {
        val decoded = VideoSubtitleNormalizer.decode(persian.toByteArray(Charsets.UTF_8))
        assertEquals(persian, decoded.text)
        assertTrue(decoded.charsetWasUtf8)
    }

    @Test
    fun `legacy windows-1256 persian subtitle is decoded correctly`() {
        val bytes = persian.toByteArray(Charset.forName("windows-1256"))
        val decoded = VideoSubtitleNormalizer.decode(bytes, persianLetters = false)
        assertEquals(persian, decoded.text)
        assertFalse(decoded.charsetWasUtf8)
    }

    @Test
    fun `windows-1256 text gets persian yeh and kaf for persian users`() {
        val arabicForms = "كتاب دنيا"
        val bytes = arabicForms.toByteArray(Charset.forName("windows-1256"))
        val decoded = VideoSubtitleNormalizer.decode(bytes, persianLetters = true)
        assertEquals("کتاب دنیا", decoded.text)
    }

    @Test
    fun `utf8 bom is stripped`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".toByteArray()
        assertEquals("hello", VideoSubtitleNormalizer.decode(bytes).text)
    }

    @Test
    fun `srt cues are shifted forward and clamped at zero when shifted back`() {
        val srt = "1\n00:00:01,000 --> 00:00:02,500\nHello\n"
        val later = VideoSubtitleNormalizer.shift(srt, "application/x-subrip", 1_500L)
        assertTrue(later.contains("00:00:02,500 --> 00:00:04,000"))
        val earlier = VideoSubtitleNormalizer.shift(srt, "application/x-subrip", -5_000L)
        assertTrue(earlier.contains("00:00:00,000 --> 00:00:00,000"))
        assertTrue(earlier.contains("Hello"))
    }

    @Test
    fun `vtt cues without hours keep their short form`() {
        val vtt = "WEBVTT\n\n00:01.000 --> 00:03.000\nHi\n"
        val shifted = VideoSubtitleNormalizer.shift(vtt, "text/vtt", 500L)
        assertTrue(shifted.contains("00:01.500 --> 00:03.500"))
    }

    @Test
    fun `ass dialogue start and end are shifted`() {
        val ass = "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Text, with comma"
        val shifted = VideoSubtitleNormalizer.shift(ass, "text/x-ssa", 2_000L)
        assertEquals("Dialogue: 0,0:00:03.00,0:00:05.00,Default,,0,0,0,,Text, with comma", shifted)
    }
}
