package app.solina.player.presentation.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.presentation.utils.HomeMediaFilter
import app.solina.player.presentation.viewmodel.HomeMediaViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class HomeMode(val label: Int) {
    ALL(R.string.home_scope_all), AUDIO(R.string.home_scope_music), VIDEO(R.string.home_scope_video)
}

@Composable
fun HomeModes(mode: HomeMode, onSelect: (HomeMode) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HomeMode.entries.forEach { option ->
            FilterChip(selected = mode == option, onClick = { onSelect(option) },
                label = { Text(stringResource(option.label)) }, shape = RoundedCornerShape(24.dp))
        }
    }
}

private data class Shortcut(val title: String, val song: Song?, val video: VideoItem?, val position: Long)

@Composable
fun HomeDiscovery(
    model: HomeMediaViewModel,
    mode: HomeMode,
    songs: List<Song>,
    videos: List<VideoItem>,
    recentIds: Set<String>,
    filter: Boolean,
    privateMode: Boolean,
    current: Song?,
    play: (List<Song>, Long, String) -> Unit,
    watch: (VideoItem, Long) -> Unit
) {
    val audioMarks by model.audioMarks.collectAsStateWithLifecycle()
    val videoMarks by model.videoMarks.collectAsStateWithLifecycle()
    var generation by rememberSaveable { mutableIntStateOf(0) }
    val candidates by produceState(emptyList<Song>(), songs, filter, generation) {
        value = withContext(Dispatchers.Default) {
            HomeMediaFilter.filterMusicForHome(songs, filter).shuffled(kotlin.random.Random(generation + (System.currentTimeMillis() / 86_400_000L).toInt()))
        }
    }
    var minutes by rememberSaveable { mutableIntStateOf(0) }
    val selection by produceState(emptyList<Song>(), candidates, minutes) {
        value = emptyList()
        value = if (minutes == 0) emptyList() else withContext(Dispatchers.Default) {
            HomeMediaFilter.timedMix(candidates, minutes)
        }
    }
    val shortcuts by produceState(emptyList<Shortcut>(), candidates, videos, audioMarks,
        videoMarks, mode, privateMode) {
        value = withContext(Dispatchers.Default) {
            buildList {
                if (!privateMode && mode != HomeMode.VIDEO) {
                    audioMarks.forEach { mark ->
                        candidates.firstOrNull { it.id == mark.songId }?.let {
                            add(Shortcut(mark.title.ifBlank { it.title }, it, null, mark.timestampMs))
                        }
                    }
                }
                if (!privateMode && mode != HomeMode.AUDIO) {
                    videoMarks.forEach { mark ->
                        videos.firstOrNull { it.contentUriString == mark.uri }?.let {
                            add(Shortcut(mark.title.ifBlank { it.displayTitle }, null, it, mark.positionMs))
                        }
                    }
                }
            }
        }
    }
    val related by produceState<VideoItem?>(null, current?.title, videos, privateMode) {
        value = withContext(Dispatchers.Default) {
            val title = current?.title?.trim().orEmpty()
            if (privateMode || title.length < 3) null else videos.singleOrNull {
                it.displayTitle.substringBeforeLast('.').trim().equals(title, ignoreCase = true)
            }
        }
    }
    val rediscover by produceState(emptyList<Song>(), candidates, recentIds, privateMode) {
        value = if (privateMode || recentIds.isEmpty()) emptyList() else withContext(Dispatchers.Default) {
            candidates.asSequence().filterNot { it.id in recentIds }.take(12).toList()
        }
    }
    var preview by remember(songs, minutes, filter, mode, generation) { mutableStateOf<List<Song>?>(null) }
    val mixName = stringResource(R.string.home_time_mix)
    preview?.let { tracks ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.home_play_mix, tracks.size,
                HomeMediaFilter.formatCompactMixDuration(tracks.sumOf { it.duration }))) },
            text = {
                Column {
                    Text(stringResource(R.string.home_mix_replace), style = MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        itemsIndexed(tracks) { index, song ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text((index + 1).toString())
                                Column(Modifier.weight(1f)) {
                                    Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(song.artist, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(android.text.format.DateUtils.formatElapsedTime(song.duration / 1000))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    preview = null
                    play(tracks, 0L, mixName)
                }) { Text(stringResource(R.string.cd_play)) }
            },
            dismissButton = {
                TextButton(onClick = { generation++ }) { Text(stringResource(R.string.home_mix_refresh)) }
            }
        )
    }
    val rediscoverName = stringResource(R.string.home_rediscover)
    val markName = stringResource(R.string.home_moments)
    if (mode == HomeMode.VIDEO && (privateMode || shortcuts.isEmpty())) return
    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (mode != HomeMode.VIDEO) {
                Text(mixName, style = MaterialTheme.typography.titleMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 20, 45, 60).forEach { duration ->
                        FilterChip(selected = minutes == duration, onClick = {
                            minutes = if (minutes == duration) 0 else duration
                        }, label = { Text(stringResource(R.string.home_minutes, duration)) })
                    }
                }
                if (minutes > 0) {
                    if (selection.isEmpty()) Text(stringResource(R.string.home_no_fit))
                    else FilledTonalButton(onClick = { preview = selection }) {
                        Text(stringResource(R.string.home_mix_preview, selection.size,
                            HomeMediaFilter.formatCompactMixDuration(selection.sumOf { it.duration })))
                    }
                }
                if (!privateMode && rediscover.isNotEmpty()) {
                    TextButton(onClick = { play(rediscover, 0L, rediscoverName) }) {
                        Text(rediscoverName + " · " + rediscover.first().title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!privateMode && mode == HomeMode.ALL) related?.let { video ->
                    TextButton(onClick = { watch(video, 0L) }) {
                        Text(stringResource(R.string.home_open_related, video.displayTitle))
                    }
                }
            }
            if (!privateMode && shortcuts.isNotEmpty()) {
                Text(markName, style = MaterialTheme.typography.titleMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    shortcuts.forEach { mark ->
                        AssistChip(onClick = {
                            mark.song?.let { play(listOf(it), mark.position, markName) }
                            mark.video?.let { watch(it, mark.position) }
                        }, label = {
                            Text((if (mark.video != null) "▶ " else "♫ ") + mark.title +
                                " · " + android.text.format.DateUtils.formatElapsedTime(mark.position.coerceAtLeast(0L) / 1000),
                                Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        })
                    }
                }
            }
        }
    }
}
