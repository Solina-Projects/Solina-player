package app.solina.player.data.service

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.solina.player.data.service.player.DualPlayerEngine
import timber.log.Timber

/**
 * Repeat count (PS Music ideas): play the current track a chosen number
 * of times in total, then continue with the queue.
 *
 * Enforced inside MusicService like the sleep timer's counted play, but
 * where counted play pauses at the end, this one hands playback back to
 * the queue: repeat-one with crossfade suppressed (each loop is then a
 * countable REPEAT transition), and on the final play the previous
 * repeat mode is restored before the track ends, so the next queue
 * item follows naturally.
 */
internal class RepeatCountController(
    private val engine: DualPlayerEngine,
    private val session: RepeatCountSession,
    private val sessionPlayer: () -> Player
) {
    private var repeatModeBeforeCount: Int? = null

    fun start(totalPlays: Int) {
        val player = sessionPlayer()
        val songId = player.currentMediaItem?.mediaId ?: return
        val total = totalPlays.coerceIn(2, MAX_REPEAT_COUNT)
        stop(restoreRepeatMode = true)
        repeatModeBeforeCount = player.repeatMode
        session.setRepeatCount(
            RepeatCountSession.RepeatCount(songId = songId, total = total, playsStarted = 1)
        )
        engine.setRepeatCountSuppressCrossfade(true)
        player.repeatMode = Player.REPEAT_MODE_ONE
        Timber.tag(TAG).d("Repeat count started: %d plays of mediaId=%s", total, songId)
    }

    fun stop(restoreRepeatMode: Boolean = true) {
        if (session.repeatCount.value == null) return
        val previousRepeatMode = repeatModeBeforeCount
        session.setRepeatCount(null)
        repeatModeBeforeCount = null
        engine.setRepeatCountSuppressCrossfade(false)
        if (restoreRepeatMode && previousRepeatMode != null) {
            sessionPlayer().repeatMode = previousRepeatMode
        }
    }

    fun release() {
        stop(restoreRepeatMode = false)
    }

    // Player events, forwarded from MusicService's session-player listener.

    fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val count = session.repeatCount.value ?: return
        val newSongId = mediaItem?.mediaId
        when {
            // Queue moved on to another copy of the same song after the
            // final play: the count is finished, clear the state.
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                count.playsStarted >= count.total -> {
                session.setRepeatCount(null)
                engine.setRepeatCountSuppressCrossfade(false)
            }
            newSongId != count.songId -> {
                // The user skipped away (or the queue moved on after the
                // final play): the count is done either way.
                Timber.tag(TAG).d("Repeat count ended by song change to %s", newSongId)
                stop(restoreRepeatMode = true)
            }
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> {
                val playsStarted = count.playsStarted + 1
                if (playsStarted >= count.total) {
                    // Final play just started: restore the previous
                    // repeat mode now so the queue continues when this
                    // play ends, and let crossfade back in for the
                    // hand-over to the next track.
                    Timber.tag(TAG).d(
                        "Repeat count final play %d of %d; queue continues after it",
                        playsStarted, count.total
                    )
                    session.setRepeatCount(count.copy(playsStarted = playsStarted))
                    val previousRepeatMode = repeatModeBeforeCount
                    repeatModeBeforeCount = null
                    engine.setRepeatCountSuppressCrossfade(false)
                    if (previousRepeatMode != null &&
                        previousRepeatMode != Player.REPEAT_MODE_ONE
                    ) {
                        sessionPlayer().repeatMode = previousRepeatMode
                    } else if (previousRepeatMode == null) {
                        sessionPlayer().repeatMode = Player.REPEAT_MODE_OFF
                    }
                    // Keep the state visible until the track actually
                    // changes; onMediaItemTransition clears it then.
                    // If the previous mode was repeat-one, the user
                    // asked for endless repeat anyway, so clear now.
                    if (previousRepeatMode == Player.REPEAT_MODE_ONE) {
                        session.setRepeatCount(null)
                    }
                } else {
                    session.setRepeatCount(count.copy(playsStarted = playsStarted))
                }
            }
        }
    }

    fun onRepeatModeChanged(repeatMode: Int) {
        // The user chose another repeat mode mid-count: accept it
        // instead of fighting back. Our own restore on the final play
        // also lands here, but by then the count is finishing and the
        // song-change transition clears the state.
        val count = session.repeatCount.value ?: return
        if (repeatMode != Player.REPEAT_MODE_ONE &&
            count.playsStarted < count.total
        ) {
            Timber.tag(TAG).d("Repeat count cancelled by repeat-mode change")
            stop(restoreRepeatMode = false)
        }
    }

    private companion object {
        const val TAG = "RepeatCountController"
        const val MAX_REPEAT_COUNT = 99
    }
}
