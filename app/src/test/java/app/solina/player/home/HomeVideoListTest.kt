package app.solina.player.home

import app.solina.player.data.model.VideoItem
import app.solina.player.presentation.utils.homeVideoList
import app.solina.player.presentation.utils.sortVideosByDateAddedDesc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HomeVideoListTest {

    private fun video(
        id: Long,
        folder: String,
        dateAddedSec: Long,
        title: String = "v$id"
    ) = VideoItem(
        id = id,
        title = title,
        durationMs = 60_000L,
        dateAddedSec = dateAddedSec,
        dateModifiedSec = dateAddedSec,
        mimeType = "video/mp4",
        contentUriString = "content://media/external/video/media/$id",
        path = "/storage/emulated/0/$folder/$title.mp4",
        width = 1920,
        height = 1080,
        sizeBytes = 1_000L
    )

    @Test
    fun `same-folder videos sort by date added descending and recent keeps its natural position`() {
        val videos = listOf(
            video(1, "Movies", dateAddedSec = 100),
            video(2, "Movies", dateAddedSec = 300),
            video(3, "Movies", dateAddedSec = 200),
            video(4, "Downloads", dateAddedSec = 999)
        )
        val list = homeVideoList(videos, currentUri = videos[2].contentUriString)
        assertEquals("/storage/emulated/0/Movies", list.folderPath)
        assertEquals(listOf(2L, 3L, 1L), list.queue.map { it.id })
        assertEquals(listOf(2L, 3L, 1L), list.visible.map { it.id })
        // The recent video (id 3, added at 200) sits between 300 and 100.
        assertEquals(1, list.currentVisibleIndex)
    }

    @Test
    fun `visible window centres on the recent video in a big folder`() {
        val videos = (1L..20L).map { video(it, "Movies", dateAddedSec = it * 10) }
        // Newest first: 20, 19, ... Recent = id 5 (16th in the queue).
        val list = homeVideoList(videos, currentUri = videos[4].contentUriString, windowSize = 7)
        assertEquals(20, list.queue.size)
        assertEquals(7, list.visible.size)
        assertEquals(5L, list.visible[list.currentVisibleIndex].id)
        assertEquals(
            list.visible.map { it.dateAddedSec },
            list.visible.map { it.dateAddedSec }.sortedDescending()
        )
    }

    @Test
    fun `no recent video falls back to latest added overall`() {
        val videos = listOf(
            video(1, "Movies", dateAddedSec = 100),
            video(2, "Downloads", dateAddedSec = 300),
            video(3, "Movies", dateAddedSec = 200)
        )
        val list = homeVideoList(videos, currentUri = null)
        assertEquals(null, list.folderPath)
        assertEquals(listOf(2L, 3L, 1L), list.visible.map { it.id })
        assertEquals(-1, list.currentVisibleIndex)
    }

    @Test
    fun `one-video folder falls back to latest added overall`() {
        val videos = listOf(
            video(1, "Alone", dateAddedSec = 100),
            video(2, "Downloads", dateAddedSec = 300),
            video(3, "Downloads", dateAddedSec = 200)
        )
        val list = homeVideoList(videos, currentUri = videos[0].contentUriString)
        assertEquals(null, list.folderPath)
        assertEquals(listOf(2L, 3L, 1L), list.visible.map { it.id })
        assertEquals(2, list.currentVisibleIndex)
    }

    @Test
    fun `date added ties break by modified date then title`() {
        val a = video(1, "Movies", dateAddedSec = 100, title = "b")
        val b = video(2, "Movies", dateAddedSec = 100, title = "a")
            .copy(dateModifiedSec = 50)
        val c = video(3, "Movies", dateAddedSec = 100, title = "c")
            .copy(dateModifiedSec = 50)
        assertEquals(listOf(1L, 2L, 3L), sortVideosByDateAddedDesc(listOf(c, b, a)).map { it.id })
    }
}
