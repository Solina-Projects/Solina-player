package app.solina.player.home

import app.solina.player.data.model.Song
import app.solina.player.data.stats.PlaybackStatsRepository.PlaybackHistoryEntry
import app.solina.player.presentation.utils.ListeningProfile
import app.solina.player.presentation.utils.MixStyle
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ListeningProfileTest {
    private fun song(id: String, artist: String) = Song.emptySong().copy(id = id, artist = artist)
    private val songs = listOf(song("1", "A"), song("2", "B"), song("3", "A").copy(isFavorite = true))

    @Test fun midnightAndRecentPenalty() {
        val event = PlaybackHistoryEntry("1", Instant.parse("2026-01-01T23:15:00Z").toEpochMilli())
        val profile = ListeningProfile.build(List(8) { event }, 0, ZoneOffset.UTC)
        assertEquals(mapOf("1" to 3), profile.aroundNow)
        assertEquals(emptyMap<String, Int>(), ListeningProfile.build(listOf(event), 3, ZoneOffset.UTC).aroundNow)
        assertEquals(listOf("3", "2", "1"), profile.order(songs, MixStyle.PERSONAL).map { it.id })
    }

    @Test fun localHourChangesRankingWithoutFavoriting() {
        val event = PlaybackHistoryEntry("1", Instant.parse("2026-01-01T22:15:00Z").toEpochMilli())
        val profile = ListeningProfile.build(listOf(event), 1, ZoneOffset.ofHours(3))
        val tracks = songs + song("4", "A") + song("5", "C").copy(isFavorite = true)
        assertEquals(listOf("3", "4", "5", "2", "1"), profile.order(tracks, MixStyle.PERSONAL).map { it.id })
    }

    @Test fun explicitModesAndPrivacy() {
        val profile = ListeningProfile(listOf("1", "3"))
        assertEquals(listOf(songs[1]), profile.order(songs, MixStyle.DISCOVER))
        assertEquals(listOf(songs[2]), profile.order(songs, MixStyle.FAVORITES))
        MixStyle.entries.forEach {
            assertEquals(songs, profile.order(songs, MixStyle.resolve(it.name, true)))
        }
        assertEquals(MixStyle.PERSONAL, MixStyle.resolve("unknown", false))
    }
}
