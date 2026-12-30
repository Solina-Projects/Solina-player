package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * How a matched [MoodProfile] influences song scoring. Genre-based profiles reward songs
 * whose genre is in the profile's family; behavioral profiles reward songs by listening
 * signal (favorite flag, play count, recency) instead of genre.
 * Ordinal order is part of the Rust protocol; do not reorder.
 */
enum class MoodKind {
    /** Reward songs whose genre falls in the profile's genre families. */
    GENRE,
    /** Reward songs flagged as favorites. */
    FAVORITES,
    /** Reward never-played songs. */
    DISCOVERY,
    /** Reward the most recently added songs. */
    RECENT,
}

/**
 * The offline "mood/intent" lexicon. The vocabulary tables (synonyms, phrases, genre
 * families, energy bands, vibe targets) live in Rust (`mix_tables.rs`) and matching runs
 * there; Kotlin keeps only the fields callers read directly ([kind], [preferredBpm]).
 * Ordinal order is part of the Rust protocol; do not reorder.
 *
 * Matching is two-pronged: single-word synonyms are stemmed and compared against stemmed
 * query tokens; multi-word phrases are normalized and substring-matched against the
 * normalized query, so "lift weights", "feel good" or "most played" survive tokenization.
 * On native failure strength is 0 / no match: no mood, never a wrong one.
 */
enum class MoodProfile(
    val kind: MoodKind,
    /** Implied tempo target (60–180 BPM scale) used when the query has no explicit BPM. */
    val preferredBpm: Float? = null,
    /** Acceptable genre-energy band (0..1) for GENRE-kind profiles; mirrors the Rust table. */
    val minEnergy: Double = 0.0,
    val maxEnergy: Double = 1.0,
) {
    CHILL(MoodKind.GENRE, preferredBpm = 80f, maxEnergy = 0.65),
    WORKOUT(MoodKind.GENRE, preferredBpm = 150f, minEnergy = 0.55),
    SAD(MoodKind.GENRE, preferredBpm = 80f, maxEnergy = 0.65),
    HAPPY(MoodKind.GENRE, preferredBpm = 120f, minEnergy = 0.4),
    FAVORITES(MoodKind.FAVORITES),
    DISCOVERY(MoodKind.DISCOVERY),
    RECENT(MoodKind.RECENT),
    ;

    /** True if either a query token stem or the raw normalized query triggers this profile. */
    fun matches(queryTokenStems: Set<String>, normalizedQuery: String): Boolean =
        matchStrength(queryTokenStems, normalizedQuery) > 0.0

    /**
     * How strongly the query triggered this profile, in `[0, 1]`: a multi-word phrase hit
     * ("lift weights") is unambiguous and alone saturates to 1.0; single-word synonym hits
     * accumulate at 0.5 each toward the same cap.
     */
    fun matchStrength(queryTokenStems: Set<String>, normalizedQuery: String): Double =
        CoreEngines.mixMoodMatchStrength(this, queryTokenStems, normalizedQuery) ?: 0.0

    /** True if [normalizedGenre] belongs to this profile's genre family (bidirectional containment). */
    fun matchesGenre(normalizedGenre: String): Boolean =
        normalizedGenre.isNotEmpty() &&
            (CoreEngines.mixMoodMatchesGenre(this, normalizedGenre) ?: false)
}
