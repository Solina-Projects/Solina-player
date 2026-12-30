package app.solina.player.utils

import app.solina.player.data.model.Curve
import app.solina.player.data.rust.CoreEngines
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

private val envelopeFailureLogged = AtomicBoolean(false)

/**
 * Calculates a volume multiplier based on the progress of a transition and a given curve.
 *
 * This function maps a linear progress value (0.0 to 1.0) to a non-linear value
 * according to the selected curve, which can be used to shape volume fades.
 *
 * The curve math lives solely in the Rust audio engine; there is no Kotlin
 * fallback. If the native engine is unavailable this returns 0f, the safe
 * constant for the sole caller (DualPlayerEngine's overlap transition):
 * the incoming player stays silent (`volIn = 0`) and the outgoing player
 * keeps its pre-transition volume (`volOut = 1 - 0`), so no gain ever rises
 * above what was already playing. After the transition loop the caller sets
 * the incoming player to its target volume and the outgoing one to 0, so the
 * track switch still completes, just without the fade.
 *
 * @param progress A Float from 0.0 (start) to 1.0 (end) representing the transition's progress.
 * @param curve The volume curve to apply.
 * @return A Float from 0.0 to 1.0 representing the calculated volume multiplier.
 */
fun envelope(progress: Float, curve: Curve): Float {
    val clampedProgress = progress.coerceIn(0f, 1f)

    val curveCode = when (curve) {
        Curve.LINEAR -> 0
        Curve.S_CURVE -> 1
        Curve.LOG -> 2
        Curve.EXP -> 3
    }
    val gains = CoreEngines.crossfadeGains(clampedProgress.toDouble(), curveCode)
    if (gains == null && envelopeFailureLogged.compareAndSet(false, true)) {
        // Logged once: the caller polls this every transition step.
        Timber.tag("Envelope")
            .w("Rust crossfade engine unavailable; envelope gain held at 0")
    }
    return gains?.second?.toFloat() ?: 0f
}
