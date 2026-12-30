package app.solina.player.presentation.viewmodel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PlaylistTagPoolTest {

    @Test
    fun `untagged copy of a playlist song stays untagged after a rebuild`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("a" to "p", "x" to "p", "b" to "p", "x" to null),
            consume = null,
            requests = listOf("x", "x")
        )

        assertEquals(listOf("p", null), tags)
    }

    @Test
    fun `tag goes to the first rebuilt copy even when an untagged copy sat ahead in the player`() {
        // A rebuild that keeps only one copy of the song keeps the tagged one.
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to null, "a" to "p", "x" to "p"),
            consume = null,
            requests = listOf("x")
        )

        assertEquals(listOf("p"), tags)
    }

    @Test
    fun `preserved current entry's tag is not handed to its duplicate`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to "p", "a" to "p", "x" to null),
            consume = "x" to "p",
            requests = listOf("x")
        )

        assertEquals(listOf(null), tags)
    }

    @Test
    fun `preserved untagged current entry leaves the playlist copy its tag`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to "p", "x" to null),
            consume = "x" to null,
            requests = listOf("x")
        )

        assertEquals(listOf("p"), tags)
    }

    @Test
    fun `song missing from the player gets no tag`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("a" to "p"),
            consume = null,
            requests = listOf("z")
        )

        assertEquals(listOf(null), tags)
    }

    @Test
    fun `every copy of a song queued from the playlist keeps its tag`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to "p", "x" to "p"),
            consume = null,
            requests = listOf("x", "x", "x")
        )

        assertEquals(listOf("p", "p", null), tags)
    }

    @Test
    fun `distinct tags hand out in entry order and consume removes the first match`() {
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to "p", "x" to "q", "x" to "p"),
            consume = "x" to "p",
            requests = listOf("x", "x", "x")
        )

        assertEquals(listOf("q", "p", null), tags)
    }

    @Test
    fun `kept position receives no hand-out`() {
        // The kept untagged copy sits at index 0; the duplicate after it
        // still gets the playlist tag.
        val tags = PlaylistTagPool.assign(
            entries = listOf("x" to "p", "x" to null),
            consume = "x" to null,
            requests = listOf("x", "x"),
            skipIndex = 0
        )

        assertEquals(listOf(null, "p"), tags)
    }
}
