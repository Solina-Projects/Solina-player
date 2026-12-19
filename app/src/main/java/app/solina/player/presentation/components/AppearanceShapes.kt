package app.solina.player.presentation.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import app.solina.player.data.preferences.CornerRadii

/**
 * Per-corner radii (round 15, wave 2, C1): turn a [CornerRadii] into
 * the Compose shape the bars and cards actually draw with. Kept here
 * (not in the data layer) so AppearancePreferences stays free of
 * Compose types.
 */
fun CornerRadii.toShape(): RoundedCornerShape = RoundedCornerShape(
    topStart = topStart.dp,
    topEnd = topEnd.dp,
    bottomEnd = bottomEnd.dp,
    bottomStart = bottomStart.dp
)

// Only the two edges facing each other use this radius.
internal const val PlayerBarJoinDp = 5

internal fun CornerRadii.videoBarCorners(docked: Boolean): CornerRadii {
    val bottom = if (docked) PlayerBarJoinDp else 8
    return copy(bottomStartDp = bottom, bottomEndDp = bottom)
}

internal fun CornerRadii.musicBarCorners(docked: Boolean): CornerRadii {
    val top = (topStart + topEnd) / 2
    val bottom = if (docked) PlayerBarJoinDp else (bottomStart + bottomEnd) / 2
    return CornerRadii(top, top, bottom, bottom, linked)
}
