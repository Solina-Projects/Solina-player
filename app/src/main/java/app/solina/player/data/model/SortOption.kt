package app.solina.player.data.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import app.solina.player.R

@Immutable
enum class SortDirection {
    Ascending,
    Descending
}

@Immutable
sealed class SortOption(
    val storageKey: String,
    val displayName: String,
    val methodLabel: String = displayName,
    @StringRes val methodLabelRes: Int,
    val methodKey: String = storageKey,
    val direction: SortDirection? = null
) {
    object SongDefaultOrder : SortOption(
        storageKey = "song_default_order",
        displayName = "Default Order",
        methodLabelRes = R.string.sort_method_default_order
    )
    object SongTitleAZ : SortOption(
        storageKey = "song_title_az",
        displayName = "Title (A-Z)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "song_title",
        direction = SortDirection.Ascending
    )
    object SongTitleZA : SortOption(
        storageKey = "song_title_za",
        displayName = "Title (Z-A)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "song_title",
        direction = SortDirection.Descending
    )
    object SongArtist : SortOption(
        storageKey = "song_artist",
        displayName = "Artist",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "song_artist",
        direction = SortDirection.Ascending
    )
    object SongArtistDesc : SortOption(
        storageKey = "song_artist_desc",
        displayName = "Artist (Z-A)",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "song_artist",
        direction = SortDirection.Descending
    )
    object SongAlbum : SortOption(
        storageKey = "song_album",
        displayName = "Album",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "song_album",
        direction = SortDirection.Ascending
    )
    object SongAlbumDesc : SortOption(
        storageKey = "song_album_desc",
        displayName = "Album (Z-A)",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "song_album",
        direction = SortDirection.Descending
    )
    object SongDateAdded : SortOption(
        storageKey = "song_date_added",
        displayName = "Date Added",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "song_date_added",
        direction = SortDirection.Descending
    )
    object SongDateAddedAsc : SortOption(
        storageKey = "song_date_added_asc",
        displayName = "Date Added (Oldest First)",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "song_date_added",
        direction = SortDirection.Ascending
    )
    object SongDateModified : SortOption(
        storageKey = "song_date_modified",
        displayName = "Date Modified",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "song_date_modified",
        direction = SortDirection.Descending
    )
    object SongDateModifiedAsc : SortOption(
        storageKey = "song_date_modified_asc",
        displayName = "Date Modified (Oldest First)",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "song_date_modified",
        direction = SortDirection.Ascending
    )

    // Opt-in methods for the Songs sheet (2026-12-28): offered in the sort sheet's
    // disabled section until the user enables them, so they sit after the kept
    // methods in SONGS and are listed in SONGS_DEFAULT_DISABLED_METHOD_KEYS.
    object SongGenre : SortOption(
        storageKey = "song_genre",
        displayName = "Genre",
        methodLabel = "Genre",
        methodLabelRes = R.string.sort_method_genre,
        methodKey = "song_genre",
        direction = SortDirection.Ascending
    )
    object SongGenreDesc : SortOption(
        storageKey = "song_genre_desc",
        displayName = "Genre (Z-A)",
        methodLabel = "Genre",
        methodLabelRes = R.string.sort_method_genre,
        methodKey = "song_genre",
        direction = SortDirection.Descending
    )
    object SongTrackNumber : SortOption(
        storageKey = "song_track_number",
        displayName = "Track Number",
        methodLabel = "Track Number",
        methodLabelRes = R.string.sort_method_track_number,
        methodKey = "song_track_number",
        direction = SortDirection.Ascending
    )
    object SongTrackNumberDesc : SortOption(
        storageKey = "song_track_number_desc",
        displayName = "Track Number (Highest First)",
        methodLabel = "Track Number",
        methodLabelRes = R.string.sort_method_track_number,
        methodKey = "song_track_number",
        direction = SortDirection.Descending
    )
    object SongDiscNumber : SortOption(
        storageKey = "song_disc_number",
        displayName = "Disc Number",
        methodLabel = "Disc Number",
        methodLabelRes = R.string.sort_method_disc_number,
        methodKey = "song_disc_number",
        direction = SortDirection.Ascending
    )
    object SongDiscNumberDesc : SortOption(
        storageKey = "song_disc_number_desc",
        displayName = "Disc Number (Highest First)",
        methodLabel = "Disc Number",
        methodLabelRes = R.string.sort_method_disc_number,
        methodKey = "song_disc_number",
        direction = SortDirection.Descending
    )
    object SongBitrate : SortOption(
        storageKey = "song_bitrate",
        displayName = "Bitrate (Highest First)",
        methodLabel = "Bitrate",
        methodLabelRes = R.string.sort_method_bitrate,
        methodKey = "song_bitrate",
        direction = SortDirection.Descending
    )
    object SongBitrateAsc : SortOption(
        storageKey = "song_bitrate_asc",
        displayName = "Bitrate (Lowest First)",
        methodLabel = "Bitrate",
        methodLabelRes = R.string.sort_method_bitrate,
        methodKey = "song_bitrate",
        direction = SortDirection.Ascending
    )
    object SongFormat : SortOption(
        storageKey = "song_format",
        displayName = "Format",
        methodLabel = "Format",
        methodLabelRes = R.string.sort_method_format,
        methodKey = "song_format",
        direction = SortDirection.Ascending
    )
    object SongFormatDesc : SortOption(
        storageKey = "song_format_desc",
        displayName = "Format (Z-A)",
        methodLabel = "Format",
        methodLabelRes = R.string.sort_method_format,
        methodKey = "song_format",
        direction = SortDirection.Descending
    )

    object SongDuration : SortOption(
        storageKey = "song_duration",
        displayName = "Duration",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "song_duration",
        direction = SortDirection.Descending
    )
    object SongDurationAsc : SortOption(
        storageKey = "song_duration_asc",
        displayName = "Duration (Shortest First)",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "song_duration",
        direction = SortDirection.Ascending
    )

    object SongAlbumArtist : SortOption(
        storageKey = "song_album_artist",
        displayName = "Album Artist",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "song_album_artist",
        direction = SortDirection.Ascending
    )
    object SongAlbumArtistDesc : SortOption(
        storageKey = "song_album_artist_desc",
        displayName = "Album Artist (Z-A)",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "song_album_artist",
        direction = SortDirection.Descending
    )
    object SongMostPlayed : SortOption(
        storageKey = "song_most_played",
        displayName = "Most Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "song_most_played",
        direction = SortDirection.Descending
    )
    object SongMostPlayedAsc : SortOption(
        storageKey = "song_most_played_asc",
        displayName = "Least Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "song_most_played",
        direction = SortDirection.Ascending
    )
    object SongRecentlyPlayed : SortOption(
        storageKey = "song_recently_played",
        displayName = "Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "song_recently_played",
        direction = SortDirection.Descending
    )
    object SongRecentlyPlayedAsc : SortOption(
        storageKey = "song_recently_played_asc",
        displayName = "Least Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "song_recently_played",
        direction = SortDirection.Ascending
    )
    object SongYear : SortOption(
        storageKey = "song_year",
        displayName = "Year (Newest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "song_year",
        direction = SortDirection.Descending
    )
    object SongYearAsc : SortOption(
        storageKey = "song_year_asc",
        displayName = "Year (Oldest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "song_year",
        direction = SortDirection.Ascending
    )
    object SongFolder : SortOption(
        storageKey = "song_folder",
        displayName = "Folder",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "song_folder",
        direction = SortDirection.Ascending
    )
    object SongFolderDesc : SortOption(
        storageKey = "song_folder_desc",
        displayName = "Folder (Z-A)",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "song_folder",
        direction = SortDirection.Descending
    )
    object SongFileName : SortOption(
        storageKey = "song_file_name",
        displayName = "File Name",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "song_file_name",
        direction = SortDirection.Ascending
    )
    object SongFileNameDesc : SortOption(
        storageKey = "song_file_name_desc",
        displayName = "File Name (Z-A)",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "song_file_name",
        direction = SortDirection.Descending
    )
    object SongFavoritesFirst : SortOption(
        storageKey = "song_favorites_first",
        displayName = "Favorites First",
        methodLabel = "Favorites First",
        methodLabelRes = R.string.sort_method_favorites_first,
        methodKey = "song_favorites_first",
        direction = SortDirection.Descending
    )
    object SongFavoritesLast : SortOption(
        storageKey = "song_favorites_last",
        displayName = "Favorites Last",
        methodLabel = "Favorites First",
        methodLabelRes = R.string.sort_method_favorites_first,
        methodKey = "song_favorites_first",
        direction = SortDirection.Ascending
    )
    object SongFileSize : SortOption(
        storageKey = "song_file_size",
        displayName = "File Size (Largest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "song_file_size",
        direction = SortDirection.Descending
    )
    object SongFileSizeAsc : SortOption(
        storageKey = "song_file_size_asc",
        displayName = "File Size (Smallest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "song_file_size",
        direction = SortDirection.Ascending
    )

    object AlbumTitleAZ : SortOption(
        storageKey = "album_title_az",
        displayName = "Title (A-Z)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "album_title",
        direction = SortDirection.Ascending
    )
    object AlbumTitleZA : SortOption(
        storageKey = "album_title_za",
        displayName = "Title (Z-A)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "album_title",
        direction = SortDirection.Descending
    )
    object AlbumArtist : SortOption(
        storageKey = "album_artist",
        displayName = "Artist",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "album_artist",
        direction = SortDirection.Ascending
    )
    object AlbumArtistDesc : SortOption(
        storageKey = "album_artist_desc",
        displayName = "Artist (Z-A)",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "album_artist",
        direction = SortDirection.Descending
    )
    object AlbumReleaseYear : SortOption(
        storageKey = "album_release_year",
        displayName = "Release Year",
        methodLabel = "Release Year",
        methodLabelRes = R.string.sort_method_release_year,
        methodKey = "album_release_year",
        direction = SortDirection.Descending
    )
    object AlbumReleaseYearAsc : SortOption(
        storageKey = "album_release_year_asc",
        displayName = "Release Year (Oldest First)",
        methodLabel = "Release Year",
        methodLabelRes = R.string.sort_method_release_year,
        methodKey = "album_release_year",
        direction = SortDirection.Ascending
    )
    object AlbumDateAdded : SortOption(
        storageKey = "album_date_added",
        displayName = "Date Added",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "album_date_added",
        direction = SortDirection.Descending
    )
    object AlbumDateAddedAsc : SortOption(
        storageKey = "album_date_added_asc",
        displayName = "Date Added (Oldest First)",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "album_date_added",
        direction = SortDirection.Ascending
    )
    object AlbumSizeAsc : SortOption(
        storageKey = "album_size_asc",
        displayName = "Fewest Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "album_size",
        direction = SortDirection.Ascending
    )
    object AlbumSizeDesc : SortOption(
        storageKey = "album_size_desc",
        displayName = "Most Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "album_size",
        direction = SortDirection.Descending
    )

    object ArtistNameAZ : SortOption(
        storageKey = "artist_name_az",
        displayName = "Name (A-Z)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "artist_name",
        direction = SortDirection.Ascending
    )
    object ArtistNameZA : SortOption(
        storageKey = "artist_name_za",
        displayName = "Name (Z-A)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "artist_name",
        direction = SortDirection.Descending
    )
    object ArtistNumSongsDesc : SortOption(
        storageKey = "artist_num_songs_desc",
        displayName = "Number of Songs (Most)",
        methodLabel = "Number of Songs",
        methodLabelRes = R.string.sort_method_num_songs,
        methodKey = "artist_num_songs",
        direction = SortDirection.Descending
    )
    object ArtistNumSongsAsc : SortOption(
        storageKey = "artist_num_songs_asc",
        displayName = "Number of Songs (Fewest)",
        methodLabel = "Number of Songs",
        methodLabelRes = R.string.sort_method_num_songs,
        methodKey = "artist_num_songs",
        direction = SortDirection.Ascending
    )

    object PlaylistNameAZ : SortOption(
        storageKey = "playlist_name_az",
        displayName = "Name (A-Z)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "playlist_name",
        direction = SortDirection.Ascending
    )
    object PlaylistNameZA : SortOption(
        storageKey = "playlist_name_za",
        displayName = "Name (Z-A)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "playlist_name",
        direction = SortDirection.Descending
    )
    object PlaylistDateCreated : SortOption(
        storageKey = "playlist_date_created",
        displayName = "Date Created",
        methodLabel = "Date Created",
        methodLabelRes = R.string.sort_method_date_created,
        methodKey = "playlist_date_created",
        direction = SortDirection.Descending
    )
    object PlaylistDateCreatedAsc : SortOption(
        storageKey = "playlist_date_created_asc",
        displayName = "Date Created (Oldest First)",
        methodLabel = "Date Created",
        methodLabelRes = R.string.sort_method_date_created,
        methodKey = "playlist_date_created",
        direction = SortDirection.Ascending
    )

    object PlaylistDateModified : SortOption(
        storageKey = "playlist_date_modified",
        displayName = "Date Modified",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "playlist_date_modified",
        direction = SortDirection.Descending
    )
    object PlaylistDateModifiedAsc : SortOption(
        storageKey = "playlist_date_modified_asc",
        displayName = "Date Modified (Oldest First)",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "playlist_date_modified",
        direction = SortDirection.Ascending
    )
    object PlaylistMostSongs : SortOption(
        storageKey = "playlist_most_songs",
        displayName = "Most Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "playlist_song_count",
        direction = SortDirection.Descending
    )
    object PlaylistFewestSongs : SortOption(
        storageKey = "playlist_fewest_songs",
        displayName = "Fewest Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "playlist_song_count",
        direction = SortDirection.Ascending
    )
    object PlaylistRecentlyPlayed : SortOption(
        storageKey = "playlist_recently_played",
        displayName = "Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "playlist_recently_played",
        direction = SortDirection.Descending
    )
    object PlaylistRecentlyPlayedAsc : SortOption(
        storageKey = "playlist_recently_played_asc",
        displayName = "Least Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "playlist_recently_played",
        direction = SortDirection.Ascending
    )

    object LikedSongTitleAZ : SortOption(
        storageKey = "liked_title_az",
        displayName = "Title (A-Z)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "liked_title",
        direction = SortDirection.Ascending
    )
    object LikedSongTitleZA : SortOption(
        storageKey = "liked_title_za",
        displayName = "Title (Z-A)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "liked_title",
        direction = SortDirection.Descending
    )
    object LikedSongArtist : SortOption(
        storageKey = "liked_artist",
        displayName = "Artist",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "liked_artist",
        direction = SortDirection.Ascending
    )
    object LikedSongArtistDesc : SortOption(
        storageKey = "liked_artist_desc",
        displayName = "Artist (Z-A)",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "liked_artist",
        direction = SortDirection.Descending
    )
    object LikedSongAlbum : SortOption(
        storageKey = "liked_album",
        displayName = "Album",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "liked_album",
        direction = SortDirection.Ascending
    )
    object LikedSongAlbumDesc : SortOption(
        storageKey = "liked_album_desc",
        displayName = "Album (Z-A)",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "liked_album",
        direction = SortDirection.Descending
    )
    object LikedSongDateLiked : SortOption(
        storageKey = "liked_date_liked",
        displayName = "Date Liked",
        methodLabel = "Date Liked",
        methodLabelRes = R.string.sort_method_date_liked,
        methodKey = "liked_date_liked",
        direction = SortDirection.Descending
    )
    object LikedSongDateLikedAsc : SortOption(
        storageKey = "liked_date_liked_asc",
        displayName = "Date Liked (Oldest First)",
        methodLabel = "Date Liked",
        methodLabelRes = R.string.sort_method_date_liked,
        methodKey = "liked_date_liked",
        direction = SortDirection.Ascending
    )

    object LikedSongAlbumArtist : SortOption(
        storageKey = "liked_album_artist",
        displayName = "Album Artist",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "liked_album_artist",
        direction = SortDirection.Ascending
    )
    object LikedSongAlbumArtistDesc : SortOption(
        storageKey = "liked_album_artist_desc",
        displayName = "Album Artist (Z-A)",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "liked_album_artist",
        direction = SortDirection.Descending
    )
    object LikedSongMostPlayed : SortOption(
        storageKey = "liked_most_played",
        displayName = "Most Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "liked_most_played",
        direction = SortDirection.Descending
    )
    object LikedSongMostPlayedAsc : SortOption(
        storageKey = "liked_most_played_asc",
        displayName = "Least Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "liked_most_played",
        direction = SortDirection.Ascending
    )
    object LikedSongRecentlyPlayed : SortOption(
        storageKey = "liked_recently_played",
        displayName = "Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "liked_recently_played",
        direction = SortDirection.Descending
    )
    object LikedSongRecentlyPlayedAsc : SortOption(
        storageKey = "liked_recently_played_asc",
        displayName = "Least Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "liked_recently_played",
        direction = SortDirection.Ascending
    )
    object LikedSongDateAdded : SortOption(
        storageKey = "liked_date_added",
        displayName = "Date Added",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "liked_date_added",
        direction = SortDirection.Descending
    )
    object LikedSongDateAddedAsc : SortOption(
        storageKey = "liked_date_added_asc",
        displayName = "Date Added (Oldest First)",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "liked_date_added",
        direction = SortDirection.Ascending
    )
    object LikedSongDateModified : SortOption(
        storageKey = "liked_date_modified",
        displayName = "Date Modified",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "liked_date_modified",
        direction = SortDirection.Descending
    )
    object LikedSongDateModifiedAsc : SortOption(
        storageKey = "liked_date_modified_asc",
        displayName = "Date Modified (Oldest First)",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "liked_date_modified",
        direction = SortDirection.Ascending
    )
    object LikedSongDuration : SortOption(
        storageKey = "liked_duration",
        displayName = "Duration",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "liked_duration",
        direction = SortDirection.Descending
    )
    object LikedSongDurationAsc : SortOption(
        storageKey = "liked_duration_asc",
        displayName = "Duration (Shortest First)",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "liked_duration",
        direction = SortDirection.Ascending
    )
    object LikedSongYear : SortOption(
        storageKey = "liked_year",
        displayName = "Year (Newest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "liked_year",
        direction = SortDirection.Descending
    )
    object LikedSongYearAsc : SortOption(
        storageKey = "liked_year_asc",
        displayName = "Year (Oldest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "liked_year",
        direction = SortDirection.Ascending
    )
    object LikedSongFolder : SortOption(
        storageKey = "liked_folder",
        displayName = "Folder",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "liked_folder",
        direction = SortDirection.Ascending
    )
    object LikedSongFolderDesc : SortOption(
        storageKey = "liked_folder_desc",
        displayName = "Folder (Z-A)",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "liked_folder",
        direction = SortDirection.Descending
    )
    object LikedSongFileName : SortOption(
        storageKey = "liked_file_name",
        displayName = "File Name",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "liked_file_name",
        direction = SortDirection.Ascending
    )
    object LikedSongFileNameDesc : SortOption(
        storageKey = "liked_file_name_desc",
        displayName = "File Name (Z-A)",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "liked_file_name",
        direction = SortDirection.Descending
    )
    object LikedSongFileSize : SortOption(
        storageKey = "liked_file_size",
        displayName = "File Size (Largest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "liked_file_size",
        direction = SortDirection.Descending
    )
    object LikedSongFileSizeAsc : SortOption(
        storageKey = "liked_file_size_asc",
        displayName = "File Size (Smallest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "liked_file_size",
        direction = SortDirection.Ascending
    )

    object FolderNameAZ : SortOption(
        storageKey = "folder_name_az",
        displayName = "Name (A-Z)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "folder_name",
        direction = SortDirection.Ascending
    )
    object FolderNameZA : SortOption(
        storageKey = "folder_name_za",
        displayName = "Name (Z-A)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "folder_name",
        direction = SortDirection.Descending
    )
    object FolderSongCountAsc : SortOption(
        storageKey = "folder_song_count_asc",
        displayName = "Fewest Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "folder_song_count",
        direction = SortDirection.Ascending
    )
    object FolderSongCountDesc : SortOption(
        storageKey = "folder_song_count_desc",
        displayName = "Most Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "folder_song_count",
        direction = SortDirection.Descending
    )
    object FolderSubdirCountAsc : SortOption(
        storageKey = "folder_subdir_count_asc",
        displayName = "Fewest Subfolders",
        methodLabel = "Subfolder Count",
        methodLabelRes = R.string.sort_method_subfolder_count,
        methodKey = "folder_subdir_count",
        direction = SortDirection.Ascending
    )
    object FolderSubdirCountDesc : SortOption(
        storageKey = "folder_subdir_count_desc",
        displayName = "Most Subfolders",
        methodLabel = "Subfolder Count",
        methodLabelRes = R.string.sort_method_subfolder_count,
        methodKey = "folder_subdir_count",
        direction = SortDirection.Descending
    )

    // Songs listed inside a folder. Separate from the folder sort above, which orders the folder rows.
    object FolderSongTitleAZ : SortOption(
        storageKey = "folder_song_title_az",
        displayName = "Title (A-Z)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "folder_song_title",
        direction = SortDirection.Ascending
    )
    object FolderSongTitleZA : SortOption(
        storageKey = "folder_song_title_za",
        displayName = "Title (Z-A)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "folder_song_title",
        direction = SortDirection.Descending
    )
    object FolderSongArtist : SortOption(
        storageKey = "folder_song_artist",
        displayName = "Artist",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "folder_song_artist",
        direction = SortDirection.Ascending
    )
    object FolderSongArtistDesc : SortOption(
        storageKey = "folder_song_artist_desc",
        displayName = "Artist (Z-A)",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "folder_song_artist",
        direction = SortDirection.Descending
    )
    object FolderSongAlbum : SortOption(
        storageKey = "folder_song_album",
        displayName = "Album",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "folder_song_album",
        direction = SortDirection.Ascending
    )
    object FolderSongAlbumDesc : SortOption(
        storageKey = "folder_song_album_desc",
        displayName = "Album (Z-A)",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "folder_song_album",
        direction = SortDirection.Descending
    )
    object FolderSongAlbumArtist : SortOption(
        storageKey = "folder_song_album_artist",
        displayName = "Album Artist",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "folder_song_album_artist",
        direction = SortDirection.Ascending
    )
    object FolderSongAlbumArtistDesc : SortOption(
        storageKey = "folder_song_album_artist_desc",
        displayName = "Album Artist (Z-A)",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "folder_song_album_artist",
        direction = SortDirection.Descending
    )
    object FolderSongDateAdded : SortOption(
        storageKey = "folder_song_date_added",
        displayName = "Date Added",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "folder_song_date_added",
        direction = SortDirection.Descending
    )
    object FolderSongDateAddedAsc : SortOption(
        storageKey = "folder_song_date_added_asc",
        displayName = "Date Added (Oldest First)",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "folder_song_date_added",
        direction = SortDirection.Ascending
    )
    object FolderSongDateModified : SortOption(
        storageKey = "folder_song_date_modified",
        displayName = "Date Modified",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "folder_song_date_modified",
        direction = SortDirection.Descending
    )
    object FolderSongDateModifiedAsc : SortOption(
        storageKey = "folder_song_date_modified_asc",
        displayName = "Date Modified (Oldest First)",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "folder_song_date_modified",
        direction = SortDirection.Ascending
    )
    object FolderSongDuration : SortOption(
        storageKey = "folder_song_duration",
        displayName = "Duration",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "folder_song_duration",
        direction = SortDirection.Descending
    )
    object FolderSongDurationAsc : SortOption(
        storageKey = "folder_song_duration_asc",
        displayName = "Duration (Shortest First)",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "folder_song_duration",
        direction = SortDirection.Ascending
    )
    object GenreNameAZ : SortOption(
        storageKey = "genre_name_az",
        displayName = "Name (A-Z)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "genre_name",
        direction = SortDirection.Ascending
    )
    object GenreNameZA : SortOption(
        storageKey = "genre_name_za",
        displayName = "Name (Z-A)",
        methodLabel = "Name",
        methodLabelRes = R.string.sort_method_name,
        methodKey = "genre_name",
        direction = SortDirection.Descending
    )
    object GenreSongCountDesc : SortOption(
        storageKey = "genre_song_count_desc",
        displayName = "Most Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "genre_song_count",
        direction = SortDirection.Descending
    )
    object GenreSongCountAsc : SortOption(
        storageKey = "genre_song_count_asc",
        displayName = "Fewest Songs",
        methodLabel = "Song Count",
        methodLabelRes = R.string.sort_method_song_count,
        methodKey = "genre_song_count",
        direction = SortDirection.Ascending
    )

    object GenreSongArtist : SortOption(
        storageKey = "genre_song_artist",
        displayName = "Artist",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "genre_song_artist",
        direction = SortDirection.Ascending
    )
    object GenreSongArtistDesc : SortOption(
        storageKey = "genre_song_artist_desc",
        displayName = "Artist (Z-A)",
        methodLabel = "Artist",
        methodLabelRes = R.string.sort_method_artist,
        methodKey = "genre_song_artist",
        direction = SortDirection.Descending
    )
    object GenreSongAlbum : SortOption(
        storageKey = "genre_song_album",
        displayName = "Album",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "genre_song_album",
        direction = SortDirection.Ascending
    )
    object GenreSongAlbumDesc : SortOption(
        storageKey = "genre_song_album_desc",
        displayName = "Album (Z-A)",
        methodLabel = "Album",
        methodLabelRes = R.string.sort_method_album,
        methodKey = "genre_song_album",
        direction = SortDirection.Descending
    )
    object GenreSongTitleAZ : SortOption(
        storageKey = "genre_song_title_az",
        displayName = "Title (A-Z)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "genre_song_title",
        direction = SortDirection.Ascending
    )
    object GenreSongTitleZA : SortOption(
        storageKey = "genre_song_title_za",
        displayName = "Title (Z-A)",
        methodLabel = "Title",
        methodLabelRes = R.string.sort_method_title,
        methodKey = "genre_song_title",
        direction = SortDirection.Descending
    )
    object GenreSongAlbumArtist : SortOption(
        storageKey = "genre_song_album_artist",
        displayName = "Album Artist",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "genre_song_album_artist",
        direction = SortDirection.Ascending
    )
    object GenreSongAlbumArtistDesc : SortOption(
        storageKey = "genre_song_album_artist_desc",
        displayName = "Album Artist (Z-A)",
        methodLabel = "Album Artist",
        methodLabelRes = R.string.sort_method_album_artist,
        methodKey = "genre_song_album_artist",
        direction = SortDirection.Descending
    )
    object GenreSongMostPlayed : SortOption(
        storageKey = "genre_song_most_played",
        displayName = "Most Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "genre_song_most_played",
        direction = SortDirection.Descending
    )
    object GenreSongMostPlayedAsc : SortOption(
        storageKey = "genre_song_most_played_asc",
        displayName = "Least Played",
        methodLabel = "Most Played",
        methodLabelRes = R.string.sort_method_most_played,
        methodKey = "genre_song_most_played",
        direction = SortDirection.Ascending
    )
    object GenreSongRecentlyPlayed : SortOption(
        storageKey = "genre_song_recently_played",
        displayName = "Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "genre_song_recently_played",
        direction = SortDirection.Descending
    )
    object GenreSongRecentlyPlayedAsc : SortOption(
        storageKey = "genre_song_recently_played_asc",
        displayName = "Least Recently Played",
        methodLabel = "Recently Played",
        methodLabelRes = R.string.sort_method_recently_played,
        methodKey = "genre_song_recently_played",
        direction = SortDirection.Ascending
    )
    object GenreSongDateAdded : SortOption(
        storageKey = "genre_song_date_added",
        displayName = "Date Added",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "genre_song_date_added",
        direction = SortDirection.Descending
    )
    object GenreSongDateAddedAsc : SortOption(
        storageKey = "genre_song_date_added_asc",
        displayName = "Date Added (Oldest First)",
        methodLabel = "Date Added",
        methodLabelRes = R.string.sort_method_date_added,
        methodKey = "genre_song_date_added",
        direction = SortDirection.Ascending
    )
    object GenreSongDateModified : SortOption(
        storageKey = "genre_song_date_modified",
        displayName = "Date Modified",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "genre_song_date_modified",
        direction = SortDirection.Descending
    )
    object GenreSongDateModifiedAsc : SortOption(
        storageKey = "genre_song_date_modified_asc",
        displayName = "Date Modified (Oldest First)",
        methodLabel = "Date Modified",
        methodLabelRes = R.string.sort_method_date_modified,
        methodKey = "genre_song_date_modified",
        direction = SortDirection.Ascending
    )
    object GenreSongDuration : SortOption(
        storageKey = "genre_song_duration",
        displayName = "Duration",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "genre_song_duration",
        direction = SortDirection.Descending
    )
    object GenreSongDurationAsc : SortOption(
        storageKey = "genre_song_duration_asc",
        displayName = "Duration (Shortest First)",
        methodLabel = "Duration",
        methodLabelRes = R.string.sort_method_duration,
        methodKey = "genre_song_duration",
        direction = SortDirection.Ascending
    )
    object GenreSongYear : SortOption(
        storageKey = "genre_song_year",
        displayName = "Year (Newest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "genre_song_year",
        direction = SortDirection.Descending
    )
    object GenreSongYearAsc : SortOption(
        storageKey = "genre_song_year_asc",
        displayName = "Year (Oldest First)",
        methodLabel = "Year",
        methodLabelRes = R.string.sort_method_year,
        methodKey = "genre_song_year",
        direction = SortDirection.Ascending
    )
    object GenreSongFolder : SortOption(
        storageKey = "genre_song_folder",
        displayName = "Folder",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "genre_song_folder",
        direction = SortDirection.Ascending
    )
    object GenreSongFolderDesc : SortOption(
        storageKey = "genre_song_folder_desc",
        displayName = "Folder (Z-A)",
        methodLabel = "Folder",
        methodLabelRes = R.string.sort_method_folder,
        methodKey = "genre_song_folder",
        direction = SortDirection.Descending
    )
    object GenreSongFileName : SortOption(
        storageKey = "genre_song_file_name",
        displayName = "File Name",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "genre_song_file_name",
        direction = SortDirection.Ascending
    )
    object GenreSongFileNameDesc : SortOption(
        storageKey = "genre_song_file_name_desc",
        displayName = "File Name (Z-A)",
        methodLabel = "File Name",
        methodLabelRes = R.string.sort_method_file_name,
        methodKey = "genre_song_file_name",
        direction = SortDirection.Descending
    )
    object GenreSongFavoritesFirst : SortOption(
        storageKey = "genre_song_favorites_first",
        displayName = "Favorites First",
        methodLabel = "Favorites First",
        methodLabelRes = R.string.sort_method_favorites_first,
        methodKey = "genre_song_favorites_first",
        direction = SortDirection.Descending
    )
    object GenreSongFavoritesLast : SortOption(
        storageKey = "genre_song_favorites_last",
        displayName = "Favorites Last",
        methodLabel = "Favorites First",
        methodLabelRes = R.string.sort_method_favorites_first,
        methodKey = "genre_song_favorites_first",
        direction = SortDirection.Ascending
    )
    object GenreSongFileSize : SortOption(
        storageKey = "genre_song_file_size",
        displayName = "File Size (Largest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "genre_song_file_size",
        direction = SortDirection.Descending
    )
    object GenreSongFileSizeAsc : SortOption(
        storageKey = "genre_song_file_size_asc",
        displayName = "File Size (Smallest First)",
        methodLabel = "File Size",
        methodLabelRes = R.string.sort_method_file_size,
        methodKey = "genre_song_file_size",
        direction = SortDirection.Ascending
    )

    val canFlipDirection: Boolean
        get() = direction != null && flipDirection().storageKey != storageKey

    /**
     * The option a method starts with when it is newly chosen. Lists above deliberately put
     * that natural direction first for every method (newest/longest/largest first where that
     * is the useful order, A-Z for names), so switching methods never inherits a direction.
     */
    fun methodOption(): SortOption = defaultOptionByMethodKey[methodKey] ?: this

    fun resolveForDirection(targetDirection: SortDirection?): SortOption {
        if (targetDirection == null) {
            return methodOption()
        }
        return optionByMethodAndDirection[methodKey to targetDirection] ?: methodOption()
    }

    fun flipDirection(): SortOption {
        val currentDirection = direction ?: return this
        val targetDirection = when (currentDirection) {
            SortDirection.Ascending -> SortDirection.Descending
            SortDirection.Descending -> SortDirection.Ascending
        }
        return resolveForDirection(targetDirection)
    }

    companion object {

        val SONGS: List<SortOption> by lazy {
            listOf(
                SongDefaultOrder,
                SongTitleAZ,
                SongTitleZA,
                SongArtist,
                SongArtistDesc,
                SongAlbum,
                SongAlbumDesc,
                SongAlbumArtist,
                SongAlbumArtistDesc,
                SongMostPlayed,
                SongMostPlayedAsc,
                SongRecentlyPlayed,
                SongRecentlyPlayedAsc,
                SongDateAdded,
                SongDateAddedAsc,
                SongDateModified,
                SongDateModifiedAsc,
                SongGenre,
                SongGenreDesc,
                SongTrackNumber,
                SongTrackNumberDesc,
                SongDiscNumber,
                SongDiscNumberDesc,
                SongBitrate,
                SongBitrateAsc,
                SongFormat,
                SongFormatDesc
            )
        }

        /** Songs methods that start in the sort sheet's disabled section. */
        val SONGS_DEFAULT_DISABLED_METHOD_KEYS: Set<String> = setOf(
            "song_genre",
            "song_track_number",
            "song_disc_number",
            "song_bitrate",
            "song_format"
        )

        val ALBUMS: List<SortOption> by lazy {
            listOf(
                AlbumTitleAZ,
                AlbumTitleZA,
                AlbumArtist,
                AlbumArtistDesc,
                AlbumDateAdded,
                AlbumDateAddedAsc,
                AlbumSizeDesc,
                AlbumSizeAsc
            )
        }

        val ARTISTS: List<SortOption> by lazy {
            listOf(
                ArtistNameAZ,
                ArtistNameZA,
                ArtistNumSongsDesc,
                ArtistNumSongsAsc
            )
        }

        val PLAYLISTS: List<SortOption> by lazy {
            listOf(
                PlaylistNameAZ,
                PlaylistNameZA,
                PlaylistDateCreated,
                PlaylistDateCreatedAsc,
                PlaylistDateModified,
                PlaylistDateModifiedAsc,
                PlaylistMostSongs,
                PlaylistFewestSongs,
                PlaylistRecentlyPlayed,
                PlaylistRecentlyPlayedAsc
            )
        }

        val FOLDERS: List<SortOption> by lazy {
            listOf(
                FolderNameAZ,
                FolderNameZA,
                FolderSongCountDesc,
                FolderSongCountAsc,
                FolderSubdirCountDesc,
                FolderSubdirCountAsc
            )
        }

        val FOLDER_SONGS: List<SortOption> by lazy {
            listOf(
                FolderSongTitleAZ,
                FolderSongTitleZA,
                FolderSongArtist,
                FolderSongArtistDesc,
                FolderSongAlbum,
                FolderSongAlbumDesc,
                FolderSongAlbumArtist,
                FolderSongAlbumArtistDesc,
                FolderSongDateAdded,
                FolderSongDateAddedAsc,
                FolderSongDateModified,
                FolderSongDateModifiedAsc
            )
        }

        val LIKED: List<SortOption> by lazy {
            listOf(
                LikedSongDateLiked,
                LikedSongDateLikedAsc,
                LikedSongTitleAZ,
                LikedSongTitleZA,
                LikedSongArtist,
                LikedSongArtistDesc,
                LikedSongAlbum,
                LikedSongAlbumDesc,
                LikedSongAlbumArtist,
                LikedSongAlbumArtistDesc,
                LikedSongMostPlayed,
                LikedSongMostPlayedAsc,
                LikedSongRecentlyPlayed,
                LikedSongRecentlyPlayedAsc,
                LikedSongDateAdded,
                LikedSongDateAddedAsc,
                LikedSongDateModified,
                LikedSongDateModifiedAsc
            )
        }

        val GENRES: List<SortOption> by lazy {
            listOf(
                GenreNameAZ,
                GenreNameZA,
                GenreSongCountDesc,
                GenreSongCountAsc
            )
        }

        /** Songs inside one genre, using the same shared sheet and direction model. */
        val GENRE_SONGS: List<SortOption> by lazy {
            listOf(
                GenreSongArtist,
                GenreSongArtistDesc,
                GenreSongAlbum,
                GenreSongAlbumDesc,
                GenreSongTitleAZ,
                GenreSongTitleZA,
                GenreSongAlbumArtist,
                GenreSongAlbumArtistDesc,
                GenreSongMostPlayed,
                GenreSongMostPlayedAsc,
                GenreSongRecentlyPlayed,
                GenreSongRecentlyPlayedAsc,
                GenreSongDateAdded,
                GenreSongDateAddedAsc,
                GenreSongDateModified,
                GenreSongDateModifiedAsc
            )
        }

        // Duration, Year, Folder, File Name, Favorites First and File Size were removed
        // from every library sort sheet (2026-12-27, circled in the user's screenshot).
        // Their option objects stay declared so old stored keys still decode through
        // fromStorageKey's fallback (and the queue sort menu keeps Duration), but they
        // are in no offered list above, so no sheet can present them again.

        private val ALL: List<SortOption> by lazy {
            SONGS + ALBUMS + ARTISTS + PLAYLISTS + FOLDERS + FOLDER_SONGS + LIKED + GENRES + GENRE_SONGS
        }

        private val defaultOptionByMethodKey: Map<String, SortOption> by lazy {
            ALL.groupBy { it.methodKey }
                .mapValues { (_, options) -> options.first() }
        }

        private val optionByMethodAndDirection: Map<Pair<String, SortDirection>, SortOption> by lazy {
            ALL.asSequence()
                .filter { it.direction != null }
                .associateBy { it.methodKey to requireNotNull(it.direction) }
        }

        fun fromStorageKey(
            rawValue: String?,
            allowed: Collection<SortOption>,
            fallback: SortOption
        ): SortOption {
            if (rawValue.isNullOrBlank()) {
                return fallback
            }

            val sanitized = allowed.filterIsInstance<SortOption>()
            if (sanitized.isEmpty()) {
                return fallback
            }

            sanitized.firstOrNull { option -> option.storageKey == rawValue }?.let { matched ->
                return matched
            }

            return sanitized.firstOrNull { option -> option.displayName == rawValue } ?: fallback
        }
    }
}