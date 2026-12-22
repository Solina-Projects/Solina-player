package app.solina.player.home

import app.solina.player.data.model.Song
import app.solina.player.presentation.utils.HomeLibrary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import app.solina.player.presentation.utils.PortableQueue

class HomeLibraryTest {
    private fun track(n: Int) = Song.emptySong().copy(id = "$n", albumId = 2L,
        album = "Night", artist = "A", trackNumber = n, title = "Song $n")

    @Test fun portableQueueKeepsOrderAndExcludesPaths() {
        val original = track(1).copy(path = "/secret", contentUriString = "private-url")
        val local = track(1).copy(id = "new")
        val bytes = PortableQueue.encode(listOf(original, track(2), original))
        assertEquals(false, bytes.decodeToString().contains("secret"))
        assertEquals(false, bytes.decodeToString().contains("private-url"))
        assertEquals(listOf(local, local) to 1, PortableQueue.match(bytes.inputStream(), listOf(local)))
    }

    @Test fun shelfFiltersKeepUrisAndBothPairMembers() {
        val wanted = HomeLibrary.shelfIds(
            listOf("VIDEO:content://video/1", "SONG:remote:2", "ALBUM:3", "invalid"),
            mapOf("remote:2" to "content://video/4")
        )
        assertEquals(setOf("content://video/1", "content://video/4"), wanted["VIDEO"])
        assertEquals(setOf("remote:2"), wanted["SONG"])
        assertEquals(setOf("3"), wanted["ALBUM"])
        assertEquals(3, wanted.size)
        assertEquals(true, HomeLibrary.shelfIds(emptyList(), emptyMap()).isEmpty())
    }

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
