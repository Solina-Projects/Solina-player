package app.solina.player.presentation.library

import app.solina.player.data.model.SortOption
import app.solina.player.data.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SongSortTest {

    @Test
    fun `most and recently played use stats with never played last`() {
        val songs = listOf(song("a", "Alpha"), song("b", "Beta"), song("c", "Gamma"))
        val stats = mapOf(
            "a" to SongSortStats(playCount = 2, lastPlayedTimestamp = 100L),
            "b" to SongSortStats(playCount = 9, lastPlayedTimestamp = 50L)
        )

        assertEquals(
            listOf("b", "a", "c"),
            sortSongsByOption(songs, SortOption.SongMostPlayed, stats).map { it.id }
        )
        assertEquals(
            listOf("a", "b", "c"),
            sortSongsByOption(songs, SortOption.SongRecentlyPlayed, stats).map { it.id }
        )
        // Ascending still keeps never-played last.
        assertEquals(
            listOf("b", "a", "c"),
            sortSongsByOption(songs, SortOption.SongRecentlyPlayedAsc, stats).map { it.id }
        )
    }

    @Test
    fun `year folder file name favorites and size sorts`() {
        val songs = listOf(
            song(
                "a", "Alpha", year = 0, path = "/music/Zeta/10.mp3",
                isFavorite = false, sizeBytes = 0L
            ),
            song(
                "b", "Beta", year = 2001, path = "/music/Alpha/2.mp3",
                isFavorite = true, sizeBytes = 500L
            ),
            song(
                "c", "Gamma", year = 1999, path = "/music/Alpha/10.mp3",
                isFavorite = false, sizeBytes = 900L
            )
        )

        // Unknown year last in both directions.
        assertEquals(
            listOf("b", "c", "a"),
            sortSongsByOption(songs, SortOption.SongYear).map { it.id }
        )
        assertEquals(
            listOf("c", "b", "a"),
            sortSongsByOption(songs, SortOption.SongYearAsc).map { it.id }
        )
        // Folder, then natural file name inside the folder.
        assertEquals(
            listOf("b", "c", "a"),
            sortSongsByOption(songs, SortOption.SongFolder).map { it.id }
        )
        // File name natural: 2 before 10; equal names fall back to folder.
        assertEquals(
            listOf("b", "c", "a"),
            sortSongsByOption(songs, SortOption.SongFileName).map { it.id }
        )
        assertEquals(
            listOf("b", "a", "c"),
            sortSongsByOption(songs, SortOption.SongFavoritesFirst).map { it.id }
        )
        // Unknown size last in both directions.
        assertEquals(
            listOf("c", "b", "a"),
            sortSongsByOption(songs, SortOption.SongFileSize).map { it.id }
        )
        assertEquals(
            listOf("b", "c", "a"),
            sortSongsByOption(songs, SortOption.SongFileSizeAsc).map { it.id }
        )
    }

    @Test
    fun `queue modes map to natural title artist album and shortest duration`() {
        val songs = listOf(
            song("a", "Track 10", artist = "Beta", album = "Zeta", duration = 300L),
            song("b", "Track 2", artist = "<unknown>", album = "<unknown>", duration = 100L),
            song("c", "Alpha", artist = "Alpha", album = "Alpha", duration = 200L)
        )

        assertEquals(
            listOf("c", "b", "a"),
            sortSongsByOption(songs, QueueSortMode.Title.sortOption).map { it.id }
        )
        assertEquals(
            listOf("c", "a", "b"),
            sortSongsByOption(songs, QueueSortMode.Artist.sortOption).map { it.id }
        )
        assertEquals(
            listOf("c", "a", "b"),
            sortSongsByOption(songs, QueueSortMode.Album.sortOption).map { it.id }
        )
        assertEquals(
            listOf("b", "c", "a"),
            sortSongsByOption(songs, QueueSortMode.Duration.sortOption).map { it.id }
        )
    }

    private fun song(
        id: String,
        title: String,
        artist: String = "Artist",
        album: String = "Album",
        year: Int = 0,
        path: String = "/music/$id.mp3",
        isFavorite: Boolean = false,
        sizeBytes: Long = 0L,
        duration: Long = 180_000L
    ) = Song(
        id = id,
        title = title,
        artist = artist,
        artistId = 1L,
        album = album,
        albumId = 1L,
        path = path,
        contentUriString = "content://media/external/audio/media/$id",
        albumArtUriString = null,
        duration = duration,
        year = year,
        isFavorite = isFavorite,
        sizeBytes = sizeBytes,
        mimeType = "audio/mpeg",
        bitrate = 320_000,
        sampleRate = 44_100
    )
}
