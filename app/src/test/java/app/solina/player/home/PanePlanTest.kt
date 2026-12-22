package app.solina.player.home

import app.solina.player.presentation.utils.DividerBounds
import app.solina.player.presentation.utils.PanePlan
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PanePlanTest {
    @Test fun narrowAndShortWindowsStaySingle() {
        assertNull(PanePlan.resolve(390, 844, false, null))
        assertNull(PanePlan.resolve(719, 1024, true, null))
        assertNull(PanePlan.resolve(1000, 209, true, null))
    }

    @Test fun landscapeAndTabletKeepBothPanesUsable() {
        for (width in 720..1800) {
            val plan = requireNotNull(PanePlan.resolve(width, 300, true, null))
            assertTrue(plan.sideBySide)
            assertTrue(plan.first in 340..520)
            assertTrue(width - plan.first - plan.gap >= 360)
        }
    }

    @Test fun offCenterBookFoldMirrorsStartInPersian() {
        val hinge = DividerBounds(true, 370, 390)
        val left = requireNotNull(PanePlan.resolve(840, 620, false, hinge))
        val right = requireNotNull(PanePlan.resolve(840, 620, true, hinge))
        assertEquals(364, left.first)
        assertEquals(444, right.first)
        assertEquals(32, right.gap)
        assertEquals(840, left.first + left.gap + right.first)
    }

    @Test fun tabletopSplitsVerticallyAndRejectsCrampedPanes() {
        val hinge = DividerBounds(false, 260, 260)
        assertEquals(PanePlan(false, 254, 12), PanePlan.resolve(694, 590, true, hinge))
        assertNull(PanePlan.resolve(694, 390, false, hinge))
        assertNull(PanePlan.resolve(810, 600, true, DividerBounds(true, 230, 245)))
    }
}
