package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * Text utilities shared by the offline NLP engine, implemented in Rust
 * (`mix.rs`) so query terms and library terms go through the exact same
 * normalize + stem pipeline on both sides ("melancólico" == "melancolico",
 * "relajantes" ~ "relajante"). The stemmer is intentionally conservative —
 * it only strips endings that are overwhelmingly inflectional in English
 * and Spanish, to avoid collapsing unrelated words.
 *
 * On native failure these return the input unchanged / empty, never crash:
 * matching degrades to no-mix instead of wrong results.
 */
object NlpText {

    /**
     * Lowercases and folds diacritics so accented and unaccented spellings
     * compare equal (NFD decomposition, combining marks dropped: `Ñ` -> `n`).
     */
    fun normalize(text: String): String =
        CoreEngines.mixNormalize(listOf(text))?.firstOrNull() ?: text

    /** Splits on runs of non-letter/non-digit/non-'#' and drops 1-char tokens. */
    fun tokenize(text: String): List<String> =
        CoreEngines.mixTokenize(text).orEmpty()

    fun stemTokens(text: String): List<String> =
        CoreEngines.mixStemTokens(text).orEmpty()

    /** Conservative EN/ES stem of an already-normalized token. */
    fun stem(token: String): String =
        CoreEngines.mixStemBatch(listOf(token))?.firstOrNull() ?: token

    const val MIN_STEM_LENGTH = 4
}
