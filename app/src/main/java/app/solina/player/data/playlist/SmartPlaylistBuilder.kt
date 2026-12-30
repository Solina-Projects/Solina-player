package app.solina.player.data.playlist

import app.solina.player.data.DailyMixManager
import app.solina.player.data.model.SmartPlaylistRule
import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines

/**
 * Pure, side-effect-free selection logic for rule-based ("smart") playlists,
 * implemented in Rust (`mix.rs`) as part of the batched selection op.
 *
 * Extracted from `PlaylistViewModel` so the boundary behaviour (the 30-day
 * "forgotten" threshold, the `playCount <= 2` "new gem" cutoff, the tie-break
 * ordering) can be unit-tested without a ViewModel, repository, or Android
 * runtime. The ViewModel is responsible only for fetching the inputs.
 * On native failure the result is empty; user playlists are never touched.
 */
object SmartPlaylistBuilder {

    /** Days of inactivity after which a favorite is considered "forgotten". */
    const val FORGOTTEN_FAVORITE_DAYS = 30L

    /** Maximum play count for a song to still qualify as a "new gem". */
    const val NEW_GEM_MAX_PLAY_COUNT = 2

    /**
     * Resolves the ordered list of song IDs for [rule] given the library and engagement data.
     *
     * @param now current epoch millis (injected so tests are deterministic).
     * @param limit requested size; clamped to `1..allSongs.size` in Rust.
     */
    fun buildSongIds(
        rule: SmartPlaylistRule,
        allSongs: List<Song>,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        favoriteIds: Set<String>,
        now: Long,
        limit: Int,
    ): List<String> {
        if (allSongs.isEmpty()) return emptyList()
        return CoreEngines.mixSmartPlaylist(
            ruleOrdinal = rule.ordinal,
            songs = allSongs,
            engagements = engagements,
            favoriteIds = favoriteIds,
            limit = limit,
            now = now,
        ).orEmpty()
    }
}
