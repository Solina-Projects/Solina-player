package app.solina.player.data.playlist.nlp

import app.solina.player.data.rust.CoreEngines

/**
 * What genre an artist is known for, for songs whose own tag says nothing.
 *
 * A mood request is only as good as the per-song evidence behind it, and offline that evidence
 * is the genre tag — which a large share of real files do not carry. Without it a song is
 * invisible to every mood: a "running" request skipped Linkin Park tracks simply because the
 * file had no genre. This table supplies the missing fact from public knowledge instead.
 *
 * Shipped as a text asset derived from Wikidata (CC0; see THIRD_PARTY_NOTICES.md), holding
 * Wikidata's own genre *labels* rather than anything precomputed: [GenreTaxonomy] interprets
 * them here, so the asset never goes stale against the taxonomy.
 *
 * It is the weakest of three sources and is consulted last — a song's own tag, then the tags the
 * user gave the same artist's other songs (see [LibraryIndex.build]), then this. [EMPTY] knows
 * nothing, which is what callers get when the asset is missing; the engine then behaves exactly
 * as it did before the table existed. Parsing runs in Rust (`mix.rs`); this is the holder.
 */
class ArtistGenreTable private constructor(private val byArtist: Map<String, String>) {

    val size: Int get() = byArtist.size

    /** Resolved artist -> genre map, serialized into mix ops. */
    internal val entriesSnapshot: Map<String, String> get() = byArtist

    /**
     * A normalized genre string [GenreTaxonomy] recognizes, for an artist key produced by
     * `NlpText.normalize(name).trim()`, or null when the artist is unknown.
     */
    fun genreFor(artistKey: String): String? = byArtist[artistKey]

    companion object {
        val EMPTY = ArtistGenreTable(emptyMap())

        /**
         * Parses the `artist-genres.txt` asset: one `artist|genre;genre` row per line, with `#`
         * comment lines. Malformed rows and artists none of whose genres the taxonomy recognizes
         * are skipped, never fatal.
         *
         * [wanted] restricts the result to those artist keys. The asset covers tens of thousands
         * of artists and a library holds a few hundred, so callers pass their own artists and
         * the rest is never retained. On native failure the result is [EMPTY].
         */
        fun parse(lines: Sequence<String>, wanted: Set<String>? = null): ArtistGenreTable {
            if (wanted != null && wanted.isEmpty()) return EMPTY
            val parsed = CoreEngines.mixParseArtistGenres(lines.toList(), wanted) ?: return EMPTY
            return if (parsed.isEmpty()) EMPTY else ArtistGenreTable(parsed)
        }

        /**
         * Reduces an artist's unordered genre list to the one label the engine will reason with:
         * the family most labels agree on wins, and within it the label of median energy. When
         * families tie across a wide energy span the answer is null — an eclectic act is better
         * left unknown than dropped into a running mix on a coin toss.
         */
        internal fun representative(genres: List<String>): String? =
            CoreEngines.mixArtistGenreRepresentative(genres)
    }
}
