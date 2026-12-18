package app.solina.player.presentation.utils

/** No requested timestamp means the user's automatic resume preference applies. */
internal fun requestedVideoStart(startMs: Long, alreadyApplied: Boolean): Long? =
    startMs.takeIf { it >= 0L && !alreadyApplied }

/** Keep the clock of the playing item when opening full screen, even for long queues. */
internal fun videoQueueForPlayer(uri: String, playing: List<String>, fallback: List<String>): List<String> =
    when (uri) {
        in playing -> playing
        in fallback -> fallback
        else -> listOf(uri)
    }
