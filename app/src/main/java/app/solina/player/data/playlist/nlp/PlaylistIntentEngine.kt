package app.solina.player.data.playlist.nlp

import app.solina.player.data.DailyMixManager.SongEngagementStats
import app.solina.player.data.rust.CoreEngines

/**
 * A song's measured acoustic "vibe vector", decoupled from any DB/Android type so the pure
 * `nlp` package stays dependency-free. Optional: this app performs no on-device audio
 * analysis, so callers typically pass no vibes and the engine falls back to genre-derived
 * energy. Only songs with a *complete* vector (no null feature) should get an entry.
 */
data class SongVibe(
    val energy: Float,
    val brightness: Float,
    val dynamics: Float,
    val percussiveness: Float,
)

/**
 * The heart of the offline playlist curator: turns a free-text query into a ranked list of
 * song ids using a rule-based slot filler ([parse]) plus TF‑IDF-weighted scoring ([generate]).
 * Implemented in Rust (`mix.rs`) as batched stateless ops; this object is the typed facade.
 *
 * Design goals:
 *  - **Graceful degradation**: measured BPM and vibe inputs are optional; without them the
 *    engine scores on genre-derived energy and text/behavioral signals alone. On native
 *    failure the result is empty/no-mix, never a crash and never a wrong playlist.
 *  - **Semantic reach without an LLM**: mood/intent is matched via stemmed synonyms and
 *    multi-word phrases ([MoodProfile]), so "tunes to lift weights to" triggers the workout
 *    profile even though the words "workout"/"gym" never appear.
 *  - **Accent/inflection tolerance**: both sides go through normalize + stemming,
 *    so "melancólico" == "melancolico" and "relajantes" ~ "relajante".
 *  - **Rarity-aware weighting**: text matches are scaled by [LibraryIndex.termWeight] so a
 *    rare artist name outranks a common word like "love" in a title.
 *  - **Personalized sequencing**: explicit constraints stay hard; [OfflineMixRanker] adds
 *    listening affinity, playlist relationships, discovery, freshness and diversity.
 *  - **Seeded parity**: [generate]/[shortlist] take a [Long] seed and reproduce
 *    kotlin.random.Random (XorWow) exactly in Rust, so a seed means the same mix.
 */
object PlaylistIntentEngine {

    data class ParsedQuery(
        val normalizedQuery: String,
        val contentStems: Set<String>,
        /** Per-term rarity weight in (0, 1], resolved from the library at parse time. */
        val termWeights: Map<String, Double>,
        val yearRange: IntRange?,
        val matchedGenreStems: Set<String>,
        val moods: Set<MoodProfile>,
        /** Explicit tempo target from the UI's BPM slider, when present in the prompt. */
        val targetBpm: Float? = null,
        /** Per-mood trigger confidence in `[0, 1]`; see [MoodProfile.matchStrength]. */
        val moodStrengths: Map<MoodProfile, Double> = emptyMap(),
        /** Stems from negated scopes, assigned to exclusions rather than positive rewards. */
        val negatedStems: Set<String> = emptySet(),
        /** Negated free text after resolved artist/genre spans have been assigned typed slots. */
        val lexicalNegatedStems: Set<String> = negatedStems,
        /** When the user asked for songs *like* an artist: that artist's normalized name. */
        val similarToArtist: String? = null,
        /** Genre stems shared across [similarToArtist]'s catalog, for the similarity bonus. */
        val similarSeedGenreStems: Set<String> = emptySet(),
        /** Genre super-families the user explicitly named ("rock", "phonk"); drives family reward
         *  and cross-family exclusion. Empty for mood/free-text-only queries. */
        val queryGenreFamilies: Set<GenreFamily> = emptySet(),
        /** Exact local artist identities, as alternatives within a required artist slot. */
        val requiredArtists: Set<String> = emptySet(),
        val excludedArtists: Set<String> = emptySet(),
        /** Concrete genre alternatives, evaluated using genre metadata alone. */
        val requiredGenres: Set<GenreTaxonomy.Entry> = emptySet(),
        val excludedGenres: Set<GenreTaxonomy.Entry> = emptySet(),
        val requiredGenreTags: Set<String> = emptySet(),
        val excludedYearRanges: List<IntRange> = emptyList(),
        val strictSelection: Boolean = false,
        val requiredTextStems: Set<String> = emptySet(),
        /** Genre-derived mood associations are preferences; explicit mood words are requirements. */
        val requiredMoods: Set<MoodProfile> = moods,
        /** Natural-language BPM is measured tempo; the UI directive is an energy control. */
        val requiresMeasuredBpm: Boolean = false,
    ) {
        val hasSelectionSignal: Boolean
            get() = contentStems.isNotEmpty() || yearRange != null

        /** True when the query expresses a tempo/energy preference, explicit or via mood. */
        val hasEnergySignal: Boolean
            get() = targetBpm != null || moods.any { it.kind == MoodKind.GENRE }

        /** The tempo the query is aiming for: explicit slider first, then mood implication. */
        val effectiveTargetBpm: Float?
            get() = targetBpm ?: moods.mapNotNull { it.preferredBpm }.let { prefs ->
                if (prefs.isEmpty()) null else prefs.sum() / prefs.size
            }
    }

    /**
     * Extracts decade, genre, mood, tempo and free-text slots from [query]. Pure and side-effect
     * free. [conceptTable] generalizes the curated vocabulary to words nobody listed; the default
     * empty table reproduces the hand-written behavior exactly. On native failure this returns
     * an empty parse (no selection signal), which generates no mix.
     */
    fun parse(
        query: String,
        index: LibraryIndex,
        conceptTable: ConceptTable = ConceptTable.EMPTY,
    ): ParsedQuery = CoreEngines.mixParse(
        query, index.rawSongs, index.artistGenres, conceptTable,
    ) ?: ParsedQuery(
        normalizedQuery = "", contentStems = emptySet(), termWeights = emptyMap(),
        yearRange = null, matchedGenreStems = emptySet(), moods = emptySet(),
    )

    /**
     * Generates a mix for [query]: eligibility, scoring and ranking in one batched
     * Rust op. [seed] drives target-size choice and ranker jitter with
     * kotlin.random.Random parity; the same seed over the same library and
     * engagements reproduces the same mix.
     */
    fun generate(
        query: String,
        minLength: Int,
        maxLength: Int,
        index: LibraryIndex,
        engagements: Map<String, SongEngagementStats>,
        seed: Long = System.nanoTime(),
        bpmBySongId: Map<String, Float> = emptyMap(),
        vibeBySongId: Map<String, SongVibe> = emptyMap(),
        context: MixContext = MixContext(),
        weights: MixWeights = MixWeights(),
        concepts: ConceptTable = ConceptTable.EMPTY,
    ): List<String> = CoreEngines.mixGenerate(
        query = query,
        minLength = minLength,
        maxLength = maxLength,
        seed = seed,
        songs = index.rawSongs,
        artistGenres = index.artistGenres,
        concepts = concepts,
        engagements = engagements,
        bpm = bpmBySongId,
        vibes = vibeBySongId,
        context = context,
        weights = weights,
    ).orEmpty()

    /** Scored eligible candidates plus the effective context, before ranking. */
    class Shortlist(
        val candidates: List<OfflineMixRanker.Candidate>,
        val context: MixContext,
        val targetSize: Int,
        /** RNG state after shortlisting; pass to [OfflineMixRanker.rank] to
         *  continue the exact stream [generate] would have used. */
        val rngState: IntArray,
    )

    fun shortlist(
        query: String,
        minLength: Int,
        maxLength: Int,
        index: LibraryIndex,
        engagements: Map<String, SongEngagementStats>,
        seed: Long = System.nanoTime(),
        bpmBySongId: Map<String, Float> = emptyMap(),
        vibeBySongId: Map<String, SongVibe> = emptyMap(),
        context: MixContext = MixContext(),
        weights: MixWeights = MixWeights(),
        concepts: ConceptTable = ConceptTable.EMPTY,
    ): Shortlist? {
        if (index.songs.isEmpty()) return null
        val data = CoreEngines.mixShortlist(
            query = query,
            minLength = minLength,
            maxLength = maxLength,
            seed = seed,
            songs = index.rawSongs,
            artistGenres = index.artistGenres,
            concepts = concepts,
            engagements = engagements,
            bpm = bpmBySongId,
            vibes = vibeBySongId,
            context = context,
            weights = weights,
        ) ?: return null
        val indexedById = index.songs.associateBy { it.song.id }
        return Shortlist(
            candidates = data.candidates.mapNotNull { (id, relevance) ->
                indexedById[id]?.let { OfflineMixRanker.Candidate(it, relevance) }
            },
            context = context.copy(seedIds = data.seedIds.toSet()),
            targetSize = data.targetSize,
            rngState = data.rngState,
        )
    }
}
