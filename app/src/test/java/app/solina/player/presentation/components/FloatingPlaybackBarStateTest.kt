package app.solina.player.presentation.components

import app.solina.player.data.preferences.LastPlaybackKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FloatingPlaybackBarStateTest {

    @Test
    fun `stopping music keeps music instead of reverting to older video`() {
        assertEquals(
            LastPlaybackKind.MUSIC,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.MUSIC,
                musicResumeAtMs = 2_000L,
                videoResumeAtMs = 1_000L
            )
        )
    }

    @Test
    fun `stopping video keeps video instead of reverting to older music`() {
        assertEquals(
            LastPlaybackKind.VIDEO,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.VIDEO,
                musicResumeAtMs = 1_000L,
                videoResumeAtMs = 2_000L
            )
        )
    }

    @Test
    fun `actively playing media wins over persisted last kind`() {
        assertEquals(
            LastPlaybackKind.MUSIC,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = true,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.VIDEO,
                musicResumeAtMs = 1_000L,
                videoResumeAtMs = 2_000L
            )
        )
        assertEquals(
            LastPlaybackKind.VIDEO,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = true,
                lastPlaybackKind = LastPlaybackKind.MUSIC,
                musicResumeAtMs = 2_000L,
                videoResumeAtMs = 1_000L
            )
        )
    }

    @Test
    fun `legacy installs fall back to newest resume timestamp`() {
        assertEquals(
            LastPlaybackKind.MUSIC,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = null,
                musicResumeAtMs = 3_000L,
                videoResumeAtMs = 2_000L
            )
        )
        assertEquals(
            LastPlaybackKind.VIDEO,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = null,
                musicResumeAtMs = 2_000L,
                videoResumeAtMs = 3_000L
            )
        )
    }

    @Test
    fun `missing preferred content falls back to the other kind`() {
        assertEquals(
            LastPlaybackKind.VIDEO,
            resolveFloatingPlaybackKind(
                hasMusic = false,
                hasVideo = true,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.MUSIC,
                musicResumeAtMs = 3_000L,
                videoResumeAtMs = 2_000L
            )
        )
        assertEquals(
            LastPlaybackKind.MUSIC,
            resolveFloatingPlaybackKind(
                hasMusic = true,
                hasVideo = false,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.VIDEO,
                musicResumeAtMs = 2_000L,
                videoResumeAtMs = 3_000L
            )
        )
        assertNull(
            resolveFloatingPlaybackKind(
                hasMusic = false,
                hasVideo = false,
                isMusicPlaying = false,
                isVideoPlaying = false,
                lastPlaybackKind = LastPlaybackKind.MUSIC,
                musicResumeAtMs = 3_000L,
                videoResumeAtMs = 2_000L
            )
        )
    }
}
