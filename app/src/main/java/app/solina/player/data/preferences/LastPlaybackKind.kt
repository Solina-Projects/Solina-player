package app.solina.player.data.preferences

/**
 * Which playback surface the user used most recently.
 *
 * This is deliberately separate from the music/video resume records: a
 * short or finished video may not qualify for a resume entry, and a song
 * may be selected without reaching a periodic resume save, but either one
 * is still the media that belongs on the floating bar when playback stops.
 */
enum class LastPlaybackKind(val storageKey: String) {
    MUSIC("music"),
    VIDEO("video");

    companion object {
        fun fromStorageKey(value: String?): LastPlaybackKind? =
            entries.firstOrNull { it.storageKey == value }
    }
}
