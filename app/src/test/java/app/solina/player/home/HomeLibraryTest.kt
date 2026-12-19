package app.solina.player.home

import app.solina.player.data.model.Song
import app.solina.player.presentation.utils.HomeLibrary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HomeLibraryTest {
    private fun track(n: Int) = Song.emptySong().copy(id = "$n", albumId = 2L,
        album = "Night", artist = "A", trackNumber = n, title = "Song $n")

    @Test fun pinsAndLinks() {
        assertEquals(listOf("b"), HomeLibrary.toggle(listOf("a", "b"), "a"))
        assertEquals(listOf("a", "b"), HomeLibrary.toggle(listOf("b"), "a"))
        assertEquals(mapOf("new" to "v"), HomeLibrary.pair(mapOf("old" to "v", "new" to "other"), "new", "v"))
    }

    @Test fun albumSkipsHeardTracksInDiscOrder() {
        val songs = listOf(track(3), track(1), track(2))
        assertEquals(listOf(track(2), track(3)), HomeLibrary.remainingAlbum(songs, listOf("1")))
        assertEquals(emptyList<Song>(), HomeLibrary.remainingAlbum(songs, listOf("1", "3", "2")))
    }

    @Test fun preferOlderListensAndAvoidRecentRepeats() {
        val songs = listOf(track(1), track(2), track(3))
        val history = List(64) { "1" } + "3"
        assertEquals(listOf(track(3), track(2)), HomeLibrary.rediscover(songs, history))
        assertEquals(track(1), HomeLibrary.rank(songs, history).last())
    }
}
