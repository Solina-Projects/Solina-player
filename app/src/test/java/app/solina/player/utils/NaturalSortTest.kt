package app.solina.player.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NaturalSortTest {

    @Test
    fun `numbers sort by value in latin persian and arabic digits`() {
        val values = listOf("Track 1001", "Track 10", "Track 2", "Track ۲۱", "Track ٣")
        assertEquals(
            listOf("Track 2", "Track ٣", "Track 10", "Track ۲۱", "Track 1001"),
            values.sortedBy(NaturalSort::key)
        )
    }

    @Test
    fun `leading symbols do not cluster before letters`() {
        val values = listOf("[Zulu]", "(Alpha)", "«Beta»", "2nd Song", "Alpha")
        assertEquals(
            listOf("2nd Song", "(Alpha)", "Alpha", "«Beta»", "[Zulu]"),
            values.sortedBy(NaturalSort::key)
        )
    }

    @Test
    fun `persian titles follow persian alphabet`() {
        val values = listOf("یاد", "گفتگو", "کتاب", "چشم", "پدر", "بابا", "آسمان", "ژاله", "زندگی")
        assertEquals(
            listOf("آسمان", "بابا", "پدر", "چشم", "زندگی", "ژاله", "کتاب", "گفتگو", "یاد"),
            values.sortedBy(NaturalSort::key)
        )
    }

    @Test
    fun `arabic variants fold to persian letters`() {
        assertEquals(NaturalSort.key("کتاب یک"), NaturalSort.key("كتاب يك"))
        assertEquals(NaturalSort.key("مدرسه"), NaturalSort.key("مدرسة"))
        assertEquals(NaturalSort.searchText("كتاب يك"), NaturalSort.searchText("کتاب یک"))
    }

    @Test
    fun `latin case and accents fold`() {
        assertEquals(NaturalSort.key("Éclair"), NaturalSort.key("eclair"))
        assertTrue(NaturalSort.key("apple") < NaturalSort.key("Banana"))
    }

    @Test
    fun `unknown values use the last key`() {
        assertEquals(NaturalSort.UNKNOWN_KEY, NaturalSort.key("<unknown>"))
        assertEquals(NaturalSort.UNKNOWN_KEY, NaturalSort.key("Unknown Artist"))
        assertTrue(NaturalSort.key("Zulu") < NaturalSort.key("Unknown Album"))
    }

    @Test
    fun `folder and file name keys use final path segments`() {
        assertTrue(
            NaturalSort.folderKey("/storage/Music/alpha 2") <
                NaturalSort.folderKey("/storage/Music/alpha 10")
        )
        assertTrue(
            NaturalSort.fileNameKey("/storage/Music/Track 2.mp3") <
                NaturalSort.fileNameKey("/storage/Music/Track 10.mp3")
        )
    }
}
