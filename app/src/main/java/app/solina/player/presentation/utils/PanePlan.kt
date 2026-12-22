package app.solina.player.presentation.utils

internal data class DividerBounds(val vertical: Boolean, val start: Int, val end: Int)
internal data class PanePlan(val sideBySide: Boolean, val first: Int, val gap: Int) {
    companion object {
        /** Distances in dp, relative to the feed after navigation and system insets. */
        fun resolve(width: Int, height: Int, rtl: Boolean, fold: DividerBounds?): PanePlan? {
            if (fold != null) {
                val span = if (fold.vertical) width else height
                val before = fold.start - 6
                val after = span - fold.end - 6
                val minimum = if (fold.vertical) 320 else 176
                if (before < minimum || after < minimum) return null
                return PanePlan(fold.vertical, if (fold.vertical && rtl) after else before,
                    fold.end - fold.start + 12)
            }
            if (width < 720 || height < 210) return null
            return PanePlan(true, (width * .44f).toInt().coerceIn(340, 520), 12)
        }
    }
}
