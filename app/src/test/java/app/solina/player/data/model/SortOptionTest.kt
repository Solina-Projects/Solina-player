package app.solina.player.data.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SortOptionTest {

    @Test
    fun `method option keeps a single representative per sort method`() {
        assertEquals(SortOption.SongTitleAZ, SortOption.SongTitleZA.methodOption())
        assertEquals(SortOption.SongArtist, SortOption.SongArtistDesc.methodOption())
        assertEquals(SortOption.SongDateAdded, SortOption.SongDateAddedAsc.methodOption())
        assertEquals(SortOption.SongDateModified, SortOption.SongDateModifiedAsc.methodOption())
        assertEquals(SortOption.SongDefaultOrder, SortOption.SongDefaultOrder.methodOption())
    }

    @Test
    fun `resolve for direction keeps method while switching order`() {
        assertEquals(
            SortOption.SongArtistDesc,
            SortOption.SongArtist.resolveForDirection(SortDirection.Descending)
        )
        assertEquals(
            SortOption.SongArtist,
            SortOption.SongArtistDesc.resolveForDirection(SortDirection.Ascending)
        )
        assertEquals(
            SortOption.SongDateAddedAsc,
            SortOption.SongDateAdded.resolveForDirection(SortDirection.Ascending)
        )
        assertEquals(
            SortOption.PlaylistDateCreated,
            SortOption.PlaylistDateCreatedAsc.resolveForDirection(SortDirection.Descending)
        )
    }

    @Test
    fun `flip direction swaps paired sort options`() {
        assertEquals(SortOption.SongTitleZA, SortOption.SongTitleAZ.flipDirection())
        assertEquals(SortOption.SongTitleAZ, SortOption.SongTitleZA.flipDirection())
        assertEquals(SortOption.LikedSongDateLikedAsc, SortOption.LikedSongDateLiked.flipDirection())
        assertEquals(SortOption.FolderSongCountAsc, SortOption.FolderSongCountDesc.flipDirection())
        assertEquals(SortOption.SongDefaultOrder, SortOption.SongDefaultOrder.flipDirection())
    }

    @Test
    fun `from storage key still resolves legacy display names`() {
        val resolved = SortOption.fromStorageKey(
            rawValue = SortOption.SongArtist.displayName,
            allowed = SortOption.SONGS,
            fallback = SortOption.SongTitleAZ
        )

        assertEquals(SortOption.SongArtist, resolved)
    }

    @Test
    fun `from storage key still resolves the legacy english display name after localization`() {
        val resolved = SortOption.fromStorageKey(
            rawValue = "Title (Z-A)",
            allowed = SortOption.SONGS,
            fallback = SortOption.SongTitleAZ
        )

        assertEquals(SortOption.SongTitleZA, resolved)
    }

    @Test
    fun `every sort option exposes a method label resource`() {
        allOptions.forEach { option ->
            assertNotEquals(0, option.methodLabelRes, "${option.storageKey} has no method label resource")
        }
    }

    @Test
    fun `options sharing a sort method share the same method label resource`() {
        allOptions.groupBy { it.methodKey }.forEach { (methodKey, options) ->
            val labels = options.map { it.methodLabelRes }.distinct()
            assertEquals(1, labels.size, "$methodKey rows resolve to different labels")
        }
    }

    @Test
    fun `flipping direction keeps the method label resource`() {
        allOptions.forEach { option ->
            assertEquals(
                option.methodLabelRes,
                option.flipDirection().methodLabelRes,
                "${option.storageKey} changes label when its direction flips"
            )
        }
    }

    @Test
    fun `folder song options flip and resolve within their own method`() {
        assertEquals(SortOption.FolderSongTitleZA, SortOption.FolderSongTitleAZ.flipDirection())
        assertEquals(SortOption.FolderSongArtistDesc, SortOption.FolderSongArtist.flipDirection())
        assertEquals(SortOption.FolderSongAlbum, SortOption.FolderSongAlbumDesc.flipDirection())
        assertEquals(SortOption.FolderSongAlbumArtistDesc, SortOption.FolderSongAlbumArtist.flipDirection())
        assertEquals(SortOption.FolderSongDateAddedAsc, SortOption.FolderSongDateAdded.flipDirection())
        assertEquals(SortOption.FolderSongDateModifiedAsc, SortOption.FolderSongDateModified.flipDirection())
        assertEquals(SortOption.FolderSongAlbumArtist, SortOption.FolderSongAlbumArtistDesc.methodOption())
        assertEquals(
            SortOption.FolderSongDateAddedAsc,
            SortOption.FolderSongDateAdded.resolveForDirection(SortDirection.Ascending)
        )
    }

    @Test
    fun `folder song methods default to the same direction as the songs tab`() {
        val defaultDirections = SortOption.FOLDER_SONGS
            .map { it.methodOption() }
            .distinct()
            .associate { it.methodLabelRes to it.direction }

        assertEquals(6, defaultDirections.size)
        SortOption.SONGS.map { it.methodOption() }.distinct()
            .filter { it.methodLabelRes in defaultDirections }
            .forEach { songsTabMethod ->
                assertEquals(
                    songsTabMethod.direction,
                    defaultDirections[songsTabMethod.methodLabelRes],
                    "${songsTabMethod.storageKey} starts in a different direction for folder songs"
                )
            }
    }

    @Test
    fun `folder song methods never share a method key with another list`() {
        val folderSongMethods = SortOption.FOLDER_SONGS.map { it.methodKey }.toSet()
        val otherMethods = (allOptions - SortOption.FOLDER_SONGS.toSet()).map { it.methodKey }.toSet()

        assertTrue(folderSongMethods.intersect(otherMethods).isEmpty())
    }

    @Test
    fun `storage keys are unique across every sort list`() {
        val duplicates = allOptions.groupBy { it.storageKey }.filterValues { it.size > 1 }.keys

        assertTrue(duplicates.isEmpty(), "Duplicate storage keys: $duplicates")
    }

    @Test
    fun `folder song storage keys resolve only within the folder song list`() {
        assertEquals(
            SortOption.FolderSongAlbumArtistDesc,
            SortOption.fromStorageKey(
                rawValue = SortOption.FolderSongAlbumArtistDesc.storageKey,
                allowed = SortOption.FOLDER_SONGS,
                fallback = SortOption.FolderSongTitleAZ
            )
        )
        assertEquals(
            SortOption.FolderSongTitleAZ,
            SortOption.fromStorageKey(
                rawValue = SortOption.FolderNameZA.storageKey,
                allowed = SortOption.FOLDER_SONGS,
                fallback = SortOption.FolderSongTitleAZ
            )
        )
    }

    @Test
    fun `switching method starts in its natural default direction`() {
        // Newest/longest/most first for time and count methods, A-Z for names: the
        // representative a sheet selects on a method tap is methodOption().
        assertEquals(SortDirection.Descending, SortOption.SongDateAddedAsc.methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.SongDateModifiedAsc.methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.SongMostPlayedAsc.methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.SongRecentlyPlayedAsc.methodOption().direction)
        assertEquals(SortDirection.Ascending, SortOption.SongTitleZA.methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.AlbumDateAddedAsc.methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.PlaylistMostSongs.flipDirection().methodOption().direction)
        assertEquals(SortDirection.Descending, SortOption.PlaylistRecentlyPlayedAsc.methodOption().direction)
        assertEquals(SortDirection.Ascending, SortOption.GenreSongArtistDesc.methodOption().direction)
    }

    @Test
    fun `album date added flips between newest and oldest first`() {
        assertEquals(SortOption.AlbumDateAddedAsc, SortOption.AlbumDateAdded.flipDirection())
        assertEquals(SortOption.AlbumDateAdded, SortOption.AlbumDateAddedAsc.flipDirection())
    }

    @Test
    fun `kept song methods exist in songs and liked with both directions`() {
        val songMethods = SortOption.SONGS.map { it.methodKey }.toSet()
        val likedMethods = SortOption.LIKED.map { it.methodKey }.toSet()
        assertTrue(songMethods.containsAll(listOf(
            "song_most_played", "song_recently_played", "song_album_artist"
        )))
        assertTrue(likedMethods.containsAll(listOf(
            "liked_most_played", "liked_recently_played", "liked_album_artist"
        )))
        // Every method with a direction offers both directions.
        allOptions.filter { it.direction != null }
            .groupBy { it.methodKey }
            .forEach { (methodKey, options) ->
                assertEquals(
                    setOf(SortDirection.Ascending, SortDirection.Descending),
                    options.map { it.direction }.toSet(),
                    "$methodKey does not offer both directions"
                )
            }
    }

    @Test
    fun `circled methods are offered nowhere and stored keys fall back`() {
        // Duration, Year, Folder, File Name, Favorites First, File Size were circled
        // and removed from every library sort sheet (2026-12-27).
        val removedMethodKeys = setOf(
            "song_duration", "song_year", "song_folder", "song_file_name",
            "song_favorites_first", "song_file_size",
            "liked_duration", "liked_year", "liked_folder", "liked_file_name",
            "liked_file_size",
            "genre_song_duration", "genre_song_year", "genre_song_folder",
            "genre_song_file_name", "genre_song_favorites_first", "genre_song_file_size",
            "folder_song_duration", "album_release_year"
        )
        assertTrue(allOptions.none { it.methodKey in removedMethodKeys })

        // A persisted choice pointing at a removed option decodes to the tab default.
        assertEquals(
            SortOption.SongTitleAZ,
            SortOption.fromStorageKey("song_duration", SortOption.SONGS, SortOption.SongTitleAZ)
        )
        assertEquals(
            SortOption.LikedSongDateLiked,
            SortOption.fromStorageKey(
                "liked_file_size", SortOption.LIKED, SortOption.LikedSongDateLiked
            )
        )
        assertEquals(
            SortOption.GenreSongArtist,
            SortOption.fromStorageKey(
                "genre_song_year", SortOption.GENRE_SONGS, SortOption.GenreSongArtist
            )
        )
        assertEquals(
            SortOption.FolderSongTitleAZ,
            SortOption.fromStorageKey(
                "folder_song_duration", SortOption.FOLDER_SONGS, SortOption.FolderSongTitleAZ
            )
        )
        assertEquals(
            SortOption.AlbumTitleAZ,
            SortOption.fromStorageKey(
                "album_release_year", SortOption.ALBUMS, SortOption.AlbumTitleAZ
            )
        )
    }

    private val allOptions: List<SortOption>
        get() = SortOption.SONGS + SortOption.ALBUMS + SortOption.ARTISTS +
            SortOption.PLAYLISTS + SortOption.FOLDERS + SortOption.FOLDER_SONGS +
            SortOption.LIKED + SortOption.GENRES + SortOption.GENRE_SONGS
}
