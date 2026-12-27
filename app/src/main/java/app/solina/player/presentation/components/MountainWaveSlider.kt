package app.solina.player.presentation.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.sin

/**
 * Round 3 (2026-12-02): the third seek-bar style ("Mountain wave"), from
 * the reference image the user sent — a thick rounded track whose played
 * portion carries a wave / mountain silhouette rising above it (layered
 * sine humps, like the image's dark-red range over the black bar), while
 * the unplayed portion stays a flat grey track. The wave scrolls while
 * playing and freezes when paused. Same seek behaviour as
 * [WavySliderExpressive] (tap jumps, drag scrubs, commit on release);
 * only the look changes.
 */
@Composable
fun MountainWaveSlider(
    value: () -> Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    onValueCommit: ((Float) -> Unit)? = null,
    activeTrackColor: Color = MaterialTheme.colorScheme.primary,
    inactiveTrackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    thumbColor: Color = MaterialTheme.colorScheme.primary,
    isPlaying: Boolean = true,
    thumbRadius: Dp = 8.dp,
    semanticsLabel: String? = null
) {
    val density = LocalDensity.current
    val thumbRadiusPx = with(density) { thumbRadius.toPx() }
    val trackHeightPx = with(density) { 10.dp.toPx() }
    val waveAmp1Px = with(density) { 11.dp.toPx() }
    val waveAmp2Px = with(density) { 6.dp.toPx() }
    val waveLambda1Px = with(density) { 92.dp.toPx() }
    val waveLambda2Px = with(density) { 57.dp.toPx() }

    val latestValueProvider by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueCommit by rememberUpdatedState(onValueCommit)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)

    val normalizedProgress = remember(valueRange) {
        derivedStateOf {
            val v = latestValueProvider()
            if (!v.isFinite()) 0f
            else {
                val span = valueRange.endInclusive - valueRange.start
                if (span == 0f) 0f
                else ((v - valueRange.start) / span).coerceIn(0f, 1f)
            }
        }
    }

    // The wave scrolls while playing and freezes where it is when paused.
    // Frame-clock driven, not Animatable: tween animations honour the system
    // animator duration scale and stood perfectly still on the user's F7
    // (animations off), the same root cause as the flat wavy seekbar and the
    // static playing-row equalizer.
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        var lastFrameNanos = 0L
        while (isActive) {
            val frameNanos = withFrameNanos { it }
            if (lastFrameNanos != 0L) {
                val elapsedMs = ((frameNanos - lastFrameNanos) / 1_000_000L).coerceIn(0L, 100L)
                // One full scroll every 2.4 s: clearly flowing, not frantic.
                phase = (phase + 2f * PI.toFloat() * elapsedMs / 2_400f) % (2f * PI.toFloat())
            }
            lastFrameNanos = frameNanos
        }
    }

    var isPointerSeeking by remember { mutableStateOf(false) }
    val thumbScale by animateFloatAsState(
        targetValue = if (isPointerSeeking) 1.25f else 1f,
        animationSpec = tween(200),
        label = "MountainThumbScale"
    )

    // Media progress is never mirrored; forcing LTR also keeps the drag
    // math (absolute x coordinates) aligned with the drawing.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(40.dp)
                .clearAndSetSemantics {
                    if (!semanticsLabel.isNullOrBlank()) {
                        contentDescription = semanticsLabel
                    }
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = valueRange.start +
                            normalizedProgress.value * (valueRange.endInclusive - valueRange.start),
                        range = valueRange.start..valueRange.endInclusive,
                        steps = 0
                    )
                    if (enabled) {
                        setProgress { requested ->
                            val coerced = requested.coerceIn(valueRange.start, valueRange.endInclusive)
                            latestOnValueChange(coerced)
                            latestOnValueCommit?.invoke(coerced)
                                ?: latestOnValueChangeFinished?.invoke()
                            true
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxWidth().height(40.dp)) {
                val edgePaddingPx = thumbRadiusPx.coerceIn(0f, size.width / 2f)
                val trackStart = edgePaddingPx
                val trackEnd = size.width - edgePaddingPx
                val trackWidth = (trackEnd - trackStart).coerceAtLeast(0f)
                val trackTop = size.height - trackHeightPx - 4.dp.toPx()
                val trackCenterY = trackTop + trackHeightPx / 2f
                val corner = CornerRadius(trackHeightPx / 2f)
                val progress = normalizedProgress.value
                val playedWidth = trackWidth * progress

                // Unplayed track: flat, full width.
                drawRoundRect(
                    color = inactiveTrackColor,
                    topLeft = Offset(trackStart, trackTop),
                    size = Size(trackWidth, trackHeightPx),
                    cornerRadius = corner
                )
                if (playedWidth > 0f) {
                    // Played bar: thick, from the start to the playhead.
                    drawRoundRect(
                        color = activeTrackColor,
                        topLeft = Offset(trackStart, trackTop),
                        size = Size(playedWidth, trackHeightPx),
                        cornerRadius = corner
                    )
                    // Mountain / wave silhouette above the played bar:
                    // two layered sine humps, the second fainter, like the
                    // reference image's overlapping range.
                    fun waveHeight(x: Float, phaseOffset: Float): Float {
                        val h1 = waveAmp1Px * (0.5f + 0.5f * sin(2f * PI.toFloat() * x / waveLambda1Px + phase + phaseOffset))
                        val h2 = waveAmp2Px * (0.5f + 0.5f * sin(2f * PI.toFloat() * x / waveLambda2Px + phase * 1.6f + phaseOffset + 1.3f))
                        return h1 + h2
                    }
                    val step = 4f
                    val backPath = Path().apply {
                        moveTo(trackStart, trackTop)
                        var x = 0f
                        while (x <= playedWidth) {
                            lineTo(trackStart + x, trackTop - waveHeight(x, 2.1f))
                            x += step
                        }
                        lineTo(trackStart + playedWidth, trackTop)
                        close()
                    }
                    drawPath(backPath, color = activeTrackColor.copy(alpha = 0.45f))
                    val frontPath = Path().apply {
                        moveTo(trackStart, trackTop)
                        var x = 0f
                        while (x <= playedWidth) {
                            lineTo(trackStart + x, trackTop - waveHeight(x, 0f))
                            x += step
                        }
                        lineTo(trackStart + playedWidth, trackTop)
                        close()
                    }
                    drawPath(frontPath, color = activeTrackColor)
                }

                // Thumb at the playhead.
                val thumbX = (trackStart + playedWidth)
                    .coerceIn(trackStart, trackEnd)
                drawCircle(
                    color = thumbColor,
                    radius = thumbRadiusPx * thumbScale,
                    center = Offset(thumbX, trackCenterY)
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .pointerInput(enabled, valueRange, thumbRadiusPx) {
                        if (!enabled) return@pointerInput

                        fun valueForX(rawX: Float): Float {
                            val edgePadding = thumbRadiusPx.coerceIn(0f, size.width / 2f)
                            val trackStart = edgePadding
                            val trackEnd = size.width - edgePadding
                            val trackWidth = (trackEnd - trackStart).coerceAtLeast(1f)
                            val normalized = ((rawX - trackStart) / trackWidth).coerceIn(0f, 1f)
                            return valueRange.start +
                                normalized * (valueRange.endInclusive - valueRange.start)
                        }

                        awaitEachGesture {
                            var gestureValue: Float? = null
                            var committed = false
                            try {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                isPointerSeeking = true
                                down.consume()
                                var latestGestureValue = valueForX(down.position.x)
                                gestureValue = latestGestureValue
                                latestOnValueChange(latestGestureValue)

                                var pointerId = down.id
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == pointerId }
                                        ?: event.changes.firstOrNull { it.pressed }
                                        ?: break

                                    pointerId = change.id
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }

                                    if (change.position != change.previousPosition) {
                                        change.consume()
                                        latestGestureValue = valueForX(change.position.x)
                                        gestureValue = latestGestureValue
                                        latestOnValueChange(latestGestureValue)
                                    }
                                }

                                committed = true
                                latestOnValueCommit?.invoke(latestGestureValue)
                                    ?: latestOnValueChangeFinished?.invoke()
                            } finally {
                                isPointerSeeking = false
                                if (!committed) {
                                    gestureValue?.let { pendingValue ->
                                        latestOnValueCommit?.invoke(pendingValue)
                                            ?: latestOnValueChangeFinished?.invoke()
                                    }
                                }
                            }
                        }
                    }
            )
        }
    }
}
