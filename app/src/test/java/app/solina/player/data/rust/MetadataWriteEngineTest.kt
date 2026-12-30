package app.solina.player.data.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

/**
 * Host-side checks of the Rust tag-segment writer through its Kotlin
 * wrapper. The exhaustive fixture matrix lives in the Rust tests
 * (`metadata_write.rs`); these prove the JNI protocol round-trips.
 */
class MetadataWriteEngineTest {

    @BeforeEach
    fun requireNativeCore() {
        assumeTrue(SolinaCore.available, "host libsolina_core not built")
    }

    private fun edit(
        ratingTag: Int = 0,
        ratingValue: Int = 0,
        customFields: List<Pair<String, String?>> = emptyList()
    ) = CoreEngines.TagEdit(
        title = "New Title",
        artist = "Artist",
        album = "Album",
        albumArtist = null,
        composer = "",
        genre = "Rock",
        lyrics = "",
        track = 0,
        disc = null,
        replayGainTrackTag = 2,
        replayGainTrackValue = "-6.54 dB",
        replayGainAlbumTag = 0,
        replayGainAlbumValue = null,
        ratingTag = ratingTag,
        ratingValue = ratingValue,
        customFields = customFields,
        coverTag = 0,
        coverBytes = null,
        coverMimeType = "image/jpeg"
    )

    private fun contains(haystack: ByteArray, needle: String): Boolean {
        val bytes = needle.toByteArray(Charsets.UTF_8)
        return haystack.toList().windowed(bytes.size).any { it == bytes.toList() }
    }

    @Test
    fun `flac segment rewrite round trips through the parser`() {
        val comment = ByteArrayOutputStream().apply {
            val vendor = "vendor".toByteArray()
            write(vendor.size); write(0); write(0); write(0); write(vendor)
            write(1); write(0); write(0); write(0)
            val entry = "TITLE=Old".toByteArray()
            write(entry.size); write(0); write(0); write(0); write(entry)
        }.toByteArray()
        val segment = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray())
            write(0x00); write(0); write(0); write(34); write(ByteArray(34))
            write(0x84)
            write((comment.size shr 16) and 0xFF)
            write((comment.size shr 8) and 0xFF)
            write(comment.size and 0xFF)
            write(comment)
        }.toByteArray()

        val rewritten = CoreEngines.rewriteTagSegment(2, segment, 0, edit())
        assertNotNull(rewritten)
        assertTrue(contains(rewritten!!, "TITLE=New Title"))
        assertTrue(contains(rewritten, "TRACKNUMBER=0"))
        assertTrue(contains(rewritten, "REPLAYGAIN_TRACK_GAIN=-6.54 dB"))
        val fields = CoreEngines.parseTags(rewritten)
        assertEquals("New Title", fields?.title)
        assertEquals("0", fields?.track)
    }

    @Test
    fun `id3 tag is created for a bare mp3 segment`() {
        val rewritten = CoreEngines.rewriteTagSegment(
            1,
            ByteArray(0),
            0,
            edit(ratingTag = 2, ratingValue = 4, customFields = listOf("DATE" to "2024"))
        )
        assertNotNull(rewritten)
        assertEquals("ID3", String(rewritten!!.copyOfRange(0, 3), Charsets.US_ASCII))
        val fields = CoreEngines.parseTags(rewritten)
        assertEquals("New Title", fields?.title)
        assertEquals("2024", fields?.year)
    }

    @Test
    fun `mp4 rating edit is refused to the library writer`() {
        fun atom(type: String, body: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val size = body.size + 8
            out.write((size shr 24) and 0xFF)
            out.write((size shr 16) and 0xFF)
            out.write((size shr 8) and 0xFF)
            out.write(size and 0xFF)
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            return out.toByteArray()
        }
        val moov = atom("moov", atom("mvhd", ByteArray(100)))
        assertNotNull(CoreEngines.rewriteTagSegment(3, moov, 24, edit()))
        assertNull(
            CoreEngines.rewriteTagSegment(3, moov, 24, edit(ratingTag = 2, ratingValue = 3))
        )
    }
}
