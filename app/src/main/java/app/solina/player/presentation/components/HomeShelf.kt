package app.solina.player.presentation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.parentFolderPath
import app.solina.player.data.preferences.HomeLayoutPreferences
import app.solina.player.presentation.navigation.Screen
import app.solina.player.presentation.utils.HomeLibrary
import app.solina.player.presentation.viewmodel.HomeMediaViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class ShelfKind(val label: Int, val video: Boolean = false) {
    ALBUM(R.string.hub_album), LIST(R.string.hub_list), MUSIC_FOLDER(R.string.hub_music_folder),
    VIDEO_FOLDER(R.string.hub_video_folder, true), VIDEO(R.string.home_scope_video, true),
    SONG(R.string.home_scope_music), AUDIO_MARK(R.string.hub_audio_marks), VIDEO_MARK(R.string.hub_video_marks, true)
}
private data class ShelfItem(
    val kind: ShelfKind, val id: String, val name: String, val detail: String = "",
    val position: Long = 0, val source: String = id
) {
    val key get() = "${kind.name}:$id"
}

@Composable
internal fun HomeShelf(
    model: HomeMediaViewModel,
    mode: HomeMode,
    songs: List<Song>,
    videos: List<VideoItem>,
    prefs: HomeLayoutPreferences,
    update: ((HomeLayoutPreferences) -> HomeLayoutPreferences) -> Unit,
    navigate: (String) -> Unit,
    play: (List<Song>, Long, String) -> Unit,
    watch: (VideoItem, Long) -> Unit
) {
    if (prefs.hideHomeHistory) return
    var manager by remember { mutableStateOf(false) }
    var linking by remember { mutableStateOf(false) }
    var pairSong by remember { mutableStateOf<String?>(null) }
    var category by remember(mode) { mutableStateOf(if (mode == HomeMode.VIDEO) ShelfKind.VIDEO else ShelfKind.ALBUM) }
    val wanted = remember(prefs.homePins, prefs.mediaPairs) {
        HomeLibrary.shelfIds(prefs.homePins, prefs.mediaPairs)
    }
    fun needed(kind: ShelfKind) = manager || kind.name in wanted
    val playlists = if (needed(ShelfKind.LIST)) model.playlists.collectAsStateWithLifecycle().value else emptyList()
    val audioMarks = if (needed(ShelfKind.AUDIO_MARK)) model.audioMarks.collectAsStateWithLifecycle().value else emptyList()
    val videoMarks = if (needed(ShelfKind.VIDEO_MARK)) model.videoMarks.collectAsStateWithLifecycle().value else emptyList()
    val catalog by produceState(emptyList<ShelfItem>(), manager, wanted, songs, videos, playlists, audioMarks, videoMarks) {
        val all = manager
        value = if (!all && wanted.isEmpty()) emptyList() else withContext(Dispatchers.Default) {
            fun include(kind: ShelfKind, id: String) = all || wanted[kind.name]?.contains(id) == true
            buildList<ShelfItem> {
                val albums = hashSetOf<Long>()
                val folders = hashSetOf<String>()
                val videoFolders = hashSetOf<String>()
                val needFolders = all || ShelfKind.MUSIC_FOLDER.name in wanted
                val needAlbums = all || ShelfKind.ALBUM.name in wanted
                if (needAlbums || needFolders || all || ShelfKind.SONG.name in wanted) songs.forEach { song ->
                    if (include(ShelfKind.SONG, song.id)) add(ShelfItem(ShelfKind.SONG, song.id, song.title, song.artist))
                    if (needAlbums && song.albumId > 0 && include(ShelfKind.ALBUM, song.albumId.toString()) && albums.add(song.albumId)) {
                        add(ShelfItem(ShelfKind.ALBUM, song.albumId.toString(), song.album, song.artist))
                    }
                    if (!needFolders) return@forEach
                    val path = song.path.substringBeforeLast('/', "")
                    if (path.startsWith("/") && include(ShelfKind.MUSIC_FOLDER, path) && folders.add(path)) {
                        add(ShelfItem(ShelfKind.MUSIC_FOLDER, path, path.substringAfterLast('/'), path))
                    }
                }
                playlists.filter { !it.isQueueGenerated && include(ShelfKind.LIST, it.id) }.forEach { add(ShelfItem(ShelfKind.LIST, it.id, it.name)) }
                val needVideoFolders = all || ShelfKind.VIDEO_FOLDER.name in wanted
                if (needVideoFolders || all || ShelfKind.VIDEO.name in wanted) videos.forEach { video ->
                    val show = include(ShelfKind.VIDEO, video.contentUriString)
                    if (!show && !needVideoFolders) return@forEach
                    val path = video.parentFolderPath()
                    if (show) add(ShelfItem(ShelfKind.VIDEO, video.contentUriString, video.displayTitle, path))
                    if (path.isNotBlank() && include(ShelfKind.VIDEO_FOLDER, path) && videoFolders.add(path)) {
                        add(ShelfItem(ShelfKind.VIDEO_FOLDER, path, path.substringAfterLast('/'), path))
                    }
                }
                audioMarks.filter { include(ShelfKind.AUDIO_MARK, it.id.toString()) }.forEach {
                    add(ShelfItem(ShelfKind.AUDIO_MARK, it.id.toString(), it.title, it.songTitle, it.timestampMs, it.songId))
                }
                videoMarks.filter { include(ShelfKind.VIDEO_MARK, "${it.uri}@${it.positionMs}") }.forEach {
                    add(ShelfItem(ShelfKind.VIDEO_MARK, "${it.uri}@${it.positionMs}", it.title,
                        android.text.format.DateUtils.formatElapsedTime(it.positionMs.coerceAtLeast(0) / 1000), it.positionMs, it.uri))
                }
            }.distinctBy { it.key }
        }
    }
    fun open(item: ShelfItem) {
        when (item.kind) {
            ShelfKind.ALBUM -> navigate(Screen.AlbumDetail.createRoute(item.id.toLong()))
            ShelfKind.LIST -> navigate(Screen.PlaylistDetail.createRoute(item.id))
            ShelfKind.VIDEO_FOLDER -> navigate(Screen.VideoFolderDetail.createRoute(item.id))
            ShelfKind.MUSIC_FOLDER -> play(songs.filter { it.path.substringBeforeLast('/', "") == item.id }, 0, item.name)
            ShelfKind.VIDEO, ShelfKind.VIDEO_MARK -> videos.firstOrNull { it.contentUriString == item.source }?.let {
                watch(it, if (item.kind == ShelfKind.VIDEO_MARK) item.position else -1L)
            }
            else -> songs.firstOrNull { it.id == item.source }?.let { play(listOf(it), item.position, item.name) }
        }
    }
    val indexed = remember(catalog, wanted) {
        catalog.asSequence().filter { wanted[it.kind.name]?.contains(it.id) == true }.associateBy { it.key }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(onClick = { manager = true; linking = false; pairSong = null },
            leadingIcon = { Icon(Icons.Rounded.Add, null, Modifier.size(18.dp)) },
            label = { Text(stringResource(R.string.hub_pins)) })
        prefs.homePins.forEach { key ->
            val item = indexed[key] ?: return@forEach
            if (mode != HomeMode.ALL && item.kind.video != (mode == HomeMode.VIDEO)) return@forEach
            SuggestionChip(onClick = { open(item) }, label = {
                Text(item.name, Modifier.widthIn(max = 155.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            })
        }
        if (mode == HomeMode.ALL && songs.isNotEmpty() && videos.isNotEmpty()) {
            AssistChip(onClick = { manager = true; linking = true; pairSong = null },
                label = { Text(stringResource(R.string.hub_link)) })
        }
    }
    if (prefs.mediaPairs.isNotEmpty()) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            prefs.mediaPairs.forEach { (id, uri) ->
                val audio = indexed["SONG:$id"] ?: return@forEach
                val movie = indexed["VIDEO:$uri"] ?: return@forEach
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).widthIn(max = 245.dp)) {
                        Text(audio.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row {
                            TextButton(onClick = { open(audio) }) { Text(stringResource(R.string.home_scope_music)) }
                            TextButton(onClick = { open(movie) }) { Text(stringResource(R.string.home_scope_video)) }
                            TextButton(onClick = { update { it.copy(mediaPairs = it.mediaPairs - id) } }) {
                                Text(stringResource(R.string.hub_unlink))
                            }
                        }
                    }
                }
            }
        }
    }
    if (!manager) return
    val kind = if (!linking) category else if (pairSong == null) ShelfKind.SONG else ShelfKind.VIDEO
    var query by remember(kind) { mutableStateOf("") }
    val results by produceState(emptyList<ShelfItem>(), catalog, kind, query, prefs.homePins) {
        value = emptyList()
        value = withContext(Dispatchers.Default) {
            val pinned = prefs.homePins.toHashSet()
            catalog.filter { it.kind == kind && (it.name.contains(query, true) || it.detail.contains(query, true)) }
                .sortedByDescending { it.key in pinned }
        }
    }
    AlertDialog(
        onDismissRequest = { manager = false },
        title = { Text(stringResource(if (!linking) R.string.hub_pins else if (pairSong == null)
            R.string.hub_pick_song else R.string.hub_pick_video)) },
        text = {
            Column {
                if (!linking) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ShelfKind.entries.forEach { option ->
                        FilterChip(selected = kind == option, onClick = { category = option },
                            label = { Text(stringResource(option.label)) })
                    }
                }
                OutlinedTextField(query, { query = it }, singleLine = true,
                    label = { Text(stringResource(R.string.search)) })
                LazyColumn(Modifier.heightIn(max = 330.dp)) {
                    items(results, key = { it.key }) { item ->
                        ListItem(
                            headlineContent = { Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { if (item.detail.isNotBlank()) Text(item.detail, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { if (!linking && item.key in prefs.homePins) Icon(Icons.Rounded.Check, stringResource(R.string.hub_pinned)) },
                            modifier = Modifier.clickable {
                                if (item.kind == kind) when {
                                    !linking -> update { it.copy(homePins = HomeLibrary.toggle(it.homePins, item.key)) }
                                    pairSong == null -> pairSong = item.id
                                    else -> {
                                        val song = pairSong ?: return@clickable
                                        update { it.copy(mediaPairs = HomeLibrary.pair(it.mediaPairs, song, item.id)) }
                                        manager = false
                                    }
                                }
                            }
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { manager = false }) { Text(stringResource(android.R.string.ok)) } }
    )
}
