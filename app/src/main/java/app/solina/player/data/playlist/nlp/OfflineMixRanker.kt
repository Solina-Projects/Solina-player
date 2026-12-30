package app.solina.player.data.playlist.nlp

import app.solina.player.data.DailyMixManager.SongEngagementStats
import app.solina.player.data.rust.CoreEngines

/** All values are in prompt-score points. Taste cannot override eligibility filters. */
data class MixWeights(
    val favorite: Double = 9.0,
    val familiarity: Double = 5.0,
    val listeningQuality: Double = 8.0,
    val artistTaste: Double = 7.0,
    val genreTaste: Double = 5.0,
    val discovery: Double = 3.0,
    val playlistAffinity: Double = 12.0,
    val seedSimilarity: Double = 35.0,
    val recentlyPlayed: Double = 8.0,
    val recentlyGenerated: Double = 16.0,
    val jitter: Double = 6.0,
    val artistRepeat: Double = 12.0,
    val albumRepeat: Double = 9.0,
    val genreRepeat: Double = 2.0,
    val transition: Double = 5.0,
    val poolSize: Int = 400,
    val maxTracks: Int = 200,
    val recencyHalfLifeHours: Double = 18.0,
    val maxSeeds: Int = 32,
    val minimumSeedSimilarity: Double = 0.10,
    val familiaritySaturationPlays: Double = 20.0,
    val qualityPriorSessions: Double = 3.0,
    val similarity: ContentSimilarityWeights = ContentSimilarityWeights(),
) {
    init {
        require(poolSize in 2..5000 && maxTracks in 1..200 && recencyHalfLifeHours.isFinite() && recencyHalfLifeHours > 0)
        require(maxSeeds in 1..64 && minimumSeedSimilarity in 0.0..1.0)
        require(familiaritySaturationPlays.isFinite() && familiaritySaturationPlays > 0 &&
            qualityPriorSessions.isFinite() && qualityPriorSessions > 0)
        require(listOf(favorite, familiarity, listeningQuality, artistTaste, genreTaste, discovery,
            playlistAffinity, seedSimilarity, recentlyPlayed, recentlyGenerated, jitter,
            artistRepeat, albumRepeat, genreRepeat, transition).all { it.isFinite() && it >= 0 })
    }
}

/** Dimension contributions sum to at most 1 after clamping; missing dimensions add zero. */
data class ContentSimilarityWeights(
    val artist: Double = 0.30, val album: Double = 0.20,
    val genre: Double = 0.35, val genreFamily: Double = 0.22,
    val year: Double = 0.05, val tempo: Double = 0.15, val vibe: Double = 0.15,
    val yearScale: Double = 10.0, val bpmScale: Double = 18.0,
) {
    init {
        require(listOf(artist, album, genre, genreFamily, year, tempo, vibe).all { it.isFinite() && it >= 0 })
        require(yearScale.isFinite() && yearScale > 0 && bpmScale.isFinite() && bpmScale > 0)
    }
}

/** Source-independent IDs. Generated playlists are exposure, never positive taste evidence. */
data class MixContext(
    val seedIds: Set<String> = emptySet(),
    val playlists: List<Set<String>> = emptyList(),
    val recentMixIds: Set<String> = emptySet(),
    val nowMs: Long = System.currentTimeMillis(),
)

/**
 * Bounded content/taste retrieval followed by greedy diversity and transition
 * reranking, implemented in Rust (`mix.rs`) as one batched op. Personalization
 * and sequencing break ties inside fixed ten-point relevance bands; they cannot
 * overcome a stronger evidence band. On native failure the result is empty.
 */
object OfflineMixRanker {
    data class Candidate(val indexed: IndexedSong, val relevance: Double)
    data class Factors(
        val relevance: Double, val taste: Double, val discovery: Double,
        val playlist: Double, val seed: Double, val recency: Double, val freshness: Double,
    ) {
        val total get() = relevance + taste + discovery + playlist + seed - recency - freshness
    }

    /**
     * Ranks [candidates] down to [count] song ids. [seed] seeds the jitter RNG
     * (kotlin.random XorWow parity in Rust); [rngState] instead continues the
     * exact stream a shortlist left off, which is how generate stays one
     * deterministic sequence. [explain], when given, receives per-candidate
     * factors in accepted-candidate order.
     */
    fun rank(
        candidates: List<Candidate>, index: LibraryIndex,
        engagements: Map<String, SongEngagementStats>, count: Int, seed: Long,
        bpm: Map<String, Float> = emptyMap(), vibes: Map<String, SongVibe> = emptyMap(),
        context: MixContext = MixContext(), weights: MixWeights = MixWeights(),
        explain: ((String, Factors) -> Unit)? = null,
        rngState: IntArray? = null,
    ): List<String> {
        if (count <= 0 || candidates.isEmpty()) return emptyList()
        val data = CoreEngines.mixRank(
            songs = index.rawSongs,
            artistGenres = index.artistGenres,
            candidates = candidates.map { it.indexed.song.id to it.relevance },
            engagements = engagements,
            count = count,
            seed = seed,
            rngState = rngState,
            bpm = bpm,
            vibes = vibes,
            context = context,
            weights = weights,
            explain = explain != null,
        ) ?: return emptyList()
        if (explain != null) {
            for ((id, factors) in data.factors) explain(id, factors)
        }
        return data.ids
    }

    internal fun similarity(
        a: IndexedSong, b: IndexedSong, bpm: Map<String, Float>, vibes: Map<String, SongVibe>,
        w: ContentSimilarityWeights = ContentSimilarityWeights(),
    ): Double = CoreEngines.mixSimilarity(a, b, bpm, vibes, w) ?: 0.0
}
