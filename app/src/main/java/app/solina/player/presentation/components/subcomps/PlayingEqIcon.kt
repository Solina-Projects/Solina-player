package app.solina.player.presentation.components.subcomps

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.PI
import kotlin.math.sin

/**
 * Height of one EQ bar as a fraction of the icon height.
 *
 * Kept as a pure function so the bounce amplitude can be unit-tested
 * without a device. While [activity] is 1, every bar travels through most
 * of the icon height; at 0 it settles to a short, still-visible bar.
 */
internal fun playingEqBarHeightFraction(
    barIndex: Int,
    phase: Float,
    activity: Float,
    minHeightFraction: Float = 0.12f,
    maxHeightFraction: Float = 1.0f
): Float {
    val speed = 1f + barIndex * 0.72f
    val shift = barIndex * 1.35f
    val wave = (sin(phase * speed + shift) + 1f) * 0.5f
    // Smoothstep keeps the ends of the bounce from looking mechanical
    // while preserving the full travel between min and max.
    val eased = wave * wave * (3f - 2f * wave)
    val playingHeight = minHeightFraction +
        (maxHeightFraction - minHeightFraction) * eased
    val settledHeight = when (barIndex % 3) {
        0 -> 0.30f
        1 -> 0.18f
        else -> 0.24f
    }.coerceIn(minHeightFraction, maxHeightFraction)
    val clampedActivity = activity.coerceIn(0f, 1f)
    return settledHeight + (playingHeight - settledHeight) * clampedActivity
}

/**
 * Animated equalizer for the currently playing song row.
 *
 * The phase is advanced from real frame timestamps with [withFrameNanos],
 * not from an [androidx.compose.animation.core.Animatable] tween. The old
 * tween loop could appear frozen on the user's phone even though the code
 * contained an animation; frame time is the same clock that is drawing
 * the row, so if frames are being rendered the bars necessarily move.
 * Bars are bottom-anchored, making the up/down travel unmistakable.
 */
@Composable
fun PlayingEqIcon(
    modifier: Modifier = Modifier,
    color: Color,
    isPlaying: Boolean = true,
    bars: Int = 3,
    minHeightFraction: Float = 0.12f,
    maxHeightFraction: Float = 1.0f,
    phaseDurationMillis: Int = 900,
    gapFraction: Float = 0.42f
) {
    var phase by remember { mutableFloatStateOf(0f) }
    var activity by remember {
        mutableFloatStateOf(if (isPlaying) 1f else 0f)
    }

    LaunchedEffect(isPlaying, phaseDurationMillis) {
        var lastFrameNanos = withFrameNanos { it }
        while (true) {
            val frameNanos = withFrameNanos { it }
            val deltaMillis = ((frameNanos - lastFrameNanos) / 1_000_000f)
                .coerceIn(0f, 100f)
            lastFrameNanos = frameNanos

            if (isPlaying) {
                phase += deltaMillis *
                    (2f * PI.toFloat()) /
                    phaseDurationMillis.coerceAtLeast(1)
                // Keep the float bounded during long playback sessions.
                if (phase > 1_000f) phase %= (2f * PI.toFloat())
            }

            val targetActivity = if (isPlaying) 1f else 0f
            val activityStep = deltaMillis / 220f
            activity = when {
                activity < targetActivity ->
                    (activity + activityStep).coerceAtMost(targetActivity)
                activity > targetActivity ->
                    (activity - activityStep).coerceAtLeast(targetActivity)
                else -> activity
            }

            if (!isPlaying && activity == 0f) break
        }
    }

    Canvas(
        modifier = modifier.graphicsLayer {
            alpha = 0.55f + 0.45f * activity
        }
    ) {
        val currentPhase = phase
        val currentActivity = activity
        val width = size.width
        val height = size.height
        if (width <= 0f || height <= 0f || bars <= 0) return@Canvas

        val barWidth = width / (bars + (bars - 1) * gapFraction)
        val gap = barWidth * gapFraction
        val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

        repeat(bars) { index ->
            val fraction = playingEqBarHeightFraction(
                barIndex = index,
                phase = currentPhase,
                activity = currentActivity,
                minHeightFraction = minHeightFraction,
                maxHeightFraction = maxHeightFraction
            )
            val barHeight = (height * fraction).coerceAtLeast(barWidth)
            val left = index * (barWidth + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(left, height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = corner
            )
        }
    }
}
