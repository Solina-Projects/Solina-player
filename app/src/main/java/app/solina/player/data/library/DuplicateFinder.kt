package app.solina.player.data.library

import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines

/**
 * Pure, side-effect-free duplicate-track detection.
 *
 * Two tracks are considered duplicates when their normalized title and artist match
 * AND their durations fall within [DEFAULT_DURATION_TOLERANCE_MS] of each other — so a
 * studio cut and a much longer live version of the same song are kept apart, while the
 * same track imported twice (or in two formats) is grouped.
 *
 * Normalization, grouping, duration clustering and group ordering live
 * in the Rust scan engine (`scan.rs`, op 39); this object only marshals
 * (title, artist, duration) in and index groups back out. Failure
 * semantics: if the native core is unavailable, no duplicates are
 * reported rather than wrong ones.
 */
object DuplicateFinder {

    const val DEFAULT_DURATION_TOLERANCE_MS = 3_000L

    data class DuplicateGroup(
        val title: String,
        val artist: String,
        val songs: List<Song>,
    )

    fun findDuplicates(
        songs: List<Song>,
        durationToleranceMs: Long = DEFAULT_DURATION_TOLERANCE_MS,
    ): List<DuplicateGroup> {
        val groups = CoreEngines.duplicateGroups(
            songs = songs.map { Triple(it.title, it.artist, it.duration) },
            durationToleranceMs = durationToleranceMs
        ) ?: return emptyList()
        return groups.map { indices ->
            val head = songs[indices.first()]
            DuplicateGroup(
                title = head.title,
                artist = head.artist,
                songs = indices.map { songs[it] }
            )
        }
    }
}
