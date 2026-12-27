package app.solina.player.presentation.components

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class WavySeekbarPhaseTest {

    @Test
    fun `phase travels by real elapsed frame time and wraps at one wavelength`() {
        // 30 dp/s over a 30 dp wavelength: half a second is half a wavelength.
        assertEquals(15f, advanceWavySeekbarPhasePx(0f, 500L, 30f, 30f), 0.001f)
        // A full second wraps back to the start instead of growing forever.
        assertEquals(0f, advanceWavySeekbarPhasePx(0f, 1_000L, 30f, 30f), 0.001f)
        // No elapsed time, no movement (paused frames must not drift the wave).
        assertEquals(7f, advanceWavySeekbarPhasePx(7f, 0L, 30f, 30f), 0.001f)
    }

    @Test
    fun `wave shape visibly moves as the phase travels`() {
        val wavelength = 30f
        val amplitude = 4.5f
        val offsets = (0..8).map { step ->
            val phase = advanceWavySeekbarPhasePx(0f, step * 125L, 30f, wavelength)
            wavySeekbarYOffsetPx(xPx = 10f, phasePx = phase, wavelengthPx = wavelength, amplitudePx = amplitude)
        }
        // Over one second the same point on the track must rise and fall through
        // nearly the full amplitude, not stand still.
        val travel = (offsets.max() - offsets.min())
        assertTrue(travel > amplitude * 1.8f, "wave travel was $travel")
        assertTrue(offsets.zipWithNext().any { (a, b) -> abs(a - b) > 1f })
    }

    @Test
    fun `activity grows on play and settles flat on pause`() {
        var activity = 0f
        repeat(30) { activity = moveWavySeekbarActivity(activity, 1f, 16L) }
        assertEquals(1f, activity, 0.001f)

        repeat(30) { activity = moveWavySeekbarActivity(activity, 0f, 16L) }
        assertEquals(0f, activity, 0.001f)
    }
}
