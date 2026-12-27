package app.solina.player.presentation.library

import androidx.annotation.StringRes
import app.solina.player.R
import app.solina.player.data.model.SortOption
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * Stable identifiers for each library tab. The [stableKey] value is persisted so it must not
 * change between app versions.
 */
enum class LibraryTabId(
    val stableKey: String,
    @StringRes val labelRes: Int,
    val sortOptions: List<SortOption>
) {
    Songs(
        stableKey = "SONGS",
        labelRes = R.string.library_tab_songs,
        sortOptions = SortOption.SONGS
    ),
    Folders(
        stableKey = "FOLDERS",
        labelRes = R.string.library_tab_folders,
        sortOptions = SortOption.FOLDERS
    ),
    Albums(
        stableKey = "ALBUMS",
        labelRes = R.string.library_tab_albums,
        sortOptions = SortOption.ALBUMS
    ),
    Artists(
        stableKey = "ARTIST",
        labelRes = R.string.library_tab_artists,
        sortOptions = SortOption.ARTISTS
    ),
    Playlists(
        stableKey = "PLAYLISTS",
        labelRes = R.string.library_tab_playlists,
        sortOptions = SortOption.PLAYLISTS
    ),
    Liked(
        stableKey = "LIKED",
        labelRes = R.string.library_tab_liked,
        sortOptions = SortOption.LIKED
    ),
    Genres(
        stableKey = "GENRES",
        labelRes = R.string.library_tab_genres,
        sortOptions = SortOption.GENRES
    );

    companion object {
        val defaultOrder: List<LibraryTabId> = entries.toList()

        fun fromStableKey(key: String): LibraryTabId? = entries.firstOrNull { it.stableKey == key }
    }
}

internal fun decodeLibraryTabOrder(orderJson: String?): List<LibraryTabId> {
    val storedKeys = orderJson?.let {
        runCatching { Json.decodeFromString<List<String>>(it) }.getOrNull()
    } ?: emptyList()

    // An untouched old default (with or without the later Genres backfill) becomes the new
    // default with Folders second. Any other stored order is the user's own and is kept.
    val oldDefaultKeys = listOf("SONGS", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS", "LIKED", "GENRES")
    if (storedKeys == oldDefaultKeys || storedKeys == oldDefaultKeys.dropLast(1)) {
        return LibraryTabId.defaultOrder
    }

    val ordered = LinkedHashSet<LibraryTabId>()
    storedKeys.mapNotNull { LibraryTabId.fromStableKey(it) }.forEach { ordered.add(it) }
    LibraryTabId.defaultOrder.forEach { ordered.add(it) }
    return ordered.toList()
}