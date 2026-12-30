package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * What a single query word implies about the taxonomy the scorer already speaks: which
 * [GenreFamily] super-families it points at, and which [MoodProfile]s it evokes. Weights are
 * `0..1` confidences, sparse — a word only carries the entries it actually implies.
 */
data class ConceptWeights(
    val families: Map<GenreFamily, Double> = emptyMap(),
    val moods: Map<MoodProfile, Double> = emptyMap(),
) {
    val isEmpty: Boolean get() = families.isEmpty() && moods.isEmpty()
}

/**
 * A precomputed lookup that lets the parser understand music vocabulary nobody hand-listed:
 * a table of `word -> (families, moods)` authored offline (see THIRD_PARTY_NOTICES.md) and
 * shipped as a text asset. The curated lists stay authoritative and this table generalizes
 * *past* them. Deliberately **not** a runtime model — the target space is this project's
 * own 12 families and 7 moods, which is a knowledge lookup, not an inference problem.
 *
 * Keyed by **stem**, through the same normalize + stem pipeline as the query and the
 * library. Parsing runs in Rust (`mix.rs`); this class is the holder. [EMPTY] is a working
 * table that knows nothing, which is what every caller gets if the asset is missing or
 * unparseable — the engine degrades to its hand-written behavior rather than failing.
 */
class ConceptTable private constructor(private val byStem: Map<String, ConceptWeights>) {

    val size: Int get() = byStem.size

    /** Parsed entries, serialized into mix ops so Rust sees the same table. */
    internal val entriesSnapshot: Map<String, ConceptWeights> get() = byStem

    /** Weights for an already-normalized, already-stemmed token, or null when unknown. */
    fun lookup(stem: String): ConceptWeights? = byStem[stem]

    /** Convenience for callers holding a raw word (tests, tooling); prefer [lookup] on the hot path. */
    fun lookupWord(word: String): ConceptWeights? =
        CoreEngines.mixStemWord(word)?.let { lookup(it) }

    companion object {
        /** A table that knows nothing. Every lookup misses, so the engine keeps today's behavior. */
        val EMPTY = ConceptTable(emptyMap())

        /**
         * Parses the `concepts.txt` asset format: one concept per line, `#` starting a comment,
         * blank lines ignored.
         *
         * ```
         * heavy|GUITAR:95|WORKOUT:60
         * dreamy|CHILL_AMBIENT:70,GUITAR:25|CHILL:80
         * bailable||HAPPY:85
         * ```
         *
         * Unparseable lines and unrecognized family/mood names are **skipped, not fatal**: the
         * asset outlives the code that reads it, so an enum renamed later must cost us one row,
         * not the whole table. Two words that stem alike (`"heavy"`/`"heavies"`) merge by taking
         * the stronger weight, so the result does not depend on line order. On native failure
         * the result is [EMPTY].
         */
        fun parse(lines: Sequence<String>): ConceptTable {
            val parsed = CoreEngines.mixParseConcepts(lines.toList()) ?: return EMPTY
            return if (parsed.isEmpty()) EMPTY else ConceptTable(parsed)
        }
    }
}
