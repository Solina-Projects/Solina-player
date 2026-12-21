package app.solina.player.video

import app.solina.player.data.media.StudyCaptions
import app.solina.player.data.model.EpisodeOrder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class StudyTest {
    @Test fun timingAndTags() {
        val cues = StudyCaptions.parse("WEBVTT\n\n00:03.050 --> 00:04.000 align:start\n<b>ب</b>\n\n1\n00:00:01,000 --> 00:00:02,000\nالف")
        assertNull(StudyCaptions.at(cues, 999))
        assertEquals("الف", StudyCaptions.at(cues, 1000)?.text)
        assertNull(StudyCaptions.at(cues, 2000))
        assertEquals("ب", StudyCaptions.at(cues, 3050)?.text)
        assertNull(StudyCaptions.at(cues, 4000))
        assertEquals(0, StudyCaptions.parse("00:05.000 --> 00:01.000\nx").size)
    }
    @Test fun episodeNames() {
        assertEquals("show" to 20003, EpisodeOrder.key("Show.S02E03.mkv"))
        assertEquals("show" to 10012, EpisodeOrder.key("Show 1x12"))
        assertEquals("سریال" to 10002, EpisodeOrder.key("سریال قسمت ۲"))
        assertNull(EpisodeOrder.key("Movie 2025 1920x1080"))
    }
}
