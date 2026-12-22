package app.solina.player.presentation.components

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import app.solina.player.presentation.utils.DividerBounds
import app.solina.player.presentation.utils.PanePlan
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

@Composable
internal fun AdaptiveHome(
    state: LazyListState,
    modifier: Modifier,
    top: Dp,
    bottom: Dp,
    spacing: Dp,
    canSplit: Boolean,
    controls: LazyListScope.() -> Unit,
    library: LazyListScope.(Boolean) -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val hinge = if (activity != null && canSplit) {
        remember(activity, context) {
            WindowInfoTracker.getOrCreate(context).windowLayoutInfo(activity).map { info ->
                info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
                    it.isSeparating || it.occlusionType == FoldingFeature.OcclusionType.FULL
                }
            }
        }.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val secondary = rememberLazyListState()
    var origin by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current.density
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(modifier.onGloballyPositioned { origin = it.positionInWindow() }) {
        val divider = hinge?.let {
            val vertical = it.orientation == FoldingFeature.Orientation.VERTICAL
            val rect = it.bounds
            val offset = if (vertical) origin.x else origin.y + top.value * density
            DividerBounds(vertical,
                (((if (vertical) rect.left else rect.top) - offset) / density).roundToInt(),
                (((if (vertical) rect.right else rect.bottom) - offset) / density).roundToInt())
        }
        val width = maxWidth.value.toInt()
        val height = (maxHeight - top - if (divider?.vertical == false) bottom else 0.dp).value.toInt()
        val plan = if (canSplit) PanePlan.resolve(width, height, rtl, divider) else null
        val gaps = Arrangement.spacedBy(spacing)
        if (plan == null) {
            LazyColumn(state = state, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = top, bottom = bottom), verticalArrangement = gaps) {
                controls()
                library(width >= 600)
            }
        } else if (plan.sideBySide) {
            Row(Modifier.fillMaxSize().padding(top = top)) {
                LazyColumn(Modifier.width(plan.first.dp).fillMaxHeight(), state = state,
                    contentPadding = PaddingValues(bottom = bottom), verticalArrangement = gaps, content = controls)
                VerticalDivider(Modifier.padding(horizontal = (plan.gap - 1).dp / 2))
                LazyColumn(Modifier.weight(1f).fillMaxHeight(), state = secondary, contentPadding = PaddingValues(bottom = bottom), verticalArrangement = gaps) {
                    library(width - plan.first - plan.gap >= 600)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(top = top, bottom = bottom)) {
                LazyColumn(Modifier.height(plan.first.dp).fillMaxWidth(), state = state,
                    verticalArrangement = gaps, content = controls)
                HorizontalDivider(Modifier.padding(vertical = (plan.gap - 1).dp / 2))
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = secondary, verticalArrangement = gaps) {
                    library(width >= 600)
                }
            }
        }
    }
}
