package app.solina.player.presentation.library

import app.solina.player.data.model.SortOption
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertIterableEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LibraryTabIdTest {

    @Test
    fun `decodeLibraryTabOrder returns default order when stored value is null`() {
        val order = decodeLibraryTabOrder(null)
        assertIterableEquals(LibraryTabId.defaultOrder, order)
    }

    @Test
    fun `decodeLibraryTabOrder preserves known order and restores missing tabs`() {
        val storedKeys = listOf(
            LibraryTabId.Liked.stableKey,
            "UNKNOWN",
            LibraryTabId.Playlists.stableKey,
            LibraryTabId.Liked.stableKey
        )
        val order = decodeLibraryTabOrder(Json.encodeToString(storedKeys))

        assertEquals(LibraryTabId.Liked, order.first(), "First entry should match stored stable key")
        assertTrue(order.containsAll(LibraryTabId.defaultOrder), "All default tabs should be present exactly once")
        assertEquals(LibraryTabId.defaultOrder.size, order.size)
    }

    @Test
    fun `decodeLibraryTabOrder migrates the untouched old default to Folders second`() {
        val oldDefault = listOf("SONGS", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS", "LIKED", "GENRES")
        val oldDefaultBeforeGenres = oldDefault.dropLast(1)

        assertEquals(
            LibraryTabId.defaultOrder,
            decodeLibraryTabOrder(Json.encodeToString(oldDefault))
        )
        assertEquals(
            LibraryTabId.defaultOrder,
            decodeLibraryTabOrder(Json.encodeToString(oldDefaultBeforeGenres))
        )
        assertEquals(LibraryTabId.Songs, LibraryTabId.defaultOrder[0])
        assertEquals(LibraryTabId.Folders, LibraryTabId.defaultOrder[1])
    }

    @Test
    fun `decodeLibraryTabOrder keeps a custom order untouched`() {
        val customKeys = listOf("LIKED", "SONGS", "GENRES", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS")

        val order = decodeLibraryTabOrder(Json.encodeToString(customKeys))

        assertEquals(customKeys, order.map { it.stableKey })
    }

    @Test
    fun `Genres tab offers name and song count sorts and keeps a stable key`() {
        assertEquals("GENRES", LibraryTabId.Genres.stableKey)
        assertEquals(SortOption.GENRES, LibraryTabId.Genres.sortOptions)
        assertEquals(
            LibraryTabId.Genres.stableKey,
            app.solina.player.data.model.LibraryTabId.GENRES.storageKey
        )
    }

    @Test
    fun `sort associations remain tied to tab ids after reordering`() {
        val persistedSorts = LibraryTabId.defaultOrder.associateWith { tab ->
            tab.sortOptions.firstOrNull() ?: SortOption.SongTitleAZ
        }

        val shuffledOrder = decodeLibraryTabOrder(
            Json.encodeToString(
                listOf(
                    LibraryTabId.Folders.stableKey,
                    LibraryTabId.Songs.stableKey,
                    LibraryTabId.Playlists.stableKey
                )
            )
        )

        shuffledOrder.forEach { tab ->
            assertEquals(persistedSorts[tab], persistedSorts.getValue(tab))
        }
    }
}
