package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * Static vocabulary for the offline NLP engine (stopwords, negation cues,
 * similarity phrases, spelled-out decades). The tables live in Rust
 * (`mix_tables.rs`); they are fetched once, normalized, and cached here.
 * On native failure the sets are empty, which degrades matching to
 * no-mix rather than wrong results.
 */
object NlpLexicon {

    /** English + Spanish function words and generic "music request" filler. */
    val stopWords: Set<String> by lazy {
        CoreEngines.mixLexicon(0)?.toSet().orEmpty()
    }

    /** Spelled-out decades ("nineties", "noventa") mapped to the first year. */
    val spelledDecades: Map<String, Int> by lazy {
        CoreEngines.mixSpelledDecades().orEmpty()
    }

    /** The first year of the decade a spelled-out token names, or null. */
    fun spelledDecadeStart(normalizedToken: String): Int? = spelledDecades[normalizedToken]

    /** True if a normalized token is a stopword and should be dropped. */
    fun isStopWord(normalizedToken: String): Boolean = normalizedToken in stopWords

    /** Cues that open a negated list or phrase ("no", "without", "sin", ...). */
    val negationCues: Set<String> by lazy {
        CoreEngines.mixLexicon(1)?.toSet().orEmpty()
    }

    /** True if a normalized token opens a negated scope. */
    fun isNegationCue(normalizedToken: String): Boolean = normalizedToken in negationCues

    /**
     * Multi-word "sounds like" cues, normalized, substring-matched against
     * the normalized query. "like"/"como" are ambiguous single words;
     * callers must additionally require that a seed artist actually
     * resolves before activating similarity mode.
     */
    val similarityPhrases: Set<String> by lazy {
        CoreEngines.mixLexicon(2)?.toSet().orEmpty()
    }
}
