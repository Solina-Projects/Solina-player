package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * Coarse genre similarity groups. Concrete genre requirements use finer aliases; belonging to
 * the same family alone does not make metal, punk and rock interchangeable in a request.
 * Ordinal order is part of the Rust protocol; do not reorder.
 */
enum class GenreFamily {
    GUITAR,        // rock, metal, punk, alternative, grunge, emo, post-rock…
    URBAN,         // hip hop, rap, trap, phonk, drill, grime…
    RNB_SOUL,      // r&b, soul, funk, gospel, motown…
    ELECTRONIC,    // edm, house, techno, dubstep, dnb, hardstyle…
    POP,           // pop, k-pop, synthpop…
    LATIN,         // reggaeton, cumbia, salsa, bachata, banda…
    JAZZ,          // jazz, blues, swing, bossa nova…
    FOLK_COUNTRY,  // folk, country, acoustic, singer-songwriter…
    CLASSICAL,     // classical, orchestral, piano, soundtrack…
    CHILL_AMBIENT, // ambient, lo-fi, downtempo, new age…
    REGGAE,        // reggae, dancehall, dub, ska…
    WORLD,         // afrobeat, flamenco, amapiano… (heterogeneous catch-all)
}

/**
 * The single source of truth for interpreting a free-form genre tag, implemented in Rust
 * (`mix.rs` + `mix_tables.rs`). Music libraries tag genres inconsistently and in several
 * languages ("Rock & Roll", "Alternative", "Electrónica", "Reggaetón", "Lo-Fi Hip Hop"), so
 * both the mood-energy scorer and the explicit-genre query path resolve through here instead
 * of matching raw strings.
 *
 * Two questions are answered:
 *  - **Song side** ([resolve]/[energyOf]/[familyOf]): given a song's normalized genre string,
 *    which canonical family is it and how energetic is it? Matching is longest-specific-first
 *    substring containment, so "alternative rock" → GUITAR via "rock", "lofi hip hop" → CHILL
 *    via "lofi" (which is listed before "hip hop").
 *  - **Query side** ([queryFamilies]): which genre families did the user actually *name* in a
 *    prompt? Only unambiguous genre nouns count here — broad mood adjectives ("chill", "party")
 *    are deliberately excluded so they stay the job of [MoodProfile]'s energy bands, not a
 *    single-family filter (a "chill" request must still allow jazz, acoustic and ambient).
 *
 * On native failure these return null/false/empty: an unknown genre, never a wrong one.
 */
object GenreTaxonomy {

    data class Entry(
        val family: GenreFamily,
        val energy: Double,
        /** Normalized substrings that identify this genre inside a song's genre tag. */
        val songAliases: List<String>,
        /** Genre nouns that fill a required genre slot. Empty = never a genre query trigger
         *  (used for mood tags such as "chill" that [MoodProfile] owns). */
        val queryAliases: List<String> = emptyList(),
    )

    /** The first entry whose any [Entry.songAliases] is a substring of [normalizedGenre], else null. */
    fun resolve(normalizedGenre: String): Entry? =
        if (normalizedGenre.isBlank()) null else CoreEngines.mixGenreResolve(normalizedGenre)

    /** Coarse energy (0..1) from the Rust genre engine only; null when unrecognized or native fails. */
    fun energyOf(normalizedGenre: String): Double? =
        CoreEngines.genreEnergy(normalizedGenre)?.div(100.0)

    /** The super-family of a genre tag, or null when unrecognized (i.e. "no evidence"). */
    fun familyOf(normalizedGenre: String): GenreFamily? = resolve(normalizedGenre)?.family

    /** Concrete genres are eligibility slots; a super-family is only a ranking prior.
     * `heavy` is an energy adjective, so it retains its broad guitar-family interpretation. */
    fun queryGenres(stems: Set<String>, query: String): Set<Entry> =
        CoreEngines.mixQueryGenres(stems, query)?.toSet().orEmpty()

    /** Match genre evidence, including narrow subgenres, without conflating GUITAR siblings.
     * Word/stem boundaries keep rap out of trap and punk out of unrelated substrings. */
    fun matchesGenre(genre: String, requirement: Entry): Boolean =
        CoreEngines.mixMatchesGenre(genre, requirement) ?: false

    /** Shared boundary-aware matching for genre tags and locally resolved entity names. */
    fun containsPhrase(text: String, phrase: String): Boolean =
        CoreEngines.mixContainsPhrase(text, phrase) ?: false

    fun maskPhrase(text: String, phrase: String): String =
        CoreEngines.mixMaskPhrase(text, phrase) ?: text

    /**
     * Which genre families the user explicitly named in a prompt. Single-word aliases are matched
     * (stemmed) against the query's content-word stems; multiword aliases require word boundaries.
     * Returns empty when the prompt names no concrete genre or broad `heavy` cue — the
     * signal that the request is mood/free-text only and genre-family filtering must not kick in.
     */
    fun queryFamilies(queryTokenStems: Set<String>, normalizedQuery: String): Set<GenreFamily> =
        if (queryTokenStems.isEmpty() && normalizedQuery.isBlank()) {
            emptySet()
        } else {
            CoreEngines.mixQueryFamilies(queryTokenStems, normalizedQuery)?.toSet().orEmpty()
        }
}
