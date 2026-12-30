package app.solina.player.utils

import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class QueueUtilsTest {

    @Test
    fun buildAnchoredShuffleQueueSuspending_handles10kSongsWithoutLosingItems() = runBlocking {
        val songs = buildSongs(10_000)
        val anchorIndex = 7_654

        val shuffled = withTimeout(5_000L) {
            QueueUtils.buildAnchoredShuffleQueueSuspending(
                currentQueue = songs,
                anchorIndex = anchorIndex,
                seed = 42L
            )
        }

        assertEquals(songs.size, shuffled.size, "Queue size must stay the same")
        assertEquals(
            songs[anchorIndex].id,
            shuffled[anchorIndex].id,
            "Current song must stay anchored so playback is not redirected"
        )

        val originalIds = songs.map { it.id }.toSet()
        val shuffledIds = shuffled.map { it.id }.toSet()
        assertEquals(originalIds, shuffledIds, "Shuffled queue must contain the same songs")
    }

    @Test
    fun buildAnchoredShuffleQueueSuspending_yieldsForLargeQueues() = runBlocking {
        val songs = buildSongs(10_000)
        val started = CompletableDeferred<Unit>()
        var heartbeat = 0

        val heartbeatJob = launch {
            started.complete(Unit)
            while (true) {
                heartbeat++
                yield()
            }
        }

        started.await()
        yield()
        val beforeShuffleHeartbeat = heartbeat

        withTimeout(5_000L) {
            QueueUtils.buildAnchoredShuffleQueueSuspending(
                currentQueue = songs,
                anchorIndex = 4_321,
                seed = 7L
            )
        }

        val afterShuffleHeartbeat = heartbeat
        heartbeatJob.cancelAndJoin()

        assertTrue(
            afterShuffleHeartbeat > beforeShuffleHeartbeat,
            "Shuffle should yield cooperatively so sibling coroutines can run"
        )
    }

    @Test
    fun buildAnchoredShuffleQueueSuspending_startAtZero_placesAnchorFirst() = runBlocking {
        val songs = buildSongs(32)
        val anchorIndex = 11

        val shuffled = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = songs,
            anchorIndex = anchorIndex,
            startAtZero = true,
            seed = 99L
        )

        assertEquals(songs[anchorIndex].id, shuffled.first().id, "Anchor song must become the first item")
        assertEquals(songs.size, shuffled.size, "Queue size must stay the same")
        assertEquals(
            songs.map { it.id }.toSet(),
            shuffled.map { it.id }.toSet(),
            "Shuffled queue must contain the same songs"
        )
    }

    @Test
    fun buildAnchoredShuffleQueueSuspending_seededGoldenPermutations() = runBlocking {
        // Golden permutations of the Kotlin algorithm over
        // kotlin.random.Random(seed); the Rust engine must reproduce
        // them exactly, anchor clamped, both modes.
        val songs = buildSongs(10)

        val anchored = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = songs,
            anchorIndex = 5,
            seed = 42L
        )
        assertEquals(
            listOf(6, 3, 4, 8, 1, 5, 2, 7, 0, 9).map { "song-$it" },
            anchored.map { it.id }
        )

        val startAtZero = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = songs,
            anchorIndex = 5,
            startAtZero = true,
            seed = 42L
        )
        assertEquals(
            listOf(5, 6, 3, 4, 8, 1, 2, 7, 0, 9).map { "song-$it" },
            startAtZero.map { it.id }
        )

        val clampedHigh = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = songs,
            anchorIndex = 99,
            startAtZero = true,
            seed = 42L
        )
        assertEquals(
            listOf(9, 5, 3, 4, 7, 1, 2, 6, 0, 8).map { "song-$it" },
            clampedHigh.map { it.id }
        )

        val clampedLow = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = songs,
            anchorIndex = -3,
            seed = 42L
        )
        assertEquals(
            listOf(0, 6, 4, 5, 8, 2, 3, 7, 1, 9).map { "song-$it" },
            clampedLow.map { it.id }
        )

        // Size 1000: anchor stays, first entries golden.
        val big = QueueUtils.buildAnchoredShuffleQueueSuspending(
            currentQueue = buildSongs(1_000),
            anchorIndex = 500,
            seed = 42L
        )
        assertEquals("song-500", big[500].id)
        assertEquals(
            listOf(668, 915, 736, 634, 18).map { "song-$it" },
            big.take(5).map { it.id }
        )
        assertEquals(1_000, big.map { it.id }.toSet().size)
    }

    @Nested
    inner class NeighborArtworkUris {

        @Test
        fun `middle index returns the artwork of the previous and next songs`() {
            val queue = songsWithArtwork("art-0", "art-1", "art-2", "art-3", "art-4")

            assertEquals(listOf("art-1", "art-3"), QueueUtils.neighborArtworkUris(queue, index = 2))
        }

        @Test
        fun `first and last index only have one neighbour`() {
            val queue = songsWithArtwork("art-0", "art-1", "art-2")

            assertEquals(listOf("art-1"), QueueUtils.neighborArtworkUris(queue, index = 0))
            assertEquals(listOf("art-1"), QueueUtils.neighborArtworkUris(queue, index = 2))
        }

        @Test
        fun `single song queue has no neighbours`() {
            val queue = songsWithArtwork("art-0")

            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(queue, index = 0))
        }

        @Test
        fun `index outside the queue returns nothing`() {
            val queue = songsWithArtwork("art-0", "art-1", "art-2")

            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(queue, index = -1))
            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(queue, index = 3))
            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(emptyList(), index = 0))
        }

        @Test
        fun `neighbours without artwork are skipped`() {
            val queue = songsWithArtwork(null, "art-1", "  ", "art-3", "")

            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(queue, index = 1))
            assertEquals(emptyList<String>(), QueueUtils.neighborArtworkUris(queue, index = 3))
            assertEquals(listOf("art-1", "art-3"), QueueUtils.neighborArtworkUris(queue, index = 2))
        }

        @Test
        fun `neighbours from the same album are listed once`() {
            val queue = songsWithArtwork("album-a", "current", "album-a")

            assertEquals(listOf("album-a"), QueueUtils.neighborArtworkUris(queue, index = 1))
        }

        @Test
        fun `radius widens the neighbourhood`() {
            val queue = songsWithArtwork("art-0", "art-1", "art-2", "art-3", "art-4")

            assertEquals(
                listOf("art-0", "art-1", "art-3", "art-4"),
                QueueUtils.neighborArtworkUris(queue, index = 2, radius = 2)
            )
        }

        private fun songsWithArtwork(vararg artworkUris: String?): List<Song> =
            buildSongs(artworkUris.size).mapIndexed { index, song ->
                song.copy(albumArtUriString = artworkUris[index])
            }
    }


    @Test
    fun reorderPlan_duplicateCopiesKeepTheirOwnTags() {
        // x queued from playlist p, playlist q and by hand; y twice.
        val currentIds = listOf("x", "x", "x", "y", "y")
        val currentTags = listOf("p", "q", null, null, "p")
        val desiredIds = listOf("y", "x", "x", "y", "x")
        val desiredTags = listOf("p", null, "q", null, "p")

        val moves = CoreEngines.reorderPlan(currentIds, currentTags, desiredIds, desiredTags)
        assertTrue(moves != null)

        val ids = currentIds.toMutableList()
        val tags = currentTags.toMutableList()
        for ((from, to) in moves!!) {
            ids.add(to, ids.removeAt(from))
            tags.add(to, tags.removeAt(from))
        }
        assertEquals(desiredIds, ids)
        assertEquals(desiredTags, tags)

        // Not a pure reorder: no plan, caller rebuilds.
        assertEquals(
            null,
            CoreEngines.reorderPlan(listOf("a", "a"), null, listOf("a", "b"), null)
        )
        assertEquals(
            null,
            CoreEngines.reorderPlan(emptyList(), null, emptyList(), null)
        )
    }

    @Test
    fun playlistIdsLinedUpWith_requiresExactOrder() {
        val entries = listOf("a" to "p", "x" to null, "x" to "p")
        assertEquals(
            listOf("p", null, "p"),
            CoreEngines.playlistIdsLinedUpWith(listOf("a", "x", "x"), entries)
        )
        assertEquals(
            null,
            CoreEngines.playlistIdsLinedUpWith(listOf("x", "a", "x"), entries)
        )
    }

    private fun buildSongs(count: Int): List<Song> = List(count) { index ->
        Song(
            id = "song-$index",
            title = "Song $index",
            artist = "Artist",
            artistId = 1L,
            album = "Album",
            albumId = 1L,
            path = "/tmp/song-$index.mp3",
            contentUriString = "content://solina/song/$index",
            albumArtUriString = null,
            duration = 180_000L,
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100
        )
    }
}
