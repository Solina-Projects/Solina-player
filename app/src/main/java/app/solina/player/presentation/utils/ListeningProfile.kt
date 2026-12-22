package app.solina.player.presentation.utils

import app.solina.player.data.model.Song
import app.solina.player.data.stats.PlaybackStatsRepository.PlaybackHistoryEntry
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

internal enum class MixStyle {
    PERSONAL, DISCOVER, FAVORITES, SHUFFLE;

    companion object {
        fun resolve(saved: String, privateMode: Boolean): MixStyle =
            if (privateMode) SHUFFLE else entries.firstOrNull { it.name == saved } ?: PERSONAL
    }
}

internal data class ListeningProfile(
    val history: List<String> = emptyList(),
    val aroundNow: Map<String, Int> = emptyMap()
) {
    companion object {
        fun build(events: List<PlaybackHistoryEntry>, hour: Int, zone: ZoneId): ListeningProfile {
            val ordered = events.sortedByDescending { it.timestamp }
            val weights = mutableMapOf<String, Int>()
            for (event in ordered.take(500)) {
                if (event.timestamp <= 0) continue
                val delta = abs(Instant.ofEpochMilli(event.timestamp).atZone(zone).hour - hour)
                if (delta <= 1 || delta == 23) {
                    weights[event.songId] = ((weights[event.songId] ?: 0) + 1).coerceAtMost(3)
                }
            }
            return ListeningProfile(ordered.map { it.songId }, weights)
        }
    }

    /** Preserve the daily shuffle within each score, including on cold start. */
    fun order(songs: List<Song>, style: MixStyle): List<Song> = when (style) {
        MixStyle.SHUFFLE -> songs
        MixStyle.FAVORITES -> songs.filter { it.isFavorite }
        MixStyle.DISCOVER -> {
            val heard = history.toHashSet()
            songs.filterNot { it.id in heard }
        }
        MixStyle.PERSONAL -> HomeLibrary.rank(songs, history, aroundNow)
    }
}
