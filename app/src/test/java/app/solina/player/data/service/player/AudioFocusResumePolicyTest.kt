package app.solina.player.data.service.player

import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AudioFocusResumePolicyTest {

    @Test
    fun transientFocusLoss_doesNotResumeWhenPlaybackWasAlreadyPaused() {
        val shouldResume = shouldResumeAfterTransientAudioFocusLoss(
            masterPlayWhenReady = false,
            masterIsPlaying = false,
            transitionRunning = false,
            auxiliaryPlayWhenReady = false,
            auxiliaryIsPlaying = false
        )

        assertThat(shouldResume).isFalse()
    }

    @Test
    fun transientFocusLoss_resumesWhenMasterWasPlaying() {
        val shouldResume = shouldResumeAfterTransientAudioFocusLoss(
            masterPlayWhenReady = true,
            masterIsPlaying = false,
            transitionRunning = false,
            auxiliaryPlayWhenReady = false,
            auxiliaryIsPlaying = false
        )

        assertThat(shouldResume).isTrue()
    }

    @Test
    fun transientFocusLoss_resumesWhenAuxiliaryTransitionWasPlaying() {
        val shouldResume = shouldResumeAfterTransientAudioFocusLoss(
            masterPlayWhenReady = false,
            masterIsPlaying = false,
            transitionRunning = true,
            auxiliaryPlayWhenReady = false,
            auxiliaryIsPlaying = true
        )

        assertThat(shouldResume).isTrue()
    }

    @Test
    fun transientFocusLoss_ignoresPausedAuxiliaryOutsideTransition() {
        val shouldResume = shouldResumeAfterTransientAudioFocusLoss(
            masterPlayWhenReady = false,
            masterIsPlaying = false,
            transitionRunning = false,
            auxiliaryPlayWhenReady = true,
            auxiliaryIsPlaying = true
        )

        assertThat(shouldResume).isFalse()
    }

    // Keep playing during camera (PS Music ideas).

    @Test
    fun cameraTransientLoss_keepsPlayingWhenEnabled() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                keepPlayingDuringCamera = true,
                audioMode = AudioManager.MODE_NORMAL
            )
        ).isFalse()
    }

    @Test
    fun cameraTransientLoss_pausesWhenDisabled() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                keepPlayingDuringCamera = false,
                audioMode = AudioManager.MODE_NORMAL
            )
        ).isTrue()
    }

    @Test
    fun permanentLoss_alwaysPauses() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS,
                keepPlayingDuringCamera = true,
                audioMode = AudioManager.MODE_NORMAL
            )
        ).isTrue()
    }

    @Test
    fun callTransientLoss_pausesEvenWhenCameraModeOn() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                keepPlayingDuringCamera = true,
                audioMode = AudioManager.MODE_IN_CALL
            )
        ).isTrue()
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                keepPlayingDuringCamera = true,
                audioMode = AudioManager.MODE_RINGTONE
            )
        ).isTrue()
    }

    @Test
    fun alarmTransientLoss_pausesEvenWhenCameraModeOn() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                keepPlayingDuringCamera = true,
                audioMode = AudioManager.MODE_NORMAL,
                alarmOrCallPlaybackActive = true
            )
        ).isTrue()
    }

    @Test
    fun ducking_neverPauses() {
        assertThat(
            shouldPauseForAudioFocusLoss(
                focusChange = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                keepPlayingDuringCamera = false,
                audioMode = AudioManager.MODE_NORMAL
            )
        ).isFalse()
    }
}
