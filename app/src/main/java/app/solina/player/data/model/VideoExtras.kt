package app.solina.player.data.model

import kotlinx.serialization.Serializable

/**
 * Extras stored for the video player — bookmarks, favourites, video playlist,
 * external subtitle files, per-video watch progress, and subtitle style.
 * Persisted as JSON in the shared settings DataStore.
 */
@Serializable
data class VideoBookmark(
    val uri: String,
    val positionMs: Long,
    val title: String
)

@Serializable
data class VideoPlaylistEntry(
    val uri: String,
    val title: String
)

@Serializable
data class ExternalVideoSubtitle(
    val videoUri: String,
    val subUri: String,
    val label: String,
    val mimeType: String
)

@Serializable
data class VideoProgressEntry(
    val uri: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long = 0L
) {
    val fraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/**
 * Per-video playback choices remembered across sessions: the subtitle and
 * audio track the user picked, the playback speed, and the gesture-set
 * screen brightness. Restored when the video is (re)opened from the mini
 * player, Home, or the player itself.
 * `subtitleLabel = null` means never set (use the player's default);
 * `subtitleLabel = ""` means the user explicitly turned subtitles off.
 * The other null fields likewise mean "never set, use the default".
 */
@Serializable
data class VideoPlaybackSettings(
    val uri: String,
    val subtitleLabel: String? = null,
    val audioLabel: String? = null,
    val speed: Float? = null,
    val brightness: Float? = null,
    val zoom: Float = 1f,
    val introEndMs: Long = 0L,
    val updatedAtMs: Long = 0L
)

/** Subtitle style (text size / colour / background / edge), persisted per key. */
data class VideoSubtitleStyle(
    val textSizeSp: Float = 20f,
    val textColorArgb: Int = -1, // white
    /** 0 = none, 1 = dark translucent, 2 = solid black. */
    val backgroundMode: Int = 1,
    /** 0 = none, 1 = crisp outline, 2 = drop shadow. */
    val edgeType: Int = 1
)
