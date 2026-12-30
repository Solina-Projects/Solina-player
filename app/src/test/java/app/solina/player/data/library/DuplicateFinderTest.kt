package app.solina.player.data.library

import app.solina.player.data.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DuplicateFinderTest {

    private fun song(id: String, title: String, artist: String, duration: Long) = Song(
        id = id,
        title = title,
        artist = artist,
        artistId = 0L,
        album = "Album",
        albumId = 0L,
        path = "/music/$id.mp3",
        contentUriString = "content://$id",
        albumArtUriString = null,
        duration = duration,
        mimeType = null,
        bitrate = null,
        sampleRate = null,
    )

    @Test
    fun `no duplicates returns empty`() {
        val songs = listOf(
            song("1", "Alpha", "A", 100_000),
            song("2", "Beta", "B", 100_000),
        )
        assertTrue(DuplicateFinder.findDuplicates(songs).isEmpty())
    }

    @Test
    fun `same title and artist within tolerance are grouped ignoring case and whitespace`() {
        val songs = listOf(
            song("1", "Bohemian Rhapsody", "Queen", 354_000),
            song("2", "bohemian  rhapsody", "queen", 355_000),
            song("3", "Something Else", "Queen", 200_000),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(1, groups.size)
        assertEquals(setOf("1", "2"), groups.first().songs.map { it.id }.toSet())
    }

    @Test
    fun `same name but durations beyond tolerance are not merged`() {
        val songs = listOf(
            song("studio", "Live Wire", "AC/DC", 300_000),
            song("live", "Live Wire", "AC/DC", 360_000),
        )
        assertTrue(DuplicateFinder.findDuplicates(songs).isEmpty())
    }

    @Test
    fun `groups are ordered by size descending`() {
        val songs = listOf(
            song("a1", "Pair", "X", 100_000),
            song("a2", "Pair", "X", 100_000),
            song("b1", "Trio", "Y", 200_000),
            song("b2", "Trio", "Y", 200_000),
            song("b3", "Trio", "Y", 201_000),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(2, groups.size)
        assertEquals(3, groups[0].songs.size)
        assertEquals(2, groups[1].songs.size)
    }

    @Test
    fun `clusters anchor on the first duration, not the previous song`() {
        // 0, 2500, 5000, 5500 with tolerance 3000: [0, 2500] and
        // [5000, 5500], even though 5000 is within tolerance of 2500.
        val songs = listOf(
            song("1", "T", "A", 5_000),
            song("2", "T", "A", 0),
            song("3", "T", "A", 2_500),
            song("4", "T", "A", 5_500),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(2, groups.size)
        assertEquals(listOf("2", "3"), groups[0].songs.map { it.id })
        assertEquals(listOf("1", "4"), groups[1].songs.map { it.id })
    }

    @Test
    fun `equal sized groups order by head title then encounter order`() {
        val songs = listOf(
            song("b1", "beta", "X", 0),
            song("b2", "Beta", "X", 0),
            song("a1", "Alpha", "Y", 0),
            song("a2", "alpha", "Y", 0),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(listOf("Alpha", "beta"), groups.map { it.title })
    }

    @Test
    fun `non-breaking space inside a title is not collapsed whitespace`() {
        // Java regex \s is ASCII-only, so the NBSP title does not match
        // the plain-space one; at the edges, trim removes it.
        val songs = listOf(
            song("1", "A\u00A0B", "Q", 0),
            song("2", "A B", "Q", 0),
            song("3", "\u00A0Song\u00A0", "Q", 0),
            song("4", "song", "q", 0),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(1, groups.size)
        assertEquals(setOf("3", "4"), groups.first().songs.map { it.id }.toSet())
    }

    @Test
    fun `lowercase is invariant, not Turkish`() {
        val songs = listOf(
            song("1", "I", "Q", 0),
            song("2", "i", "q", 0),
            song("3", "I", "R", 0),
            song("4", "\u0131", "r", 0),
        )
        val groups = DuplicateFinder.findDuplicates(songs)
        assertEquals(1, groups.size)
        assertEquals(setOf("1", "2"), groups.first().songs.map { it.id }.toSet())
    }
}
