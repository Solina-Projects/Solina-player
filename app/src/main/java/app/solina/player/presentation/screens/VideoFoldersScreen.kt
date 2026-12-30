package app.solina.player.presentation.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.solina.player.R
import app.solina.player.data.model.VideoFolder
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.VideoPlaylistEntry
import app.solina.player.data.model.VideoProgressEntry
import app.solina.player.data.model.groupVideosByFolder
import app.solina.player.data.model.parentFolderPath
import app.solina.player.presentation.components.D3Reveal
import app.solina.player.presentation.components.ExpressiveScrollBar
import app.solina.player.presentation.components.LibraryGradientHeader
import app.solina.player.presentation.components.LibraryHeaderButton
import app.solina.player.presentation.components.LibraryListCard
import app.solina.player.presentation.components.LibraryMainActionPill
import app.solina.player.presentation.components.LibraryTogglePill
import app.solina.player.presentation.components.LibraryTrailingCircleButton
import app.solina.player.presentation.components.SolinaFolderIcon
import app.solina.player.presentation.components.animatedScrollbarInset
import app.solina.player.presentation.utils.SegmentedItemShapeDefaults
import app.solina.player.presentation.utils.getSegmentedItemShape
import app.solina.player.ui.theme.LocalShowScrollbar
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.presentation.components.VideoSelectionActionsHost
import app.solina.player.presentation.components.LocalFloatingOverlayBottomClearance
import app.solina.player.presentation.components.VideoHiddenFoldersBanner
import app.solina.player.presentation.components.VideoLibraryEmptyState
import app.solina.player.presentation.components.rememberVideoAccessState
import app.solina.player.presentation.components.VideoSelectionCheckOverlay
import app.solina.player.presentation.components.VideoThumbnail
import app.solina.player.presentation.components.rememberRevealedKeys
import app.solina.player.presentation.components.subcomps.SelectionActionRow
import app.solina.player.presentation.navigation.Screen
import app.solina.player.presentation.navigation.navigateSafely
import app.solina.player.presentation.viewmodel.AppearanceViewModel
import app.solina.player.presentation.viewmodel.VideoViewModel
import app.solina.player.utils.formatDuration

private enum class FolderViewMode { ALL_FOLDERS, FILES, FOLDERS }

/**
 * Video folders (bottom-bar feedback, 2026-11-16): the video bottom bar's
 * Folders button replaces the music Library button. Videos are grouped by
 * their parent folder on the device; each folder shows its video count and
 * total duration, a Play-all button, and opens its videos on tap.
 *
 * Folders + Player feedback (2026-11-16): a settings dialog (View Mode /
 * Layout / Sort, mirroring the reference app's dialog) and a search field.
 * View mode, layout and sort are persisted in DataStore. The video
 * mini-player bar above the bottom bar is the resume affordance now
 * (bug-fix 2026-11-17: the old floating Resume button sat in exactly the
 * same spot as the video bar and showed through behind it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoFoldersScreen(
    navController: NavController,
    videoViewModel: VideoViewModel = hiltViewModel()
) {
    val videos by videoViewModel.videos.collectAsStateWithLifecycle()
    val rawVideoCount by videoViewModel.rawVideoCount.collectAsStateWithLifecycle()
    val hiddenFolderCount by videoViewModel.hiddenFolderCount.collectAsStateWithLifecycle()
    val videosLoaded by videoViewModel.videosLoaded.collectAsStateWithLifecycle()
    val videoAccess = rememberVideoAccessState { videoViewModel.refreshVideos() }
    val progressMap by videoViewModel.videoProgressMap.collectAsStateWithLifecycle()
    val favouriteUris by videoViewModel.favouriteVideoUris.collectAsStateWithLifecycle()
    val playlistEntries by videoViewModel.videoPlaylistEntries.collectAsStateWithLifecycle()
    // Long-press multi-selection: files AND folders. Long-pressing a
    // folder selects all the videos inside it; deleting the selection
    // (bottom-sheet Delete) deletes those videos, so a folder whose
    // videos are all deleted disappears from the list.
    val selectedUris by videoViewModel.selectedVideoUris.collectAsStateWithLifecycle()
    val isSelectionMode by videoViewModel.isVideoSelectionMode.collectAsStateWithLifecycle()
    val haptic = LocalHapticFeedback.current
    BackHandler(enabled = isSelectionMode) {
        videoViewModel.clearVideoSelection()
    }
    var manageHidden by remember { mutableStateOf(false) }
    if (manageHidden) {
        val folders by videoViewModel.folderVisibility.collectAsStateWithLifecycle(initialValue = emptyList())
        AlertDialog(
            onDismissRequest = { manageHidden = false },
            title = { Text(stringResource(R.string.study_folders)) },
            text = {
                Column {
                    Text(stringResource(R.string.study_disclaimer))
                    androidx.compose.foundation.lazy.LazyColumn {
                        items(folders, key = { it.first }) { (path, hidden) ->
                            TextButton(onClick = { videoViewModel.toggleFolder(path) }) {
                                Text(stringResource(if (hidden) R.string.study_show else R.string.study_hide) + " · " + path)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { manageHidden = false }) { Text(stringResource(android.R.string.ok)) } }
        )
    }
    var showFavouritesDialog by remember { mutableStateOf(false) }
    var showPlaylistDialog by remember { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(FolderSort.NAME) }
    var showPaths by rememberSaveable { mutableStateOf(false) }

    // Persisted settings (Folders + Player, 2026-11-16).
    val isGrid by videoViewModel.isVideoFoldersGridView.collectAsStateWithLifecycle()
    val viewModeName by videoViewModel.videoFoldersViewMode.collectAsStateWithLifecycle()
    val sortName by videoViewModel.videoFoldersSort.collectAsStateWithLifecycle()
    val sortAscending by videoViewModel.videoFoldersSortAscending.collectAsStateWithLifecycle()

    val viewMode = runCatching { FolderViewMode.valueOf(viewModeName) }
        .getOrElse { FolderViewMode.FOLDERS }
    val folderSort = runCatching { FolderSort.valueOf(sortName) }
        .getOrElse { FolderSort.TITLE }

    var showSettings by rememberSaveable { mutableStateOf(false) }

    val folders = remember(videos, folderSort, sortAscending) {
        val grouped = groupVideosByFolder(videos)
        val comparator: Comparator<VideoFolder> = when (folderSort) {
            FolderSort.TITLE -> compareBy { it.name.lowercase() }
            FolderSort.DATE -> compareByDescending<VideoFolder> {
                it.videos.maxOfOrNull { video -> video.dateAddedSec } ?: 0L
            }.thenBy { it.name.lowercase() }
            FolderSort.LENGTH -> compareByDescending<VideoFolder> { it.totalDurationMs }
                .thenBy { it.name.lowercase() }
            FolderSort.SIZE -> compareByDescending<VideoFolder> {
                it.videos.sumOf { video -> video.sizeBytes }
            }.thenBy { it.name.lowercase() }
            FolderSort.RESOLUTION -> compareByDescending<VideoFolder> {
                it.videos.maxOfOrNull { video -> video.width * video.height } ?: 0
            }.thenBy { it.name.lowercase() }
            FolderSort.PATH -> compareBy { it.path.lowercase() }
            FolderSort.TYPE -> compareBy<VideoFolder> {
                it.videos.firstOrNull()?.mimeType.orEmpty()
            }.thenBy { it.name.lowercase() }
            // Kept for the old Name/Count chips: same as TITLE / count.
            FolderSort.NAME -> compareBy { it.name.lowercase() }
            FolderSort.COUNT -> compareByDescending<VideoFolder> { it.videos.size }
                .thenBy { it.name.lowercase() }
        }
        val sorted = grouped.sortedWith(comparator)
        if (sortAscending) sorted else sorted.reversed()
    }

    val flatVideos = remember(videos, folderSort, sortAscending) {
        val comparator: Comparator<VideoItem> = when (folderSort) {
            FolderSort.TITLE, FolderSort.NAME -> compareBy { it.displayTitle.lowercase() }
            FolderSort.DATE -> compareByDescending<VideoItem> { it.dateAddedSec }
                .thenBy { it.displayTitle.lowercase() }
            FolderSort.LENGTH -> compareByDescending<VideoItem> { it.durationMs }
                .thenBy { it.displayTitle.lowercase() }
            FolderSort.SIZE -> compareByDescending<VideoItem> { it.sizeBytes }
                .thenBy { it.displayTitle.lowercase() }
            FolderSort.RESOLUTION -> compareByDescending<VideoItem> { it.width * it.height }
                .thenBy { it.displayTitle.lowercase() }
            FolderSort.PATH -> compareBy { it.path.orEmpty().lowercase() }
            FolderSort.TYPE -> compareBy<VideoItem> { it.mimeType.orEmpty() }
                .thenBy { it.displayTitle.lowercase() }
            FolderSort.COUNT -> compareBy { it.displayTitle.lowercase() }
        }
        val sorted = videos.sortedWith(comparator)
        if (sortAscending) sorted else sorted.reversed()
    }

    // Home monitor round 2 (2026-12-02): the separate in-section search is
    // gone — search lives in the unified Search screen now. "Play all"
    // plays exactly what is shown on screen.
    val playAllVideos = remember(viewMode, flatVideos, folders) {
        if (viewMode == FolderViewMode.FILES) flatVideos
        else folders.flatMap { it.videos }
    }

    if (showFavouritesDialog) {
        val favVideos = remember(videos, favouriteUris) {
            videos.filter { it.contentUriString in favouriteUris }
        }
        VideoFavouritesCollectionDialog(
            videos = favVideos,
            onPlayVideo = { video, queue ->
                showFavouritesDialog = false
                navController.navigateSafely(
                    Screen.VideoPlayer.createRoute(
                        startUri = video.contentUriString,
                        queueUris = queue.map { it.contentUriString }
                    )
                )
            },
            onDismiss = { showFavouritesDialog = false }
        )
    }

    if (showPlaylistDialog) {
        VideoPlaylistCollectionDialog(
            entries = playlistEntries,
            allVideos = videos,
            onPlayUri = { uri, uris ->
                showPlaylistDialog = false
                navController.navigateSafely(
                    Screen.VideoPlayer.createRoute(
                        startUri = uri,
                        queueUris = uris
                    )
                )
            },
            onRemoveEntry = { uri -> videoViewModel.removeFromVideoPlaylist(uri) },
            onDismiss = { showPlaylistDialog = false }
        )
    }

    if (showSettings) {
        VideoFoldersSettingsDialog(
            onManageHidden = { showSettings = false; manageHidden = true },
            viewMode = viewMode,
            isGrid = isGrid,
            sort = folderSort,
            sortAscending = sortAscending,
            onViewModeChange = { videoViewModel.setVideoFoldersViewMode(it.name) },
            onLayoutChange = { videoViewModel.toggleVideoFoldersViewMode() },
            onSortChange = { videoViewModel.setVideoFoldersSort(it.name) },
            onSortDirectionChange = { videoViewModel.setVideoFoldersSortAscending(it) },
            onOpenVideoCustomization = {
                showSettings = false
                navController.navigateSafely(Screen.VideoCustomization.route)
            },
            onDismiss = { showSettings = false }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            // UI unification (2026-12-30): the identical gradient header,
            // circular tonal buttons and pill tabs as the Music library,
            // so Video folders read as the same design. The title keeps
            // its text, one line at the Music title size; search,
            // favourites, playlist and customize sit at the end of the
            // tab row (the Music pencil slot), settings stays top-end.
            LibraryGradientHeader(
                titleContent = {
                    LibraryHeaderButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.auth_cd_back),
                        onClick = { navController.popBackStack() }
                    )
                    Text(
                        text = stringResource(R.string.video_folders_title),
                        fontFamily = RoundedSans,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 34.sp,
                        letterSpacing = 0.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                },
                actions = {
                    LibraryHeaderButton(
                        icon = Icons.Rounded.Tune,
                        contentDescription = stringResource(R.string.video_folders_settings),
                        onClick = { showSettings = true }
                    )
                },
                belowContent = {
                    LibraryTabRow(
                        labels = listOf(
                            stringResource(R.string.video_folders_sort_name),
                            stringResource(R.string.video_folders_sort_count)
                        ).map { it.uppercase(LocalLocale.current.platformLocale) },
                        // No pill when the settings-dialog sort is neither
                        // Name nor Count, instead of pretending it is Name.
                        selectedIndex = when (folderSort) {
                            FolderSort.TITLE, FolderSort.NAME -> 0
                            FolderSort.COUNT -> 1
                            else -> -1
                        },
                        onTabSelected = { index ->
                            videoViewModel.setVideoFoldersSort(
                                if (index == 0) FolderSort.TITLE.name else FolderSort.COUNT.name
                            )
                        },
                        trailingContent = {
                            Row(
                                modifier = Modifier.padding(start = 4.dp, end = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                LibraryHeaderButton(
                                    icon = Icons.Rounded.Search,
                                    contentDescription = stringResource(R.string.video_folders_search_hint),
                                    onClick = {
                                        navController.navigateSafely(Screen.Search.route)
                                    }
                                )
                                LibraryHeaderButton(
                                    icon = Icons.Rounded.Favorite,
                                    contentDescription = stringResource(R.string.video_favourites_title),
                                    onClick = { showFavouritesDialog = true }
                                )
                                LibraryHeaderButton(
                                    icon = Icons.Rounded.PlaylistPlay,
                                    contentDescription = stringResource(R.string.video_playlist_title),
                                    onClick = { showPlaylistDialog = true }
                                )
                                LibraryHeaderButton(
                                    icon = Icons.Rounded.DashboardCustomize,
                                    contentDescription = stringResource(R.string.video_customize_title),
                                    onClick = {
                                        navController.navigateSafely(Screen.VideoCustomization.route)
                                    }
                                )
                            }
                        }
                    )
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            // Music action row: tertiary Play all pill at the start (the
            // Shuffle spot), the count as the breadcrumb-style label,
            // then the grouped layout + sort tonal circles at the end.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, start = 10.dp, end = 10.dp)
                    .height(42.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (playAllVideos.isNotEmpty()) {
                    LibraryMainActionPill(
                        text = stringResource(R.string.video_play_all),
                        icon = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        onClick = {
                            navController.navigateSafely(
                                Screen.VideoPlayer.createRoute(
                                    startUri = playAllVideos.first().contentUriString,
                                    queueUris = playAllVideos.map { it.contentUriString }
                                )
                            )
                        }
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Text(
                    text = pluralStringResource(R.plurals.video_count, playAllVideos.size, playAllVideos.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    fontFamily = RoundedSans,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                androidx.compose.material3.FilledTonalIconButton(
                    onClick = { videoViewModel.toggleVideoFoldersViewMode() },
                    shape = RoundedCornerShape(
                        topStart = 26.dp, bottomStart = 26.dp,
                        topEnd = 8.dp, bottomEnd = 8.dp
                    ),
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = if (isGrid) Icons.Rounded.ViewList else Icons.Rounded.GridView,
                        contentDescription = stringResource(
                            if (isGrid) R.string.video_folders_layout_list
                            else R.string.video_folders_layout_grid
                        )
                    )
                }
                Spacer(Modifier.width(4.dp))
                androidx.compose.material3.FilledTonalIconButton(
                    onClick = { showSettings = true },
                    shape = RoundedCornerShape(
                        topStart = 8.dp, bottomStart = 8.dp,
                        topEnd = 26.dp, bottomEnd = 26.dp
                    ),
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Sort,
                        contentDescription = stringResource(R.string.cd_sort_options)
                    )
                }
            }
            // Show-paths in the same pill language, not a foreign row.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 2.dp)
            ) {
                LibraryTogglePill(
                    label = stringResource(R.string.video_folders_show_paths),
                    checked = showPaths,
                    onCheckedChange = { showPaths = it }
                )
            }
            if (videos.isNotEmpty() && hiddenFolderCount > 0) {
                Spacer(Modifier.height(8.dp))
                VideoHiddenFoldersBanner(
                    hiddenFolderCount = hiddenFolderCount,
                    onShowAllFolders = { videoViewModel.clearHiddenFolders() },
                    onManageHiddenFolders = { manageHidden = true },
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            // Selection action row — in every view mode now that folders
            // are selectable too. "Select all" selects what is shown:
            // the visible files in Files mode, the videos of the visible
            // folders in the folder modes.
            if (isSelectionMode) {
                SelectionActionRow(
                    selectedCount = selectedUris.size,
                    onSelectAll = {
                        val uris = if (viewMode == FolderViewMode.FILES) {
                            flatVideos.map { it.contentUriString }
                        } else {
                            folders.flatMap { it.videos }
                                .map { it.contentUriString }
                        }
                        videoViewModel.selectAllVideos(uris)
                    },
                    onDeselect = { videoViewModel.clearVideoSelection() },
                    onOptionsClick = { videoViewModel.openVideoSelectionSheet() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                )
                Spacer(Modifier.height(8.dp))
            }
            if (videos.isEmpty()) {
                VideoLibraryEmptyState(
                    hasVideoAccess = videoAccess.granted,
                    onRequestVideoAccess = videoAccess.request,
                    videosLoaded = videosLoaded,
                    rawVideoCount = rawVideoCount,
                    hiddenFolderCount = hiddenFolderCount,
                    onShowAllFolders = { videoViewModel.clearHiddenFolders() },
                    onManageHiddenFolders = { manageHidden = true },
                    onRefresh = { videoViewModel.refreshVideos() },
                    modifier = Modifier.fillMaxSize()
                )
            } else if (viewMode == FolderViewMode.FILES) {
                VideoFilesList(
                    videos = flatVideos,
                    progressMap = progressMap,
                    isGrid = isGrid,
                    navController = navController,
                    selectedUris = selectedUris,
                    isSelectionMode = isSelectionMode,
                    onVideoToggle = { video ->
                        videoViewModel.toggleVideoSelection(video.contentUriString)
                    },
                    onVideoLongClick = { video ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        videoViewModel.enterVideoSelection(video.contentUriString)
                    }
                )
            } else {
                VideoFolderList(
                    folders = folders,
                    isGrid = isGrid,
                    showPaths = showPaths,
                    showAllVideosCard = viewMode == FolderViewMode.ALL_FOLDERS &&
                        playAllVideos.isNotEmpty(),
                    allVideosCount = videos.size,
                    allVideosDurationMs = videos.sumOf { it.durationMs },
                    onAllVideosClick = {
                        navController.navigateSafely(
                            Screen.VideoPlayer.createRoute(
                                startUri = playAllVideos.first().contentUriString,
                                queueUris = playAllVideos.map { it.contentUriString }
                            )
                        )
                    },
                    navController = navController,
                    selectedUris = selectedUris,
                    isSelectionMode = isSelectionMode,
                    onFolderToggle = { folder ->
                        videoViewModel.toggleFolderSelection(folder)
                    },
                    onFolderLongClick = { folder ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        videoViewModel.enterFolderSelection(folder)
                    }
                )
            }
        }
        // Round 22: selection bottom sheet + dialogs + permission launchers.
        VideoSelectionActionsHost(
            videoViewModel = videoViewModel,
            allVideos = videos,
            onPlayVideos = { selected ->
                if (selected.isNotEmpty()) {
                    videoViewModel.clearVideoSelection()
                    navController.navigateSafely(
                        Screen.VideoPlayer.createRoute(
                            startUri = selected.first().contentUriString,
                            queueUris = selected.map { it.contentUriString }
                        )
                    )
                }
            }
        )
    }
}

/** Sort keys for folders and files. NAME / COUNT are the old quick chips. */
private enum class FolderSort { TITLE, DATE, LENGTH, SIZE, RESOLUTION, PATH, TYPE, NAME, COUNT }

@Composable
private fun VideoFolderList(
    folders: List<VideoFolder>,
    isGrid: Boolean,
    showPaths: Boolean,
    showAllVideosCard: Boolean,
    allVideosCount: Int,
    allVideosDurationMs: Long,
    onAllVideosClick: () -> Unit,
    navController: NavController,
    // Folder selection: long-press selects the folder's videos.
    selectedUris: Set<String> = emptySet(),
    isSelectionMode: Boolean = false,
    onFolderToggle: (VideoFolder) -> Unit = {},
    onFolderLongClick: (VideoFolder) -> Unit = {}
) {
    // Music list tokens: 12 dp start inset, animated scrollbar inset at
    // the end, 4 dp between segmented cards, floating-bar clearance.
    val bottomClearance = LocalFloatingOverlayBottomClearance.current
    val isFolderSelected: (VideoFolder) -> Boolean = { folder ->
        folder.videos.isNotEmpty() &&
            folder.videos.all { it.contentUriString in selectedUris }
    }
    val revealedKeys = rememberRevealedKeys()
    val itemCount = folders.size + if (showAllVideosCard) 1 else 0
    if (isGrid) {
        val gridState = rememberLazyGridState()
        Box(modifier = Modifier.fillMaxSize()) {
            val showScrollbar = LocalShowScrollbar.current &&
                (gridState.canScrollForward || gridState.canScrollBackward)
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 150.dp),
                state = gridState,
                modifier = Modifier
                    .padding(start = 12.dp, end = animatedScrollbarInset(showScrollbar, 22.dp, 12.dp))
                    .fillMaxSize()
                    .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (showAllVideosCard) {
                    item {
                        AllVideosCard(
                            count = allVideosCount,
                            durationMs = allVideosDurationMs,
                            onClick = onAllVideosClick,
                            grid = true
                        )
                    }
                }
                itemsIndexed(folders, key = { _, folder -> folder.path.ifBlank { "unknown" } }) { index, folder ->
                    D3Reveal(
                        key = folder.path.ifBlank { "unknown" },
                        index = index,
                        revealed = revealedKeys
                    ) {
                        VideoFolderGridCard(
                            folder = folder,
                            showPath = showPaths,
                            selected = isFolderSelected(folder),
                            onLongClick = { onFolderLongClick(folder) },
                            onClick = {
                                if (isSelectionMode) {
                                    onFolderToggle(folder)
                                } else {
                                    navController.navigateSafely(
                                        Screen.VideoFolderDetail.createRoute(folder.path)
                                    )
                                }
                            },
                            onPlayAll = {
                                navController.navigateSafely(
                                    Screen.VideoPlayer.createRoute(
                                        startUri = folder.videos.first().contentUriString,
                                        queueUris = folder.videos.map { it.contentUriString }
                                    )
                                )
                            }
                        )
                    }
                }
            }
            ExpressiveScrollBar(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp, top = 16.dp, bottom = bottomClearance + 16.dp),
                gridState = gridState
            )
        }
    } else {
        val listState = rememberLazyListState()
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .padding(
                        start = 12.dp,
                        end = animatedScrollbarInset(
                            LocalShowScrollbar.current &&
                                (listState.canScrollForward || listState.canScrollBackward),
                            22.dp, 12.dp
                        )
                    )
                    .fillMaxSize()
                    .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (showAllVideosCard) {
                    item {
                        AllVideosCard(
                            count = allVideosCount,
                            durationMs = allVideosDurationMs,
                            onClick = onAllVideosClick,
                            shape = getSegmentedItemShape(0, itemCount)
                        )
                    }
                }
                itemsIndexed(folders, key = { _, folder -> folder.path.ifBlank { "unknown" } }) { index, folder ->
                    D3Reveal(
                        key = folder.path.ifBlank { "unknown" },
                        index = index,
                        revealed = revealedKeys
                    ) {
                        VideoFolderRow(
                            folder = folder,
                            showPath = showPaths,
                            selected = isFolderSelected(folder),
                            shape = getSegmentedItemShape(
                                index + if (showAllVideosCard) 1 else 0,
                                itemCount
                            ),
                            onLongClick = { onFolderLongClick(folder) },
                            onClick = {
                                if (isSelectionMode) {
                                    onFolderToggle(folder)
                                } else {
                                    navController.navigateSafely(
                                        Screen.VideoFolderDetail.createRoute(folder.path)
                                    )
                                }
                            },
                            onPlayAll = {
                                navController.navigateSafely(
                                    Screen.VideoPlayer.createRoute(
                                        startUri = folder.videos.first().contentUriString,
                                        queueUris = folder.videos.map { it.contentUriString }
                                    )
                                )
                            }
                        )
                    }
                }
            }
            ExpressiveScrollBar(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp, top = 16.dp, bottom = bottomClearance + 16.dp),
                listState = listState
            )
        }
    }
}

@Composable
internal fun VideoFilesList(
    videos: List<VideoItem>,
    progressMap: Map<String, VideoProgressEntry>,
    isGrid: Boolean,
    navController: NavController,
    selectedUris: Set<String> = emptySet(),
    isSelectionMode: Boolean = false,
    onVideoToggle: (VideoItem) -> Unit = {},
    onVideoLongClick: (VideoItem) -> Unit = {}
) {
    val bottomClearance = LocalFloatingOverlayBottomClearance.current
    val revealedKeys = rememberRevealedKeys()
    if (isGrid) {
        val gridState = rememberLazyGridState()
        Box(modifier = Modifier.fillMaxSize()) {
            val showScrollbar = LocalShowScrollbar.current &&
                (gridState.canScrollForward || gridState.canScrollBackward)
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 150.dp),
                state = gridState,
                modifier = Modifier
                    .padding(start = 12.dp, end = animatedScrollbarInset(showScrollbar, 22.dp, 12.dp))
                    .fillMaxSize()
                    .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                    D3Reveal(
                        key = video.id,
                        index = index,
                        revealed = revealedKeys
                    ) {
                        VideoFileGridCard(
                            video = video,
                            progressFraction = progressMap[video.contentUriString]?.fraction ?: 0f,
                            selected = video.contentUriString in selectedUris,
                            onLongClick = { onVideoLongClick(video) },
                            onClick = {
                                if (isSelectionMode) {
                                    onVideoToggle(video)
                                } else {
                                    navController.navigateSafely(
                                        Screen.VideoPlayer.createRoute(
                                            startUri = video.contentUriString,
                                            queueUris = videos.map { it.contentUriString }
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            }
            ExpressiveScrollBar(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp, top = 16.dp, bottom = bottomClearance + 16.dp),
                gridState = gridState
            )
        }
    } else {
        val listState = rememberLazyListState()
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .padding(
                        start = 12.dp,
                        end = animatedScrollbarInset(
                            LocalShowScrollbar.current &&
                                (listState.canScrollForward || listState.canScrollBackward),
                            22.dp, 12.dp
                        )
                    )
                    .fillMaxSize()
                    .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                    D3Reveal(
                        key = video.id,
                        index = index,
                        revealed = revealedKeys
                    ) {
                        VideoFileRow(
                            video = video,
                            progressFraction = progressMap[video.contentUriString]?.fraction ?: 0f,
                            selected = video.contentUriString in selectedUris,
                            shape = getSegmentedItemShape(index, videos.size),
                            onLongClick = { onVideoLongClick(video) },
                            onClick = {
                                if (isSelectionMode) {
                                    onVideoToggle(video)
                                } else {
                                    navController.navigateSafely(
                                        Screen.VideoPlayer.createRoute(
                                            startUri = video.contentUriString,
                                            queueUris = videos.map { it.contentUriString }
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            }
            ExpressiveScrollBar(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp, top = 16.dp, bottom = bottomClearance + 16.dp),
                listState = listState
            )
        }
    }
}

@Composable
private fun AllVideosCard(
    count: Int,
    durationMs: Long,
    onClick: () -> Unit,
    shape: androidx.compose.ui.graphics.Shape = SegmentedItemShapeDefaults.CardSingleShape,
    grid: Boolean = false
) {
    // Same card as a folder row, with tertiary folder tones so the
    // aggregate entry is told apart from a real folder at a glance.
    LibraryListCard(
        shape = if (grid) SegmentedItemShapeDefaults.LibraryContainerShape else shape,
        selected = false,
        onClick = onClick
    ) {
        if (grid) {
            Column(modifier = Modifier.padding(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SolinaFolderIcon(
                        size = 56.dp,
                        tileColor = MaterialTheme.colorScheme.tertiaryContainer,
                        backColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.38f),
                        frontColor = MaterialTheme.colorScheme.tertiary
                    )
                    Spacer(Modifier.weight(1f))
                    LibraryTrailingCircleButton(
                        icon = Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.video_play_all),
                        onClick = onClick
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.video_all_videos),
                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = RoundedSans),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.video_folder_summary_plural,
                        count,
                        count,
                        formatDuration(durationMs)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        } else {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SolinaFolderIcon(
                    size = 50.dp,
                    tileColor = MaterialTheme.colorScheme.tertiaryContainer,
                    backColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.38f),
                    frontColor = MaterialTheme.colorScheme.tertiary
                )
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.video_all_videos),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = pluralStringResource(
                            R.plurals.video_folder_summary_plural,
                            count,
                            count,
                            formatDuration(durationMs)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                LibraryTrailingCircleButton(
                    icon = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.video_play_all),
                    onClick = onClick
                )
            }
        }
    }
}

@Composable
private fun VideoFolderRow(
    folder: VideoFolder,
    showPath: Boolean,
    onClick: () -> Unit,
    onPlayAll: () -> Unit,
    selected: Boolean = false,
    onLongClick: () -> Unit = {},
    shape: androidx.compose.ui.graphics.Shape = SegmentedItemShapeDefaults.CardSingleShape
) {
    val folderName = folder.name.ifBlank {
        stringResource(R.string.video_folder_unknown)
    }
    // Identical tokens to the Music folder card: surfaceContainerLow,
    // segmented shape, 12 dp padding, 50 dp tile, bold titleMedium,
    // bodySmall muted subtitle; play + chevron in the tonal circles
    // the song rows use for heart + overflow.
    LibraryListCard(
        shape = shape,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SolinaFolderIcon(size = 50.dp)
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = folderName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.video_folder_summary_plural,
                        folder.videos.size,
                        folder.videos.size,
                        formatDuration(folder.totalDurationMs)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showPath && folder.path.isNotBlank()) {
                    Text(
                        text = folder.path,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            LibraryTrailingCircleButton(
                icon = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.video_play_all),
                onClick = onPlayAll
            )
            Spacer(Modifier.width(8.dp))
            if (selected) {
                VideoSelectionCheckOverlay(selected = true)
            } else {
                LibraryTrailingCircleButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                    contentDescription = null,
                    onClick = null,
                    iconSize = 18.dp
                )
            }
        }
    }
}

@Composable
private fun VideoFolderGridCard(
    folder: VideoFolder,
    showPath: Boolean,
    onClick: () -> Unit,
    onPlayAll: () -> Unit,
    selected: Boolean = false,
    onLongClick: () -> Unit = {}
) {
    val folderName = folder.name.ifBlank {
        stringResource(R.string.video_folder_unknown)
    }
    // Music folder-playlist grid card tokens: container shape, 10 dp
    // padding, bold RoundedSans title, bodySmall subtitle.
    LibraryListCard(
        shape = SegmentedItemShapeDefaults.LibraryContainerShape,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SolinaFolderIcon(size = 56.dp)
                Spacer(Modifier.weight(1f))
                if (selected) {
                    VideoSelectionCheckOverlay(selected = true)
                    Spacer(Modifier.width(8.dp))
                }
                LibraryTrailingCircleButton(
                    icon = Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(R.string.video_play_all),
                    onClick = onPlayAll
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = folderName,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = RoundedSans),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Text(
                text = pluralStringResource(
                    R.plurals.video_folder_summary_plural,
                    folder.videos.size,
                    folder.videos.size,
                    formatDuration(folder.totalDurationMs)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
            if (showPath && folder.path.isNotBlank()) {
                Text(
                    text = folder.path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }
    }
}

@Composable
internal fun VideoFileRow(
    video: VideoItem,
    progressFraction: Float = 0f,
    onClick: () -> Unit,
    selected: Boolean = false,
    onLongClick: () -> Unit = {},
    shape: androidx.compose.ui.graphics.Shape = SegmentedItemShapeDefaults.CardSingleShape,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val listFontScale = appearance.listFontScale
    // Identical tokens to the song row: segmented surfaceContainerLow
    // card, 13/12 dp padding, 50 dp artwork tile at 10 dp radius,
    // semibold bodyLarge title, bodyMedium muted subtitle, tonal
    // trailing circle. Video rows have no heart/overflow action, so
    // the circle carries the existing play affordance.
    LibraryListCard(
        shape = shape,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                VideoThumbnail(
                    video = video,
                    progressFraction = progressFraction,
                    showEpisodeBadge = true,
                    modifier = Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                VideoSelectionCheckOverlay(
                    selected = selected,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = video.displayTitle,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = MaterialTheme.typography.bodyLarge.fontSize * listFontScale
                    ),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = listOfNotNull(
                        formatDuration(video.durationMs),
                        video.formatLabel
                    ).joinToString(" • "),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = MaterialTheme.typography.bodyMedium.fontSize * listFontScale
                    ),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            LibraryTrailingCircleButton(
                icon = Icons.Rounded.PlayArrow,
                contentDescription = null,
                onClick = onClick
            )
        }
    }
}

@Composable
private fun VideoFileGridCard(
    video: VideoItem,
    progressFraction: Float = 0f,
    onClick: () -> Unit,
    selected: Boolean = false,
    onLongClick: () -> Unit = {}
) {
    LibraryListCard(
        shape = SegmentedItemShapeDefaults.LibraryContainerShape,
        selected = selected,
        onClick = onClick,
        onLongClick = onLongClick
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Box {
                VideoThumbnail(
                    video = video,
                    progressFraction = progressFraction,
                    showEpisodeBadge = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(14.dp))
                )
                VideoSelectionCheckOverlay(
                    selected = selected,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = video.displayTitle,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = RoundedSans),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Text(
                text = formatDuration(video.durationMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
        }
    }
}

/**
 * The Folders settings dialog, mirroring the reference app's
 * View Mode / Layout / Sort dialog: View Mode (All folders / Files /
 * Folders), Layout (List / Grid), Sort (Title / Date / Length / Size /
 * Resolution / Path / Type) with A to Z / Z to A direction.
 *
 * The reference also has "Played time", "Status" and "Frame rate" sorts
 * plus "Fields" and "Advanced" sections — MediaStore gives this app no
 * per-video play history, watch status or frame rate, so those are left
 * out rather than shown as dead controls.
 *
 * Home-entry + Player feedback (2026-11-16): the old dialog put the three
 * View Mode chips in a single non-wrapping [Row] inside the narrow
 * AlertDialog text area. The three chips did not fit, so the last one
 * ("Folders") was squeezed to ~one character wide and its label wrapped
 * vertically, one letter per line — the "folder filter is broken" the user
 * reported. Every chip group here is now a [FlowRow] that wraps onto a
 * second row instead of squeezing, and every chip label is a single
 * non-wrapping line, so no label can ever render vertically.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun VideoFoldersSettingsDialog(
    onManageHidden: () -> Unit,
    viewMode: FolderViewMode,
    isGrid: Boolean,
    sort: FolderSort,
    sortAscending: Boolean,
    onViewModeChange: (FolderViewMode) -> Unit,
    onLayoutChange: () -> Unit,
    onSortChange: (FolderSort) -> Unit,
    onSortDirectionChange: (Boolean) -> Unit,
    onOpenVideoCustomization: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.video_folders_settings)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.video_folders_view_mode),
                    style = MaterialTheme.typography.titleMedium
                )
                val vaultContext = androidx.compose.ui.platform.LocalContext.current
                TextButton(onClick = {
                    onDismiss()
                    vaultContext.startActivity(android.content.Intent(vaultContext, app.solina.player.vault.VaultActivity::class.java))
                }) { Text(stringResource(R.string.vault_title)) }
                TextButton(onClick = onManageHidden) { Text(stringResource(R.string.study_folders)) }
                // Two rows on a phone: "All folders" + "Files" on the first,
                // "Folders" on the second — FlowRow wraps instead of squeezing.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = viewMode == FolderViewMode.ALL_FOLDERS,
                        onClick = { onViewModeChange(FolderViewMode.ALL_FOLDERS) },
                        label = {
                            Text(
                                text = stringResource(R.string.video_folders_view_all),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.FolderCopy,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                    FilterChip(
                        selected = viewMode == FolderViewMode.FILES,
                        onClick = { onViewModeChange(FolderViewMode.FILES) },
                        label = {
                            Text(
                                text = stringResource(R.string.video_folders_view_files),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Description,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                    FilterChip(
                        selected = viewMode == FolderViewMode.FOLDERS,
                        onClick = { onViewModeChange(FolderViewMode.FOLDERS) },
                        label = {
                            Text(
                                text = stringResource(R.string.video_folders_view_folders),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
                Text(
                    text = stringResource(R.string.video_folders_layout),
                    style = MaterialTheme.typography.titleMedium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !isGrid,
                        onClick = { if (isGrid) onLayoutChange() },
                        label = {
                            Text(
                                text = stringResource(R.string.video_folders_layout_list),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.ViewList,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                    FilterChip(
                        selected = isGrid,
                        onClick = { if (!isGrid) onLayoutChange() },
                        label = {
                            Text(
                                text = stringResource(R.string.video_folders_layout_grid),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.GridView,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
                Text(
                    text = stringResource(R.string.video_folders_sort),
                    style = MaterialTheme.typography.titleMedium
                )
                val sortOptions = listOf(
                    FolderSort.TITLE to R.string.video_folders_sort_title,
                    FolderSort.DATE to R.string.video_folders_sort_date,
                    FolderSort.LENGTH to R.string.video_folders_sort_length,
                    FolderSort.SIZE to R.string.video_folders_sort_size,
                    FolderSort.RESOLUTION to R.string.video_folders_sort_resolution,
                    FolderSort.PATH to R.string.video_folders_sort_path,
                    FolderSort.TYPE to R.string.video_folders_sort_type
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    sortOptions.forEach { (option, labelRes) ->
                        FilterChip(
                            selected = sort == option,
                            onClick = { onSortChange(option) },
                            label = {
                                Text(
                                    text = stringResource(labelRes),
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (sortAscending) {
                        FilledTonalButton(onClick = { }) {
                            Text(text = "↑ " + stringResource(R.string.video_folders_sort_a_to_z))
                        }
                        OutlinedButton(onClick = { onSortDirectionChange(false) }) {
                            Text(text = "↓ " + stringResource(R.string.video_folders_sort_z_to_a))
                        }
                    } else {
                        OutlinedButton(onClick = { onSortDirectionChange(true) }) {
                            Text(text = "↑ " + stringResource(R.string.video_folders_sort_a_to_z))
                        }
                        FilledTonalButton(onClick = { }) {
                            Text(text = "↓ " + stringResource(R.string.video_folders_sort_z_to_a))
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onOpenVideoCustomization) {
                Text(text = stringResource(R.string.video_customize_title))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.ok))
            }
        }
    )
}

/**
 * One folder's videos, newest first. Reached from [VideoFoldersScreen];
 * tapping a video opens the video player, Play all plays the folder as
 * one queue.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoFolderDetailScreen(
    navController: NavController,
    folderPathArg: String,
    videoViewModel: VideoViewModel = hiltViewModel()
) {
    // Navigation already decoded the route argument; decoding again would
    // mangle folder names containing % or + (same double-decode bug as the
    // video player URI).
    val folderPath = folderPathArg
    val allVideos by videoViewModel.videos.collectAsStateWithLifecycle()
    val progressMap by videoViewModel.videoProgressMap.collectAsStateWithLifecycle()
    val folderVideos = remember(allVideos, folderPath) {
        app.solina.player.data.model.EpisodeOrder.sorted(allVideos.filter { it.parentFolderPath() == folderPath })
    }
    val folderName = folderPath.substringAfterLast('/').ifBlank {
        stringResource(R.string.video_folder_unknown)
    }
    // Round 22: long-press multi-selection (mirrors the music library).
    val selectedUris by videoViewModel.selectedVideoUris.collectAsStateWithLifecycle()
    val isSelectionMode by videoViewModel.isVideoSelectionMode.collectAsStateWithLifecycle()
    val haptic = LocalHapticFeedback.current
    BackHandler(enabled = isSelectionMode) {
        videoViewModel.clearVideoSelection()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            LibraryGradientHeader(
                titleContent = {
                    LibraryHeaderButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.auth_cd_back),
                        onClick = { navController.popBackStack() }
                    )
                    Text(
                        text = folderName,
                        fontFamily = RoundedSans,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 34.sp,
                        letterSpacing = 0.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                },
                actions = {
                    LibraryHeaderButton(
                        icon = Icons.Rounded.DashboardCustomize,
                        contentDescription = stringResource(R.string.video_customize_title),
                        onClick = {
                            navController.navigateSafely(Screen.VideoCustomization.route)
                        }
                    )
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, start = 10.dp, end = 10.dp)
                    .height(42.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (folderVideos.isNotEmpty()) {
                    LibraryMainActionPill(
                        text = stringResource(R.string.video_play_all),
                        icon = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        onClick = {
                            navController.navigateSafely(
                                Screen.VideoPlayer.createRoute(
                                    startUri = folderVideos.first().contentUriString,
                                    queueUris = folderVideos.map { it.contentUriString }
                                )
                            )
                        }
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Text(
                    text = pluralStringResource(
                        R.plurals.video_folder_summary_plural,
                        folderVideos.size,
                        folderVideos.size,
                        formatDuration(folderVideos.sumOf { it.durationMs })
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    fontFamily = RoundedSans,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            if (isSelectionMode) {
                SelectionActionRow(
                    selectedCount = selectedUris.size,
                    onSelectAll = {
                        videoViewModel.selectAllVideos(folderVideos.map { it.contentUriString })
                    },
                    onDeselect = { videoViewModel.clearVideoSelection() },
                    onOptionsClick = { videoViewModel.openVideoSelectionSheet() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                )
                Spacer(Modifier.height(8.dp))
            }
            val listState = rememberLazyListState()
            val bottomClearance = LocalFloatingOverlayBottomClearance.current
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .padding(
                            start = 12.dp,
                            end = animatedScrollbarInset(
                                LocalShowScrollbar.current &&
                                    (listState.canScrollForward || listState.canScrollBackward),
                                22.dp, 12.dp
                            )
                        )
                        .fillMaxSize()
                        .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                    contentPadding = PaddingValues(top = 4.dp, bottom = bottomClearance),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(folderVideos, key = { _, video -> video.id }) { index, video ->
                        VideoFileRow(
                            video = video,
                            progressFraction = progressMap[video.contentUriString]?.fraction ?: 0f,
                            selected = video.contentUriString in selectedUris,
                            shape = getSegmentedItemShape(index, folderVideos.size),
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                videoViewModel.enterVideoSelection(video.contentUriString)
                            },
                            onClick = {
                                if (isSelectionMode) {
                                    videoViewModel.toggleVideoSelection(video.contentUriString)
                                } else {
                                    navController.navigateSafely(
                                        Screen.VideoPlayer.createRoute(
                                            startUri = video.contentUriString,
                                            queueUris = folderVideos.map { it.contentUriString }
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
                ExpressiveScrollBar(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 4.dp, top = 16.dp, bottom = bottomClearance + 16.dp),
                    listState = listState
                )
            }
        }
        // Round 22: selection bottom sheet + dialogs + permission launchers.
        VideoSelectionActionsHost(
            videoViewModel = videoViewModel,
            allVideos = allVideos,
            onPlayVideos = { selected ->
                if (selected.isNotEmpty()) {
                    videoViewModel.clearVideoSelection()
                    navController.navigateSafely(
                        Screen.VideoPlayer.createRoute(
                            startUri = selected.first().contentUriString,
                            queueUris = selected.map { it.contentUriString }
                        )
                    )
                }
            }
        )
    }
}


@Composable
private fun VideoFavouritesCollectionDialog(
    videos: List<VideoItem>,
    onPlayVideo: (VideoItem, List<VideoItem>) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.video_favourites_title)) },
        text = {
            if (videos.isEmpty()) {
                Text(
                    text = stringResource(R.string.video_favourites_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(videos, key = { _, video -> video.contentUriString }) { index, video ->
                        VideoFileRow(
                            video = video,
                            shape = getSegmentedItemShape(index, videos.size),
                            onClick = { onPlayVideo(video, videos) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (videos.isNotEmpty()) {
                TextButton(onClick = { onPlayVideo(videos.first(), videos) }) {
                    Text(text = stringResource(R.string.video_play_all))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.video_player_done))
            }
        }
    )
}

@Composable
private fun VideoPlaylistCollectionDialog(
    entries: List<VideoPlaylistEntry>,
    allVideos: List<VideoItem>,
    onPlayUri: (String, List<String>) -> Unit,
    onRemoveEntry: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val videoLookup = remember(allVideos) { allVideos.associateBy { it.contentUriString } }
    val uris = remember(entries) { entries.map { it.uri } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.video_playlist_title)) },
        text = {
            if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.video_playlist_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .clip(SegmentedItemShapeDefaults.LibraryContainerShape),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(entries, key = { _, entry -> entry.uri }) { index, entry ->
                        val matched = videoLookup[entry.uri]
                        LibraryListCard(
                            shape = getSegmentedItemShape(index, entries.size),
                            selected = false,
                            onClick = { onPlayUri(entry.uri, uris) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 13.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (matched != null) {
                                    VideoThumbnail(
                                        video = matched,
                                        showEpisodeBadge = true,
                                        modifier = Modifier
                                            .size(50.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                    )
                                } else {
                                    SolinaFolderIcon(size = 50.dp)
                                }
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = matched?.displayTitle ?: entry.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val dur = matched?.durationMs ?: 0L
                                    if (dur > 0L) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = formatDuration(dur),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                LibraryTrailingCircleButton(
                                    icon = Icons.Rounded.Delete,
                                    contentDescription = null,
                                    onClick = { onRemoveEntry(entry.uri) },
                                    iconSize = 18.dp
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (entries.isNotEmpty()) {
                TextButton(onClick = { onPlayUri(entries.first().uri, uris) }) {
                    Text(text = stringResource(R.string.video_play_all))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.video_player_done))
            }
        }
    )
}
