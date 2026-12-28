package app.solina.player.presentation.library

import app.solina.player.data.model.SortDirection
import app.solina.player.data.model.SortOption
import app.solina.player.data.model.Song
import app.solina.player.utils.NaturalSort
import java.io.File

/** Playback statistics needed by the Most Played / Recently Played in-memory sorts. */
data class SongSortStats(
    val playCount: Int = 0,
    val totalPlayDurationMs: Long = 0L,
    val lastPlayedTimestamp: Long = 0L
)

private enum class SongSortKind {
    Title,
    Artist,
    Album,
    AlbumArtist,
    MostPlayed,
    RecentlyPlayed,
    DateAdded,
    DateModified,
    Duration,
    Year,
    Folder,
    FileName,
    Favorites,
    FileSize,
    DateLiked,
    Genre,
    TrackNumber,
    DiscNumber,
    Bitrate,
    Format
}

private fun SortOption.songSortKind(): SongSortKind {
    val key = methodKey
    return when {
        key.endsWith("album_artist") -> SongSortKind.AlbumArtist
        key.endsWith("most_played") -> SongSortKind.MostPlayed
        key.endsWith("recently_played") -> SongSortKind.RecentlyPlayed
        key.endsWith("date_liked") -> SongSortKind.DateLiked
        key.endsWith("date_added") -> SongSortKind.DateAdded
        key.endsWith("date_modified") -> SongSortKind.DateModified
        key.endsWith("_genre") -> SongSortKind.Genre
        key.endsWith("_track_number") -> SongSortKind.TrackNumber
        key.endsWith("_disc_number") -> SongSortKind.DiscNumber
        key.endsWith("_bitrate") -> SongSortKind.Bitrate
        key.endsWith("_format") -> SongSortKind.Format
        key.endsWith("favorites_first") -> SongSortKind.Favorites
        key.endsWith("file_name") -> SongSortKind.FileName
        key.endsWith("file_size") -> SongSortKind.FileSize
        key.endsWith("_duration") || key == "song_duration" -> SongSortKind.Duration
        key.endsWith("_folder") -> SongSortKind.Folder
        key.endsWith("_year") -> SongSortKind.Year
        key.endsWith("_album") -> SongSortKind.Album
        key.endsWith("_artist") -> SongSortKind.Artist
        else -> SongSortKind.Title
    }
}

private fun Song.parentDirectoryPath(): String =
    File(path).parent.orEmpty()

private fun Song.titleKey(): String = NaturalSort.key(title)
private fun Song.artistKey(): String = NaturalSort.key(artist)
private fun Song.albumKey(): String = NaturalSort.key(album)
private fun Song.albumArtistKey(): String = NaturalSort.albumArtistKey(albumArtist, artist)
private fun Song.genreKey(): String = NaturalSort.key(genre.orEmpty())

/** Codec-ish format key: the MIME subtype, so audio/x-flac groups with audio/flac. */
private fun Song.formatKey(): String {
    val subtype = mimeType.orEmpty().trim().lowercase()
        .substringAfter('/', missingDelimiterValue = mimeType.orEmpty().trim().lowercase())
        .removePrefix("x-")
    return NaturalSort.key(subtype)
}

private fun unknownBucket(key: String): Int =
    if (key == NaturalSort.UNKNOWN_KEY) 1 else 0

private val titleTieBreak: Comparator<Song> =
    compareBy<Song> { it.titleKey() }
        .thenBy { it.artistKey() }
        .thenBy { it.id }

private val albumTrackTail: Comparator<Song> =
    compareBy<Song> { unknownBucket(it.albumKey()) }
        .thenBy { it.albumKey() }
        .thenBy { it.albumId }
        .thenBy { it.discNumber?.takeIf { disc -> disc > 0 } ?: 1 }
        .thenBy { if (it.trackNumber > 0) 0 else 1 }
        .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
        .then(titleTieBreak)

/**
 * Orders songs in memory by any song-like [SortOption] (Songs, Liked, folder songs, genre
 * songs, playlist detail), using the same natural keys and unknown-last rules as the SQL
 * sorts. Only the primary key follows the option's direction; ties always fall back to the
 * same ascending title order, and artist/album sorts keep albums in disc/track order.
 */
fun sortSongsByOption(
    songs: List<Song>,
    option: SortOption,
    statsBySongId: Map<String, SongSortStats> = emptyMap(),
    likedTimestampsBySongId: Map<String, Long> = emptyMap()
): List<Song> {
    if (songs.size < 2) return songs
    val descending = option.direction == SortDirection.Descending

    fun <T : Comparable<T>> primary(selector: (Song) -> T): Comparator<Song> =
        if (descending) compareByDescending(selector) else compareBy(selector)

    val comparator: Comparator<Song> = when (option.songSortKind()) {
        SongSortKind.Title ->
            primary { it.titleKey() }.thenBy { it.artistKey() }.thenBy { it.id }

        SongSortKind.Artist ->
            compareBy<Song> { unknownBucket(it.artistKey()) }
                .then(primary { it.artistKey() })
                .then(albumTrackTail)

        SongSortKind.Album ->
            compareBy<Song> { unknownBucket(it.albumKey()) }
                .then(primary { it.albumKey() })
                .thenBy { it.albumId }
                .thenBy { it.discNumber?.takeIf { disc -> disc > 0 } ?: 1 }
                .thenBy { if (it.trackNumber > 0) 0 else 1 }
                .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                .then(titleTieBreak)

        SongSortKind.AlbumArtist ->
            compareBy<Song> { unknownBucket(it.albumArtistKey()) }
                .then(primary { it.albumArtistKey() })
                .then(albumTrackTail)

        SongSortKind.MostPlayed ->
            primary { statsBySongId[it.id]?.playCount ?: 0 }
                .then(primary { statsBySongId[it.id]?.totalPlayDurationMs ?: 0L })
                .then(titleTieBreak)

        SongSortKind.RecentlyPlayed ->
            compareBy<Song> {
                if ((statsBySongId[it.id]?.lastPlayedTimestamp ?: 0L) <= 0L) 1 else 0
            }.then(primary { statsBySongId[it.id]?.lastPlayedTimestamp ?: 0L })
                .then(titleTieBreak)

        SongSortKind.DateAdded ->
            primary { it.dateAdded }.then(titleTieBreak)

        SongSortKind.DateModified ->
            primary { it.dateModified }.then(titleTieBreak)

        SongSortKind.Duration ->
            primary { it.duration }.then(titleTieBreak)

        SongSortKind.Year ->
            compareBy<Song> { if (it.year <= 0) 1 else 0 }
                .then(primary { it.year })
                .then(titleTieBreak)

        SongSortKind.Folder ->
            compareBy<Song> { unknownBucket(NaturalSort.folderKey(it.parentDirectoryPath())) }
                .then(primary { NaturalSort.folderKey(it.parentDirectoryPath()) })
                .thenBy { NaturalSort.fileNameKey(it.path) }
                .then(titleTieBreak)

        SongSortKind.FileName ->
            compareBy<Song> { unknownBucket(NaturalSort.fileNameKey(it.path)) }
                .then(primary { NaturalSort.fileNameKey(it.path) })
                .thenBy { NaturalSort.folderKey(it.parentDirectoryPath()) }
                .then(titleTieBreak)

        SongSortKind.Favorites ->
            primary { it.isFavorite }.then(titleTieBreak)

        SongSortKind.FileSize ->
            compareBy<Song> { if (it.sizeBytes <= 0L) 1 else 0 }
                .then(primary { it.sizeBytes })
                .then(titleTieBreak)

        SongSortKind.DateLiked ->
            primary { likedTimestampsBySongId[it.id] ?: 0L }.then(titleTieBreak)

        SongSortKind.Genre ->
            compareBy<Song> { unknownBucket(it.genreKey()) }
                .then(primary { it.genreKey() })
                .thenBy { unknownBucket(it.artistKey()) }
                .thenBy { it.artistKey() }
                .then(albumTrackTail)

        SongSortKind.TrackNumber ->
            compareBy<Song> { if (it.trackNumber > 0) 0 else 1 }
                .then(primary { it.trackNumber })
                .then(albumTrackTail)

        SongSortKind.DiscNumber ->
            compareBy<Song> { if ((it.discNumber ?: 0) > 0) 0 else 1 }
                .then(primary { it.discNumber ?: 0 })
                .thenBy { if (it.trackNumber > 0) 0 else 1 }
                .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                .then(albumTrackTail)

        SongSortKind.Bitrate ->
            compareBy<Song> { if ((it.bitrate ?: 0) > 0) 0 else 1 }
                .then(primary { it.bitrate ?: 0 })
                .then(titleTieBreak)

        SongSortKind.Format ->
            compareBy<Song> { unknownBucket(it.formatKey()) }
                .then(primary { it.formatKey() })
                .then(titleTieBreak)
    }
    return songs.sortedWith(comparator)
}

/** Ways the now-playing queue can be reordered from its sort menu. */
enum class QueueSortMode(val sortOption: SortOption) {
    Title(SortOption.SongTitleAZ),
    Artist(SortOption.SongArtist),
    Album(SortOption.SongAlbum),
    // Shortest first, the order a queue is usually scanned in.
    Duration(SortOption.SongDurationAsc)
}
