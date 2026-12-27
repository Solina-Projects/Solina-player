package app.solina.player.presentation.components.subcomps

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI

class PlayingEqIconTest {

    @Test
    fun `every bar travels through most of the icon height while playing`() {
        repeat(3) { barIndex ->
            val heights = (0..720).map { step ->
                playingEqBarHeightFraction(
                    barIndex = barIndex,
                    phase = (step / 720f) * (2f * PI.toFloat()),
                    activity = 1f
                )
            }
            assertTrue(
                heights.max() - heights.min() > 0.75f,
                "bar $barIndex travel was ${heights.max() - heights.min()}"
            )
            assertTrue(heights.max() > 0.95f)
            assertTrue(heights.min() < 0.20f)
        }
    }

    @Test
    fun `bars are not all at the same height during playback`() {
        val heights = List(3) { barIndex ->
            playingEqBarHeightFraction(
                barIndex = barIndex,
                phase = 0.7f,
                activity = 1f
            )
        }
        assertTrue(heights.max() - heights.min() > 0.35f)
    }

    @Test
    fun `paused bars settle low and visible`() {
        val heights = List(3) { barIndex ->
            playingEqBarHeightFraction(
                barIndex = barIndex,
                phase = 2.4f,
                activity = 0f
            )
        }
        assertEquals(listOf(0.30f, 0.18f, 0.24f), heights)
        assertTrue(heights.all { it in 0.12f..0.30f })
    }
}
