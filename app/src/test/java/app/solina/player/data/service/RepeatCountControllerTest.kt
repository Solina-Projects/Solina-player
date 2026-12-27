package app.solina.player.data.service

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.solina.player.data.service.player.DualPlayerEngine
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Repeat count (PS Music ideas): N plays in total, then the queue continues. */
class RepeatCountControllerTest {

    private lateinit var player: Player
    private lateinit var engine: DualPlayerEngine
    private lateinit var session: RepeatCountSession
    private lateinit var controller: RepeatCountController
    private var repeatMode = Player.REPEAT_MODE_OFF

    private fun mediaItem(id: String): MediaItem =
        MediaItem.Builder().setMediaId(id).build()

    @BeforeEach
    fun setUp() {
        player = mockk(relaxed = true)
        engine = mockk(relaxed = true)
        session = RepeatCountSession()
        repeatMode = Player.REPEAT_MODE_OFF
        every { player.currentMediaItem } returns mediaItem("song-1")
        every { player.repeatMode } answers { repeatMode }
        every { player.repeatMode = any() } answers { repeatMode = firstArg() }
        every { engine.setRepeatCountSuppressCrossfade(any()) } just runs
        controller = RepeatCountController(
            engine = engine,
            session = session,
            sessionPlayer = { player }
        )
    }

    @Test
    fun start_setsRepeatOneAndSuppressesCrossfade() {
        controller.start(3)

        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)
        assertEquals(3, session.repeatCount.value?.total)
        assertEquals(1, session.repeatCount.value?.playsStarted)
        verify { engine.setRepeatCountSuppressCrossfade(true) }
    }

    @Test
    fun finalPlay_restoresPreviousRepeatModeSoQueueContinues() {
        controller.start(3)
        controller.onMediaItemTransition(
            mediaItem("song-1"),
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        )
        assertEquals(2, session.repeatCount.value?.playsStarted)
        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)

        controller.onMediaItemTransition(
            mediaItem("song-1"),
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        )
        // Third (final) play: repeat mode restored before it ends.
        assertEquals(3, session.repeatCount.value?.playsStarted)
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)
        verify { engine.setRepeatCountSuppressCrossfade(false) }

        // Queue moves on: state clears.
        controller.onMediaItemTransition(
            mediaItem("song-2"),
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        )
        assertNull(session.repeatCount.value)
    }

    @Test
    fun skipAway_cancelsCountAndRestoresRepeatMode() {
        repeatMode = Player.REPEAT_MODE_ALL
        controller.start(5)
        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)

        controller.onMediaItemTransition(
            mediaItem("song-2"),
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        )

        assertNull(session.repeatCount.value)
        assertEquals(Player.REPEAT_MODE_ALL, repeatMode)
    }

    @Test
    fun userRepeatModeChangeMidCount_cancelsCount() {
        controller.start(3)
        controller.onRepeatModeChanged(Player.REPEAT_MODE_ALL)

        assertNull(session.repeatCount.value)
    }
}
