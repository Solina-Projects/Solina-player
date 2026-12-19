package app.solina.player.presentation.components

import app.solina.player.data.preferences.CornerRadii
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PlayerBarCornersTest {
    private val custom = CornerRadii(16, 24, 10, 14, linked = false)

    @Test
    fun `only the two lower player corners join navigation at five dp`() {
        assertEquals(5, PlayerBarJoinDp)
        assertEquals(CornerRadii(16, 24, 5, 5, false), custom.videoBarCorners(true))
        assertEquals(CornerRadii(20, 20, 5, 5, false), custom.musicBarCorners(true))
    }

    @Test
    fun `without bottom navigation the bars keep their standalone shapes`() {
        assertEquals(CornerRadii(16, 24, 8, 8, false), custom.videoBarCorners(false))
        assertEquals(CornerRadii(20, 20, 12, 12, false), custom.musicBarCorners(false))
    }
}
