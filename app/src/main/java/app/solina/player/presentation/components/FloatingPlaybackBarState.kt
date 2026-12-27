package app.solina.player.presentation.components

import app.solina.player.data.preferences.LastPlaybackKind

/**
 * Chooses the one media item shown by the global floating playback bar.
 *
 * Actively playing media wins. When everything is paused/stopped, the
 * explicitly persisted last-played kind wins so stopping music cannot
 * resurrect an older video (or vice versa). Resume timestamps are only a
 * migration fallback for installs created before [LastPlaybackKind] was
 * persisted. If the preferred kind no longer has resumable content, the
 * other kind is used instead of leaving the bar empty.
 */
internal fun resolveFloatingPlaybackKind(
    hasMusic: Boolean,
    hasVideo: Boolean,
    isMusicPlaying: Boolean,
    isVideoPlaying: Boolean,
    lastPlaybackKind: LastPlaybackKind?,
    musicResumeAtMs: Long,
    videoResumeAtMs: Long
): LastPlaybackKind? {
    if (!hasMusic && !hasVideo) return null
    if (!hasMusic) return LastPlaybackKind.VIDEO
    if (!hasVideo) return LastPlaybackKind.MUSIC

    if (isMusicPlaying && !isVideoPlaying) return LastPlaybackKind.MUSIC
    if (isVideoPlaying && !isMusicPlaying) return LastPlaybackKind.VIDEO

    // Both playing should be prevented by audio focus. If it happens, the
    // persisted last-started kind is still the least surprising choice.
    // The same branch is the normal both-paused case.
    lastPlaybackKind?.let { return it }

    return when {
        musicResumeAtMs > videoResumeAtMs -> LastPlaybackKind.MUSIC
        videoResumeAtMs > musicResumeAtMs -> LastPlaybackKind.VIDEO
        // Legacy installs with no usable ordering information: keep the
        // Home monitor's historical tie-break instead of flipping bars
        // between recompositions or restarts.
        else -> LastPlaybackKind.MUSIC
    }
}
