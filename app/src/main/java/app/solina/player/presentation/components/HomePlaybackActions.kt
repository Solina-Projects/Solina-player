package app.solina.player.presentation.components

import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem

data class HomeMoment(val song: Song?, val video: VideoItem?, val position: Long) {
    init { require((song == null) != (video == null)) }
    val title get() = song?.title ?: video!!.displayTitle
}

@Composable
internal fun HomePlaybackActions(
    moment: () -> HomeMoment,
    panelSize: Int,
    resize: (Int) -> Unit,
    save: (HomeMoment, String) -> Unit
) {
    var captured by remember { mutableStateOf<HomeMoment?>(null) }
    IconButton(onClick = { captured = moment() }) {
        Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.home_panel_actions), tint = Color.White)
    }
    captured?.let { snapshot ->
        var note by remember(snapshot) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { captured = null },
            title = { Text(snapshot.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.home_panel_size), style = MaterialTheme.typography.labelLarge)
                    listOf(R.string.home_panel_small, R.string.home_panel_standard, R.string.home_panel_large)
                        .forEachIndexed { index, label ->
                            FilterChip(
                                selected = panelSize == index,
                                onClick = { resize(index) },
                                label = { Text(stringResource(label)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    HorizontalDivider()
                    Text(DateUtils.formatElapsedTime(snapshot.position.coerceAtLeast(0L) / 1000),
                        style = MaterialTheme.typography.titleLarge)
                    OutlinedTextField(
                        value = note, onValueChange = { note = it.take(100) },
                        label = { Text(stringResource(R.string.home_moment_note)) },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    save(snapshot, note.trim().ifBlank { snapshot.title })
                    captured = null
                }) { Text(stringResource(R.string.home_save_moment)) }
            },
            dismissButton = {
                TextButton(onClick = { captured = null }) { Text(stringResource(android.R.string.closeButtonLabel)) }
            }
        )
    }
}
