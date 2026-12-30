package app.solina.player.presentation.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

// Tab label sizes (2026-12-27): every tab 7% bigger than the old 13.2sp, and the selected
// tab another 10% bigger than the unselected ones, bold, on a draggable pill.
private const val UNSELECTED_TAB_FONT_SP = 13.2f * 1.07f
private const val SELECTED_TAB_FONT_SP = UNSELECTED_TAB_FONT_SP * 1.10f

/**
 * Library tab row with one pill behind the selected tab. The pill glides with a spring when
 * the selection changes, and it can be dragged left/right: dragging moves the selection to
 * whichever tab the pill's centre is over, with a haptic tick per tab. Font size and colour
 * animate with the same spring; the selected label is bold.
 *
 * Bounds are computed from measured tab widths (not layout positions) in physical
 * coordinates: in RTL the first tab sits at the right, so its physical left edge is
 * mirrored, and drag amounts stay physical. The pill is placed with absoluteOffset,
 * NOT offset: offset is layout-direction aware (a positive x moves towards the end),
 * so feeding it physical coordinates double-mirrored the pill in RTL and parked it
 * over the wrong tab (2026-12-27 screenshot: Albums content, pill over Liked).
 *
 * The edit (pencil) button is fixed at the end of the row, outside the scrollable tab
 * strip, so it can never scroll away or hide under the pill.
 */
@Composable
internal fun LibraryTabRow(
    labels: List<String>,
    selectedIndex: Int,
    onTabSelected: (Int) -> Unit,
    onEditTabsClick: () -> Unit = {},
    editTabsContentDescription: String = "",
    modifier: Modifier = Modifier,
    // Video reuses the same pill tabs (Name/Count) with its own circular
    // actions at the end of the row instead of the edit pencil.
    trailingContent: (@Composable () -> Unit)? = null
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    val edgePaddingPx = with(density) { 8.dp.toPx() }
    val spacingPx = with(density) { 4.dp.toPx() }
    val pillInsetPx = with(density) { 2.dp.toPx() }

    var tabWidthsPx by remember(labels) {
        mutableStateOf(List(labels.size) { 0 })
    }
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }

    val pillX = remember { Animatable(0f) }
    val pillWidth = remember { Animatable(0f) }
    val pillSpring = spring<Float>(dampingRatio = 0.72f, stiffness = 320f)

    fun totalContentWidthPx(): Float =
        edgePaddingPx * 2 + tabWidthsPx.sum() +
            spacingPx * (labels.size - 1).coerceAtLeast(0)

    /** Physical left edge of tab [index] inside the scrolled content. */
    fun tabLeftPx(index: Int): Float {
        val fromStart = edgePaddingPx +
            tabWidthsPx.take(index).sum() + spacingPx * index
        return if (layoutDirection == LayoutDirection.Ltr) {
            fromStart
        } else {
            totalContentWidthPx() - fromStart - tabWidthsPx[index]
        }
    }

    fun tabCenterPx(index: Int): Float = tabLeftPx(index) + tabWidthsPx[index] / 2f

    val selectedIndexState = rememberUpdatedState(selectedIndex)
    val onTabSelectedState = rememberUpdatedState(onTabSelected)

    // Glide the pill to the selected tab whenever selection or measured widths change,
    // except while the user is dragging it.
    LaunchedEffect(selectedIndex, tabWidthsPx, layoutDirection, dragging) {
        if (dragging) return@LaunchedEffect
        if (selectedIndex !in labels.indices) {
            pillWidth.snapTo(0f)
            return@LaunchedEffect
        }
        val index = selectedIndex
        if (labels.isEmpty() || tabWidthsPx.getOrElse(index) { 0 } == 0) {
            return@LaunchedEffect
        }
        val targetX = tabLeftPx(index) + pillInsetPx
        val targetWidth = tabWidthsPx[index] - pillInsetPx * 2
        if (pillWidth.value == 0f) {
            pillX.snapTo(targetX)
            pillWidth.snapTo(targetWidth)
        } else {
            launch { pillX.animateTo(targetX, pillSpring) }
            launch { pillWidth.animateTo(targetWidth, pillSpring) }
        }
        // Keep the selected tab visible without jumping when it already is.
        if (viewportWidthPx > 0) {
            val fromStart = edgePaddingPx +
                tabWidthsPx.take(index).sum() + spacingPx * index
            val visibleStart = scrollState.value.toFloat()
            val visibleEnd = visibleStart + viewportWidthPx
            if (fromStart < visibleStart || fromStart + tabWidthsPx[index] > visibleEnd) {
                val target = (fromStart + tabWidthsPx[index] / 2f - viewportWidthPx / 2f)
                    .roundToInt()
                    .coerceIn(0, scrollState.maxValue)
                scrollState.animateScrollTo(target)
            }
        }
    }

    Row(
        modifier = modifier.height(40.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(40.dp)
                .onSizeChanged { viewportWidthPx = it.width }
                .horizontalScroll(scrollState)
        ) {
            Box {
                // The pill: primary/onPrimary, the contrast-guaranteed vivid pair. The old
                // primaryContainer fill rendered as a saturated red under the expressive
                // dynamic scheme while onPrimaryContainer stayed dark red on top of it —
                // barely readable in the 2026-12-27 screenshot.
                if (pillWidth.value > 0f) {
                    Box(
                        modifier = Modifier
                            .absoluteOffset {
                                IntOffset(pillX.value.roundToInt(), pillInsetPx.roundToInt())
                            }
                            .width(with(density) { pillWidth.value.toDp() })
                            .height(36.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    labels.forEachIndexed { index, label ->
                        val isSelected = index == selectedIndex
                        val fontSize by animateFloatAsState(
                            targetValue = if (isSelected) {
                                SELECTED_TAB_FONT_SP
                            } else {
                                UNSELECTED_TAB_FONT_SP
                            },
                            animationSpec = pillSpring,
                            label = "LibraryTabFontSize"
                        )
                        val contentColor by animateColorAsState(
                            targetValue = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            label = "LibraryTabContentColor"
                        )
                        Box(
                            modifier = Modifier
                                .height(40.dp)
                                .onSizeChanged { size ->
                                    if (tabWidthsPx.getOrElse(index) { 0 } != size.width) {
                                        tabWidthsPx = tabWidthsPx.toMutableList().also {
                                            if (index in it.indices) it[index] = size.width
                                        }
                                    }
                                }
                                .semantics {
                                    role = Role.Tab
                                    selected = isSelected
                                }
                                .clickable { onTabSelected(index) }
                                .pointerInput(index) {
                                    // Dragging starts only on the selected tab (the pill);
                                    // touches elsewhere fall through to click/scroll.
                                    awaitPointerEventScope {
                                        while (true) {
                                            val down = awaitPointerEvent(PointerEventPass.Initial)
                                                .changes
                                                .firstOrNull { it.changedToDown() }
                                                ?: continue
                                            if (selectedIndexState.value != index) continue
                                            var totalDrag = 0f
                                            var dragStarted = false
                                            while (true) {
                                                val event =
                                                    awaitPointerEvent(PointerEventPass.Initial)
                                                val change = event.changes
                                                    .firstOrNull { it.id == down.id }
                                                    ?: break
                                                if (!change.pressed) break
                                                val dx =
                                                    change.position.x - change.previousPosition.x
                                                totalDrag += dx
                                                if (!dragStarted &&
                                                    abs(totalDrag) > viewConfiguration.touchSlop
                                                ) {
                                                    dragStarted = true
                                                    dragging = true
                                                }
                                                if (dragStarted) {
                                                    change.consume()
                                                    scope.launch {
                                                        val minX = (0 until labels.size)
                                                            .minOfOrNull { tabLeftPx(it) }
                                                            ?: 0f
                                                        val maxX = (0 until labels.size)
                                                            .maxOfOrNull { tabLeftPx(it) }
                                                            ?: 0f
                                                        pillX.snapTo(
                                                            (pillX.value + dx).coerceIn(
                                                                minX + pillInsetPx,
                                                                maxX + pillInsetPx
                                                            )
                                                        )
                                                        val pillCenter =
                                                            pillX.value + pillWidth.value / 2f
                                                        val nearest = (0 until labels.size)
                                                            .minByOrNull {
                                                                abs(tabCenterPx(it) - pillCenter)
                                                            }
                                                        if (nearest != null &&
                                                            nearest != selectedIndexState.value
                                                        ) {
                                                            haptic.performHapticFeedback(
                                                                HapticFeedbackType.TextHandleMove
                                                            )
                                                            launch {
                                                                pillWidth.animateTo(
                                                                    tabWidthsPx[nearest] -
                                                                        pillInsetPx * 2,
                                                                    pillSpring
                                                                )
                                                            }
                                                            onTabSelectedState.value(nearest)
                                                        }
                                                    }
                                                }
                                            }
                                            if (dragStarted) {
                                                dragging = false
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = fontSize.sp
                                ),
                                fontWeight = if (isSelected) {
                                    FontWeight.Bold
                                } else {
                                    FontWeight.Medium
                                },
                                color = contentColor,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
        if (trailingContent != null) {
            trailingContent()
            return@Row
        }
        // Pencil: fixed at the end of the row (left in RTL, right in LTR), outside the
        // scrollable strip, on its own filled circle so it is always visible and
        // tappable. It used to sit at the far end of the strip, where it scrolled
        // away with the tabs and read as removed.
        Box(
            modifier = Modifier
                .padding(start = 4.dp, end = 8.dp)
                .size(40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .semantics { contentDescription = editTabsContentDescription }
                .clickable { onEditTabsClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Edit,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
