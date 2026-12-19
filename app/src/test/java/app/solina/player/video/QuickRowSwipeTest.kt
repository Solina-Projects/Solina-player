package app.solina.player.video

import app.solina.player.presentation.screens.shouldCollapseQuickRow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuickRowSwipeTest {
    @Test
    fun `a long swipe reaching the end scrolls and a fresh swipe closes`() {
        assertFalse(shouldCollapseQuickRow(false, false, 120f, 0f, 24f))
        assertFalse(shouldCollapseQuickRow(false, true, 1500f, 0f, 24f))
        assertTrue(shouldCollapseQuickRow(true, true, 35f, 4f, 24f))
    }

    @Test
    fun `taps reverse swipes vertical movement and leaving the edge keep the row open`() {
        assertFalse(shouldCollapseQuickRow(true, true, 3f, 0f, 24f))
        assertFalse(shouldCollapseQuickRow(true, true, -150f, 0f, 24f))
        assertFalse(shouldCollapseQuickRow(true, true, 35f, 100f, 24f))
        assertFalse(shouldCollapseQuickRow(true, false, 70f, 0f, 24f))
    }
}
