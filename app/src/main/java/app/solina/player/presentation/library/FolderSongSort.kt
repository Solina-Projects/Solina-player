package app.solina.player.presentation.library

import app.solina.player.data.model.SortOption
import app.solina.player.data.model.Song

/**
 * Orders the songs listed inside a folder by one of [SortOption.FOLDER_SONGS].
 *
 * Delegates to the shared in-memory song comparator, so folder songs follow the same natural
 * collation, unknown-last, and disc/track grouping rules as every other song list. Any option
 * outside [SortOption.FOLDER_SONGS] sorts by title (A-Z).
 */
internal fun sortFolderSongs(songs: List<Song>, option: SortOption): List<Song> {
    if (songs.size < 2) return songs
    val effective = if (option in SortOption.FOLDER_SONGS) option else SortOption.FolderSongTitleAZ
    return sortSongsByOption(songs, effective)
}
