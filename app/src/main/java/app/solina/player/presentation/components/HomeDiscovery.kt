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
import app.solina.player.presentation.utils.HomeLibrary
import app.solina.player.presentation.utils.ListeningProfile
import app.solina.player.presentation.utils.MixStyle
import app.solina.player.data.stats.PlaybackStatsRepository.PlaybackHistoryEntry
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class HomeMode(val label: Int) {
    ALL(R.string.home_scope_all), AUDIO(R.string.home_scope_music), VIDEO(R.string.home_scope_video)
}

@Composable
fun HomeModes(mode: HomeMode, player: app.solina.player.presentation.viewmodel.PlayerViewModel, onSelect: (HomeMode) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HomeMode.entries.forEach { option ->
            FilterChip(selected = mode == option, onClick = { onSelect(option) },
                label = { Text(stringResource(option.label)) }, shape = RoundedCornerShape(24.dp))
        }
        val context = androidx.compose.ui.platform.LocalContext.current
        AssistChip(onClick = {
            context.startActivity(android.content.Intent(context, app.solina.player.vault.VaultActivity::class.java))
        }, label = { Text(stringResource(R.string.vault_title)) })
        if (mode != HomeMode.VIDEO) CarControls(player)
    }
}

private data class Shortcut(val title: String, val song: Song?, val video: VideoItem?, val position: Long)

@Composable
fun HomeDiscovery(
    model: HomeMediaViewModel,
    mode: HomeMode,
    songs: List<Song>,
    videos: List<VideoItem>,
    events: List<PlaybackHistoryEntry>,
    savedStyle: String,
    changeStyle: (String) -> Unit,
    filter: Boolean,
    privateMode: Boolean,
    current: Song?,
    queue: List<Song>,
    play: (List<Song>, Long, String) -> Unit,
    watch: (VideoItem, Long) -> Unit
) {
    val audioMarks by model.audioMarks.collectAsStateWithLifecycle()
    val videoMarks by model.videoMarks.collectAsStateWithLifecycle()
    var generation by rememberSaveable { mutableIntStateOf(0) }
    var minutes by rememberSaveable { mutableIntStateOf(0) }
    val now by produceState(java.time.ZonedDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS)) {
        while (true) {
            val time = java.time.ZonedDateTime.now()
            value = time.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
            kotlinx.coroutines.delay(java.time.Duration.between(time, value.plusHours(1)).toMillis().coerceAtLeast(1000L))
        }
    }
    val day = now.toLocalDate().toEpochDay().toInt()
    val candidates by produceState(emptyList<Song>(), songs, filter, generation, day, mode == HomeMode.VIDEO) {
        value = if (mode == HomeMode.VIDEO) emptyList() else withContext(Dispatchers.Default) {
            HomeMediaFilter.filterMusicForHome(songs, filter).shuffled(kotlin.random.Random(generation + day))
        }
    }
    val profile by produceState(ListeningProfile(), events, now, privateMode, mode == HomeMode.VIDEO) {
        value = if (privateMode || mode == HomeMode.VIDEO) ListeningProfile() else withContext(Dispatchers.Default) {
            ListeningProfile.build(events, now.hour, now.zone)
        }
    }
    val history = if (privateMode) emptyList() else profile.history
    val style = MixStyle.resolve(savedStyle, privateMode)
    val selection = key(style, minutes, privateMode) {
        produceState<List<Song>?>(null, candidates, profile) {
            value = null
            if (minutes > 0) value = withContext(Dispatchers.Default) {
                HomeMediaFilter.timedMix(profile.order(candidates, style), minutes)
            }
        }.value
    }
    val shortcuts by produceState(emptyList<Shortcut>(), candidates, videos, audioMarks,
        videoMarks, mode, privateMode) {
        value = withContext(Dispatchers.Default) {
            buildList {
                if (!privateMode && mode != HomeMode.VIDEO) {
                    audioMarks.take(3).forEach { mark ->
                        candidates.firstOrNull { it.id == mark.songId }?.let {
                            add(Shortcut(mark.title.ifBlank { it.title }, it, null, mark.timestampMs))
                        }
                    }
                }
                if (!privateMode && mode != HomeMode.AUDIO) {
                    videoMarks.take(3).forEach { mark ->
                        videos.firstOrNull { it.contentUriString == mark.uri }?.let {
                            add(Shortcut(mark.title.ifBlank { it.displayTitle }, null, it, mark.positionMs))
                        }
                    }
                }
            }
        }
    }
    val related by produceState<VideoItem?>(null, current?.title, videos, privateMode, mode) {
        value = withContext(Dispatchers.Default) {
            val title = current?.title?.trim().orEmpty()
            if (mode != HomeMode.ALL || privateMode || title.length < 3) null else videos.singleOrNull {
                it.displayTitle.substringBeforeLast('.').trim().equals(title, ignoreCase = true)
            }
        }
    }
    val rediscover by produceState(emptyList<Song>(), candidates, history, privateMode) {
        value = if (privateMode || history.isEmpty()) emptyList() else withContext(Dispatchers.Default) {
            HomeLibrary.rediscover(candidates, history)
        }
    }
    val album by produceState(emptyList<Song>(), candidates, history, privateMode) {
        value = if (privateMode || history.isEmpty()) emptyList() else withContext(Dispatchers.Default) {
            HomeLibrary.remainingAlbum(candidates, history)
        }
    }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var preview by remember(songs, minutes, filter, mode, generation, privateMode, style) { mutableStateOf<List<Song>?>(null) }
    var tempoRange by remember(candidates, mode) { mutableStateOf<IntRange?>(null) }
    LaunchedEffect(tempoRange, candidates, mode) {
        val range = tempoRange ?: return@LaunchedEffect
        try {
            val tracks = model.tempoMix(candidates, range)
            if (tracks.isEmpty()) android.widget.Toast.makeText(context, R.string.study_no_tempo, android.widget.Toast.LENGTH_SHORT).show()
            else preview = tracks
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) {
            android.widget.Toast.makeText(context, R.string.study_no_tempo, android.widget.Toast.LENGTH_SHORT).show()
        } finally {
            tempoRange = null
        }
    }
    val mixName = stringResource(R.string.home_time_mix)
    preview?.let { tracks ->
        var playlistName by remember(tracks) { mutableStateOf("") }
        var saving by remember(tracks) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.home_play_mix, tracks.size,
                HomeMediaFilter.formatCompactMixDuration(tracks.sumOf { it.duration }))) },
            text = {
                Column {
                    Text(stringResource(R.string.home_mix_replace), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(playlistName, { playlistName = it.take(80) },
                        label = { Text(stringResource(R.string.hub_playlist_name)) }, singleLine = true)
                    if (playlistName.isNotBlank()) TextButton(enabled = !saving, onClick = {
                        saving = true
                        scope.launch {
                            try {
                                model.saveMix(playlistName.trim(), tracks)
                                android.widget.Toast.makeText(context, R.string.hub_saved, android.widget.Toast.LENGTH_SHORT).show()
                                preview = null
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: Exception) {
                                android.widget.Toast.makeText(context, R.string.hub_failure, android.widget.Toast.LENGTH_SHORT).show()
                            } finally { saving = false }
                        }
                    }) { Text(stringResource(R.string.hub_save_mix)) }
                    LazyColumn(Modifier.heightIn(max = 260.dp)) {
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
            if (mode != HomeMode.VIDEO && songs.isNotEmpty()) {
                Text(mixName, style = MaterialTheme.typography.titleMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val hour = now.hour
                    val suggested = when (hour) {
                        in 6..9 -> 20
                        in 10..16 -> 45
                        in 17..21 -> 60
                        else -> 10
                    }
                    listOf(10, 20, 45, 60).forEach { duration ->
                        FilterChip(selected = minutes == duration, onClick = {
                            minutes = if (minutes == duration) 0 else duration
                        }, label = { Text((if (duration == suggested) "★ " else "") + stringResource(R.string.home_minutes, duration)) })
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (tempoRange != null) {
                        TextButton(onClick = { tempoRange = null }) { Text(stringResource(R.string.study_cancel_scan)) }
                    } else {
                        listOf(40..89, 90..119, 120..149, 150..220).forEach { range ->
                            AssistChip(onClick = { tempoRange = range },
                                label = { Text("${range.first}–${range.last} BPM") })
                        }
                    }
                }
                if (minutes > 0 && tempoRange == null) {
                    if (!privateMode) MixStyleControls(style, profile, changeStyle)
                    if (selection == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (selection.isEmpty()) Text(stringResource(when (style) {
                        MixStyle.FAVORITES -> R.string.mix_no_favorites
                        MixStyle.DISCOVER -> R.string.mix_no_new
                        else -> R.string.home_no_fit
                    }))
                    else FilledTonalButton(onClick = { preview = selection }) {
                        Text(stringResource(R.string.home_mix_preview, selection.size,
                            HomeMediaFilter.formatCompactMixDuration(selection.sumOf { it.duration })))
                    }
                }
                if (!privateMode) QueueTransfer(queue, songs) { preview = it }
                if (!privateMode && album.isNotEmpty()) {
                    TextButton(onClick = { play(album, 0L, album.first().album) }) {
                        Text(stringResource(R.string.hub_album_continue, album.first().album, album.size),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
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

@Composable
private fun MixStyleControls(style: MixStyle, profile: ListeningProfile, change: (String) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MixStyle.entries.forEach { option ->
            FilterChip(selected = style == option, onClick = { change(option.name) }, label = {
                Text(stringResource(when (option) {
                    MixStyle.PERSONAL -> R.string.mix_personal
                    MixStyle.DISCOVER -> R.string.mix_discover
                    MixStyle.FAVORITES -> R.string.mix_favorites
                    MixStyle.SHUFFLE -> R.string.mix_random
                }))
            })
        }
    }
    val reason = when (style) {
        MixStyle.PERSONAL -> when {
            profile.aroundNow.isNotEmpty() -> R.string.mix_hourly_hint
            profile.history.isNotEmpty() -> R.string.mix_history_hint
            else -> R.string.mix_start_hint
        }
        MixStyle.DISCOVER -> R.string.mix_discover_hint
        MixStyle.FAVORITES -> R.string.mix_favorites_hint
        MixStyle.SHUFFLE -> R.string.mix_random_hint
    }
    Text(stringResource(reason), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
