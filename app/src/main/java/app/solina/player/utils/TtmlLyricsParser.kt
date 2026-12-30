package app.solina.player.utils

import app.solina.player.data.rust.CoreEngines

internal object TtmlLyricsParser {

    /**
     * Converts TTML to enhanced LRC via the Rust text engine, the sole TTML
     * path. Returns null when the native engine is unavailable or rejects
     * the document (the existing failure contract for callers).
     */
    fun parseToEnhancedLrc(ttmlText: String): String? =
        CoreEngines.ttmlToLrc(ttmlText)?.takeIf { it.isNotBlank() }
}
