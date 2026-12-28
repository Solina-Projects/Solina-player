package app.solina.player.presentation.library

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SortSheetConfigTest {

    private val methods = listOf("title", "artist", "album", "genre", "bitrate")
    private val defaultDisabled = setOf("genre", "bitrate")

    @Test
    fun `first run enables kept methods and disables opt-in methods`() {
        val entries = SortSheetConfig.resolve(methods, defaultDisabled, stored = null)

        assertEquals(
            listOf(
                SortSheetEntry("title", true),
                SortSheetEntry("artist", true),
                SortSheetEntry("album", true),
                SortSheetEntry("genre", false),
                SortSheetEntry("bitrate", false)
            ),
            entries
        )
    }

    @Test
    fun `stored order and enabled set round trip`() {
        val stored = "album=1,title=1,genre=1,artist=0,bitrate=0"
        val entries = SortSheetConfig.resolve(methods, defaultDisabled, stored)

        assertEquals(stored, SortSheetConfig.encode(entries))
    }

    @Test
    fun `unknown and duplicate stored keys are dropped and new methods appended`() {
        val entries = SortSheetConfig.resolve(
            methods,
            defaultDisabled,
            stored = "artist=1,removed_method=1,artist=0,title=0"
        )

        // album is new and enabled by default, so it joins the enabled section;
        // genre/bitrate are new opt-ins and land in the disabled section.
        assertEquals(
            listOf(
                SortSheetEntry("artist", true),
                SortSheetEntry("album", true),
                SortSheetEntry("title", false),
                SortSheetEntry("genre", false),
                SortSheetEntry("bitrate", false)
            ),
            entries
        )
    }

    @Test
    fun `at least one method stays enabled`() {
        val allDisabled = SortSheetConfig.resolve(
            methods,
            defaultDisabled,
            stored = "title=0,artist=0,album=0,genre=0,bitrate=0"
        )
        assertEquals(listOf("title"), allDisabled.filter { it.enabled }.map { it.methodKey })

        val single = listOf(SortSheetEntry("title", true), SortSheetEntry("genre", false))
        assertEquals(single, SortSheetConfig.toggle(single, "title"))
    }

    @Test
    fun `toggle moves method to the end of its new section`() {
        val entries = SortSheetConfig.resolve(methods, defaultDisabled, stored = null)

        val genreOn = SortSheetConfig.toggle(entries, "genre")
        assertEquals(
            listOf("title", "artist", "album", "genre"),
            genreOn.filter { it.enabled }.map { it.methodKey }
        )
        assertEquals(listOf("bitrate"), genreOn.filter { !it.enabled }.map { it.methodKey })

        val titleOff = SortSheetConfig.toggle(genreOn, "title")
        assertEquals(
            listOf("artist", "album", "genre"),
            titleOff.filter { it.enabled }.map { it.methodKey }
        )
        assertEquals(
            listOf("bitrate", "title"),
            titleOff.filter { !it.enabled }.map { it.methodKey }
        )
    }

    @Test
    fun `move swaps within a section and stops at section edges`() {
        val entries = SortSheetConfig.resolve(methods, defaultDisabled, stored = null)

        assertEquals(
            listOf("artist", "title", "album"),
            SortSheetConfig.move(entries, "title", +1)
                .filter { it.enabled }.map { it.methodKey }
        )
        assertEquals(
            listOf("title", "album", "artist"),
            SortSheetConfig.move(entries, "artist", +1)
                .filter { it.enabled }.map { it.methodKey }
        )
        // Edges: first enabled cannot go up, last enabled cannot cross into disabled,
        // first disabled cannot cross into enabled.
        assertEquals(entries, SortSheetConfig.move(entries, "title", -1))
        assertEquals(entries, SortSheetConfig.move(entries, "album", +1))
        assertEquals(entries, SortSheetConfig.move(entries, "genre", -1))
        assertEquals(
            listOf("bitrate", "genre"),
            SortSheetConfig.move(entries, "genre", +1)
                .filter { !it.enabled }.map { it.methodKey }
        )
    }
}
