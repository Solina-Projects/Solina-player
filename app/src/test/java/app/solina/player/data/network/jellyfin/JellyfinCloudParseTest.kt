package app.solina.player.data.network.jellyfin

import app.solina.player.data.jellyfin.model.JellyfinSong
import app.solina.player.data.rust.CoreEngines
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Golden-fixture tests for the Rust Jellyfin response parser, run through
 * the JVM bridge against the host-built native library. These replace the
 * old org.json parser tests; the fixtures and expectations are the same,
 * now fed as raw response bodies.
 */
class JellyfinCloudParseTest {

    private fun playlistIds(vararg mediaTypes: String?): List<String> {
        val items = mediaTypes.mapIndexed { index, mediaType ->
            val mediaTypeField =
                if (mediaType != null) ""","MediaType":"$mediaType"""" else ""
            """{"Id":"playlist-$index","Name":"Roadtrip"$mediaTypeField}"""
        }
        val page = CoreEngines.jellyfinPlaylists(
            """{"Items":[${items.joinToString(",")}]}"""
        )
        return page!!.items.map { it.id }
    }

    @Test
    fun `audio playlists are kept`() {
        assertThat(playlistIds("Audio", "audio"))
            .containsExactly("playlist-0", "playlist-1").inOrder()
    }

    @Test
    fun `mixed content playlists on Jellyfin 10 10 and newer are kept`() {
        assertThat(playlistIds(null, "", "Unknown"))
            .containsExactly("playlist-0", "playlist-1", "playlist-2").inOrder()
    }

    @Test
    fun `playlists of another media type are rejected`() {
        assertThat(playlistIds("Video", "Photo", "Book")).isEmpty()
    }

    private fun playlistSongIds(vararg items: Pair<String?, String?>): List<String> {
        val jsonItems = items.mapIndexed { index, (type, mediaType) ->
            val typeField = if (type != null) ""","Type":"$type"""" else ""
            val mediaTypeField =
                if (mediaType != null) ""","MediaType":"$mediaType"""" else ""
            """{"Id":"item-$index","Name":"Track"$typeField$mediaTypeField}"""
        }
        val page = CoreEngines.jellyfinPlaylistSongs(
            """{"Items":[${jsonItems.joinToString(",")}]}"""
        )
        return page!!.items.map { it.id }
    }

    @Test
    fun `tracks are kept as playlist items`() {
        assertThat(
            playlistSongIds("Audio" to "Audio", null to "Audio", "Audio" to null)
        ).containsExactly("item-0", "item-1", "item-2").inOrder()
    }

    @Test
    fun `non-audio children of a mixed playlist are skipped`() {
        assertThat(
            playlistSongIds(
                "Episode" to "Video",
                "Movie" to "Video",
                "Photo" to "Photo",
                null to null
            )
        ).isEmpty()
    }

    private fun parseSong(itemJson: String): JellyfinSong =
        CoreEngines.jellyfinSongs("""{"Items":[$itemJson]}""")!!.items.single()

    @Test
    fun `song maps ParentIndexNumber to the disc and IndexNumber to the track`() {
        val song = parseSong(
            """{"Id":"song-1","Name":"What'd I Miss","Album":"Hamilton","IndexNumber":1,"ParentIndexNumber":2}"""
        )

        assertThat(song.discNumber).isEqualTo(2)
        assertThat(song.trackNumber).isEqualTo(1)
    }

    @Test
    fun `song reports disc zero when ParentIndexNumber is missing`() {
        val song = parseSong(
            """{"Id":"song-1","Name":"Single","IndexNumber":4}"""
        )

        assertThat(song.discNumber).isEqualTo(0)
        assertThat(song.trackNumber).isEqualTo(4)
    }

    private fun songWithGenres(vararg genres: String): JellyfinSong {
        val genreJson = genres.joinToString(",") { "\"$it\"" }
        return parseSong("""{"Id":"item-1","Name":"Track","Genres":[$genreJson]}""")
    }

    @Test
    fun `songs and albums keep every genre Jellyfin lists`() {
        assertEquals("House; Electronic", songWithGenres("House", "Electronic", "house").genre)

        val album = CoreEngines.jellyfinAlbums(
            """{"Items":[{"Id":"item-1","Name":"Track","Genres":["House","Electronic","house"]}]}"""
        )!!.items.single()
        assertEquals("House; Electronic", album.genre)
    }

    @Test
    fun `a single genre is kept as written and no genre stays null`() {
        assertEquals("Rap/Hip-Hop", songWithGenres("Rap/Hip-Hop").genre)
        assertNull(songWithGenres().genre)
    }

    @Test
    fun `invalid bodies are rejected, never an empty success`() {
        for (body in listOf("", "not json", "[]", "\"text\"")) {
            assertNull(CoreEngines.jellyfinSongs(body))
            assertNull(CoreEngines.jellyfinPlaylists(body))
        }
        // A missing Items array stays an empty page.
        val page = CoreEngines.jellyfinSongs("{}")
        assertThat(page!!.items).isEmpty()
        assertThat(page.rawCount).isEqualTo(0)
    }

    @Test
    fun `runtime ticks and bitrate truncate`() {
        val song = parseSong(
            """
            {"Id":"song-1","Name":"Track","RunTimeTicks":1800009999,
             "MediaSources":[{"Bitrate":320999,"Container":"mp3"}]}
            """.trimIndent()
        )

        assertThat(song.duration).isEqualTo(180_000L)
        assertThat(song.bitRate).isEqualTo(320)
        assertThat(song.contentType).isEqualTo("audio/mpeg")
    }
}
