package app.solina.player.data.playlist.nlp

import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines

/**
 * A song with its textual fields pre-normalized and pre-stemmed by the Rust
 * index builder, so the scorer never has to re-tokenize the library. This
 * class is a holder: every field is computed in Rust (`mix.rs`).
 */
class IndexedSong(
    val song: Song,
    val titleStems: Set<String>,
    val artistStems: Set<String>,
    val albumStems: Set<String>,
    val genreStems: Set<String>,
    val normalizedArtist: String,
    val normalizedGenre: String,
    /**
     * A genre borrowed from the song's artist, set by [LibraryIndex.build] only when the song's
     * own tag is missing or unrecognized. Empty otherwise.
     */
    val inferredGenre: String = "",
    /** True when the song's own tag is something [GenreTaxonomy] understands. */
    val hasRecognizedGenre: Boolean = false,
    /**
     * The genre the engine reasons about for eligibility, family and energy: the song's own tag
     * when recognized, else [inferredGenre]. [normalizedGenre] and [genreStems] stay the raw
     * tag, so an exact tag match still outranks an inferred one.
     */
    val evidenceGenre: String = normalizedGenre,
    val genreFamily: GenreFamily? = null,
    val genreEnergy: Double? = null,
    val genreMoods: Set<MoodProfile> = emptySet(),
    val normalizedTitle: String = "",
    val normalizedAlbum: String = "",
    val artistKey: String = "",
    /** Individual credit identities keep collaborations eligible for any explicitly named artist. */
    val artistNames: Set<String> = emptySet(),
    val albumKey: String = "",
    val recordingKey: String = "",
) {
    internal fun matches(fields: CoreEngines.MixIndexedFields): Boolean =
        titleStems == fields.titleStems && artistStems == fields.artistStems &&
            albumStems == fields.albumStems && genreStems == fields.genreStems &&
            normalizedArtist == fields.normalizedArtist &&
            normalizedGenre == fields.normalizedGenre &&
            inferredGenre == fields.inferredGenre &&
            hasRecognizedGenre == fields.hasRecognizedGenre &&
            evidenceGenre == fields.evidenceGenre && genreFamily == fields.genreFamily &&
            genreEnergy == fields.genreEnergy && genreMoods == fields.genreMoods &&
            normalizedTitle == fields.normalizedTitle &&
            normalizedAlbum == fields.normalizedAlbum && artistKey == fields.artistKey &&
            artistNames == fields.artistNames && albumKey == fields.albumKey &&
            recordingKey == fields.recordingKey

    companion object {
        internal fun from(song: Song, fields: CoreEngines.MixIndexedFields) = IndexedSong(
            song = song,
            titleStems = fields.titleStems,
            artistStems = fields.artistStems,
            albumStems = fields.albumStems,
            genreStems = fields.genreStems,
            normalizedArtist = fields.normalizedArtist,
            normalizedGenre = fields.normalizedGenre,
            inferredGenre = fields.inferredGenre,
            hasRecognizedGenre = fields.hasRecognizedGenre,
            evidenceGenre = fields.evidenceGenre,
            genreFamily = fields.genreFamily,
            genreEnergy = fields.genreEnergy,
            genreMoods = fields.genreMoods,
            normalizedTitle = fields.normalizedTitle,
            normalizedAlbum = fields.normalizedAlbum,
            artistKey = fields.artistKey,
            artistNames = fields.artistNames,
            albumKey = fields.albumKey,
            recordingKey = fields.recordingKey,
        )
    }
}

/**
 * An inverted-frequency view of the whole library, built in Rust and held
 * here. The index provides the two things the offline scorer needs to move
 * beyond flat, static weights: [idf] rarity weights and the [knownGenres]
 * present in the library.
 *
 * The holder also keeps the (capped) song list and artist-genre map it was
 * built from: mix ops are stateless, so parse/generate/rank re-serialize
 * them and Rust rebuilds its index inside the same batched call. Libraries
 * larger than [CoreEngines.MIX_MAX_LIBRARY_SONGS] are indexed over their
 * first songs in library order only — the documented cap.
 *
 * On native failure the index is empty: no mix, never a crash.
 */
class LibraryIndex private constructor(
    val signature: Long,
    val songs: List<IndexedSong>,
    val knownGenres: Set<String>,
    val knownGenreStems: Set<String>,
    private val documentFrequency: Map<String, Int>,
    private val documentCount: Int,
    /** Songs as sent to mix ops (capped, library order). */
    internal val rawSongs: List<Song>,
    /** Artist-genre map this index was built with, re-sent to mix ops. */
    internal val artistGenres: Map<String, String>,
) {

    /**
     * Inverse document frequency for a stemmed term: `ln(1 + N / df)`, computed
     * in Rust. Common terms trend toward 0; rare/unseen terms toward the ceiling.
     */
    fun idf(stem: String): Double =
        CoreEngines.mixIdf(documentFrequency[stem], documentCount, termWeight = false) ?: 0.0

    /** Rarity multiplier in `(0, 1]`, i.e. [idf] normalized by its ceiling. */
    fun termWeight(stem: String): Double =
        CoreEngines.mixIdf(documentFrequency[stem], documentCount, termWeight = true) ?: 0.0

    companion object {
        /**
         * O(N) fingerprint of all Song fields. Edits and favorite changes invalidate even when
         * timestamps do not change. Kept in Kotlin: it hashes the full [Song] model, which
         * only Kotlin sees.
         */
        fun signatureOf(songs: List<Song>): Long {
            var hash = 1125899906842597L // large prime seed
            var maxModified = 0L
            for (song in songs) {
                // Include every Song field, including favorite/artist/title edits without timestamps.
                hash = 31 * hash + song.hashCode()
                if (song.dateModified > maxModified) maxModified = song.dateModified
            }
            return hash * 31 + maxModified + songs.size
        }

        /** The primary-artist keys of [songs], as [ArtistGenreTable] is keyed. */
        fun artistKeysOf(songs: List<Song>): Set<String> =
            CoreEngines.mixArtistKeys(songs.map { it.primaryArtist.name })
                ?.toSet().orEmpty()

        /**
         * Builds the immutable index in Rust. Callers should cache the result keyed on
         * [signatureOf]. Songs with no usable genre tag borrow one from their artist: first
         * from the tags on the same artist's other songs in this library, then from
         * [artistGenres]. Unchanged entries from [previous] are reused by identity.
         */
        fun build(
            songs: List<Song>,
            previous: LibraryIndex? = null,
            artistGenres: ArtistGenreTable = ArtistGenreTable.EMPTY,
        ): LibraryIndex {
            val signature = signatureOf(songs)
            val capped = if (songs.size > CoreEngines.MIX_MAX_LIBRARY_SONGS) {
                songs.subList(0, CoreEngines.MIX_MAX_LIBRARY_SONGS)
            } else {
                songs
            }
            val artistGenreMap = artistGenres.entriesSnapshot
            val data = CoreEngines.mixIndexBuild(capped, artistGenreMap)
                ?: return LibraryIndex(
                    signature, emptyList(), emptySet(), emptySet(), emptyMap(), 0,
                    capped, artistGenreMap,
                )
            val songById = capped.distinctBy { it.id }.associateBy { it.id }
            val reusable = previous?.songs?.associateBy { it.song.id }.orEmpty()
            val indexed = data.songs.mapNotNull { fields ->
                val song = songById[fields.id] ?: return@mapNotNull null
                val cached = reusable[fields.id]
                    ?.takeIf { it.song == song && it.matches(fields) }
                cached ?: IndexedSong.from(song, fields)
            }
            return LibraryIndex(
                signature = signature,
                songs = indexed,
                knownGenres = data.knownGenres.toSet(),
                knownGenreStems = data.knownGenreStems,
                documentFrequency = data.documentFrequency,
                documentCount = data.documentCount,
                rawSongs = capped,
                artistGenres = artistGenreMap,
            )
        }
    }
}
