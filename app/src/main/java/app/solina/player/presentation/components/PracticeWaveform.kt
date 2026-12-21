package app.solina.player.presentation.components

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.solina.player.R
import app.solina.player.data.media.LocalWaveform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun PracticeWaveform(source: String, duration: Long, position: StateFlow<Long>, color: Color, seek: (Long) -> Unit) {
    if (duration !in 1L..900_000L || !(source.startsWith("content:") || source.startsWith("file:"))) return
    val context = LocalContext.current
    var open by remember(source) { mutableStateOf(false) }
    var failed by remember(source) { mutableStateOf(false) }
    var data by remember(source) { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(source, open) {
        if (open && data == null) {
            try {
                data = LocalWaveform.peaks(context, Uri.parse(source))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true; open = false }
        }
    }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        TextButton(onClick = { failed = false; open = !open }) {
            Text(stringResource(when {
                failed -> R.string.study_retry
                !open -> R.string.study_wave
                data == null -> android.R.string.cancel
                else -> R.string.study_hide
            }), color = color)
        }
        val bins = data
        if (open && bins != null) {
            val current by position.collectAsStateWithLifecycle()
            val latestSeek by rememberUpdatedState(seek)
            Canvas(Modifier.weight(1f).height(48.dp).pointerInput(source, duration) {
                detectTapGestures { latestSeek((it.x / size.width * duration).toLong().coerceIn(0L, duration)) }
            }) {
                val width = size.width / bins.size
                bins.forEachIndexed { index, peak ->
                    val x = (index + .5f) * width
                    val h = maxOf(1f, peak * center.y)
                    drawLine(color.copy(alpha = if (index * duration / bins.size <= current) 1f else .4f),
                        Offset(x, center.y - h), Offset(x, center.y + h), width * .75f)
                }
            }
        }
    }
}
