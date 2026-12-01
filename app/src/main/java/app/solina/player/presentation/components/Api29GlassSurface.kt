package app.solina.player.presentation.components

import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import app.solina.player.data.preferences.GlassAppearance
import app.solina.player.data.preferences.GlassStyleNames
import dev.blurengine.mrsluffy.compose.blurSurface

/**
 * API 29+ implementation of background glass.
 *
 * Kept in a separate class so API 26-28 never load Blur Engine classes,
 * which use framework RenderNode APIs introduced in Android 10.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal object Api29GlassSurface {

    @Composable
    fun apply(
        modifier: Modifier,
        glass: GlassAppearance,
        tintColor: Color,
        shape: Shape,
        rimCornerDp: androidx.compose.ui.unit.Dp,
        source: View?,
        minTintAlpha: Float,
        useSheetValues: Boolean
    ): Modifier {
        val shapeState = rememberUpdatedState(shape)
        val rimCornerState = rememberUpdatedState(rimCornerDp)

        return modifier.blurSurface {
            val groupRadius = if (useSheetValues) glass.sheetRadius else glass.miniBarRadius
            val groupTintAlpha = if (useSheetValues) glass.sheetTintAlpha else glass.miniBarTintAlpha
            val effectiveTintAlpha = maxOf(groupTintAlpha, minTintAlpha)
            radius = groupRadius.dp
            tint(tintColor.copy(alpha = effectiveTintAlpha))
            saturation = glass.saturation
            when (glass.style) {
                GlassStyleNames.CLEAR -> {
                    radius = 3.dp
                    tint(tintColor.copy(alpha = minOf(effectiveTintAlpha, 0.08f)))
                    glass(
                        refraction = 26.dp,
                        edgeWidth = 40.dp,
                        dispersion = 0.35f,
                        highlight = 0.8f,
                        gloss = 0.16f
                    )
                    cornerRadius(rimCornerState.value)
                    this.shape = shapeState.value
                }

                GlassStyleNames.LIQUID -> {
                    glass(
                        refraction = glass.refraction.dp,
                        edgeWidth = 20.dp,
                        dispersion = 0.35f,
                        highlight = 0.8f,
                        gloss = 0.16f
                    )
                    cornerRadius(rimCornerState.value)
                    this.shape = shapeState.value
                }

                else -> {
                    this.shape = shapeState.value
                }
            }
            source?.let { this.source = it }
        }
    }
}
