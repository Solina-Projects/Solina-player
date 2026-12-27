package app.solina.player.data.service

object MusicNotificationProvider {
    const val CUSTOM_COMMAND_CLOSE_PLAYER = "app.solina.player.CLOSE_PLAYER"
    const val CUSTOM_COMMAND_TOGGLE_SHUFFLE = "app.solina.player.TOGGLE_SHUFFLE"
    const val CUSTOM_COMMAND_SHUFFLE_ON = "app.solina.player.SHUFFLE_ON"
    const val CUSTOM_COMMAND_SHUFFLE_OFF = "app.solina.player.SHUFFLE_OFF"
    const val CUSTOM_COMMAND_SET_SHUFFLE_STATE = "app.solina.player.SET_SHUFFLE_STATE"
    const val EXTRA_SHUFFLE_ENABLED = "app.solina.player.extra.SHUFFLE_ENABLED"
    const val CUSTOM_COMMAND_CYCLE_REPEAT_MODE = "app.solina.player.CYCLE_REPEAT"
    const val CUSTOM_COMMAND_LIKE = "app.solina.player.LIKE"
    const val CUSTOM_COMMAND_SET_FAVORITE_STATE = "app.solina.player.SET_FAVORITE_STATE"
    const val EXTRA_FAVORITE_ENABLED = "app.solina.player.extra.FAVORITE_ENABLED"
    const val CUSTOM_COMMAND_COUNTED_PLAY = "app.solina.player.COUNTED_PLAY"
    const val CUSTOM_COMMAND_CANCEL_COUNTED_PLAY = "app.solina.player.CANCEL_COUNTED_PLAY"
    const val CUSTOM_COMMAND_SET_SLEEP_TIMER_DURATION = "app.solina.player.SET_SLEEP_TIMER_DURATION"
    const val CUSTOM_COMMAND_SET_SLEEP_TIMER_END_OF_TRACK = "app.solina.player.SET_SLEEP_TIMER_END_OF_TRACK"
    const val CUSTOM_COMMAND_CANCEL_SLEEP_TIMER = "app.solina.player.CANCEL_SLEEP_TIMER"
    const val EXTRA_SLEEP_TIMER_MINUTES = "app.solina.player.extra.SLEEP_TIMER_MINUTES"
    const val EXTRA_END_OF_TRACK_ENABLED = "app.solina.player.extra.END_OF_TRACK_ENABLED"
    // Repeat count (PS Music ideas): play current track N times, then queue.
    const val CUSTOM_COMMAND_SET_REPEAT_COUNT = "app.solina.player.SET_REPEAT_COUNT"
    const val CUSTOM_COMMAND_CANCEL_REPEAT_COUNT = "app.solina.player.CANCEL_REPEAT_COUNT"
    const val EXTRA_REPEAT_COUNT = "app.solina.player.extra.REPEAT_COUNT"
}
