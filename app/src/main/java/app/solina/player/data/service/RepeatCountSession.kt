package app.solina.player.data.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide repeat-count state (PS Music ideas). [RepeatCountController]
 * inside MusicService is the only writer, because only the service can
 * count loops while the UI is gone; the UI mirrors it from here.
 */
@Singleton
class RepeatCountSession @Inject constructor() {

    /**
     * The current track plays [total] times in total; [playsStarted] is
     * the play now in progress (1-based). After the final play the queue
     * continues normally.
     */
    data class RepeatCount(
        val songId: String,
        val total: Int,
        val playsStarted: Int
    )

    private val _repeatCount = MutableStateFlow<RepeatCount?>(null)
    val repeatCount: StateFlow<RepeatCount?> = _repeatCount.asStateFlow()

    internal fun setRepeatCount(repeatCount: RepeatCount?) {
        _repeatCount.value = repeatCount
    }
}
