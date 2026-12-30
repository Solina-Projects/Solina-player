package app.solina.player.presentation.screens

import app.solina.player.presentation.navigation.navigateSafely
import app.solina.player.presentation.navigation.navigateSafelyReplacing
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import app.solina.player.presentation.components.AdaptiveHome
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.util.UnstableApi
import androidx.navigation.NavController
import app.solina.player.R
import app.solina.player.data.cloud.CloudFeatures
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.VideoProgressEntry
import app.solina.player.data.preferences.HomeSectionId
import app.solina.player.presentation.components.BetaInfoBottomSheet
import app.solina.player.presentation.components.ChangelogBottomSheet
import app.solina.player.presentation.components.DailyMixSection
import app.solina.player.presentation.components.EqBars
import app.solina.player.presentation.components.GlassModalBottomSheet
import app.solina.player.presentation.components.HomeGradientTopBar
import app.solina.player.presentation.components.HomeMonitorPanel
import app.solina.player.presentation.components.HomeDiscovery
import app.solina.player.presentation.components.HomeMode
import app.solina.player.presentation.components.HomeModes
import app.solina.player.presentation.components.HomeShelf
import app.solina.player.presentation.components.HomeOptionsBottomSheet
import app.solina.player.presentation.components.SolinaEmptyState
import app.solina.player.presentation.components.SolinaLoadingState
import app.solina.player.presentation.components.VideoThumbnail
import app.solina.player.presentation.components.loadVideoThumbnailBitmap
import app.solina.player.presentation.components.rememberAnimatedGradientColors
import app.solina.player.presentation.components.RecentlyPlayedSection
import app.solina.player.presentation.components.RecentlyPlayedSectionMinSongsToShow
import app.solina.player.presentation.components.RecentlyPlayedSongOptionsSheet
import app.solina.player.presentation.components.SongArtworkTile
import app.solina.player.presentation.components.StatsOverviewCard
import app.solina.player.presentation.components.StreamingProviderSheet
import app.solina.player.presentation.components.effectivePalette
import app.solina.player.presentation.components.rememberModalSheetState
import app.solina.player.presentation.components.subcomps.PlayingEqIcon
import app.solina.player.presentation.components.toShape
import app.solina.player.presentation.components.withPalette
import app.solina.player.presentation.model.collectRecentlyPlayedSongIds
import app.solina.player.presentation.model.mapRecentlyPlayedSongs
import app.solina.player.presentation.model.withUpdatedSongs
import app.solina.player.presentation.model.withoutSong
import app.solina.player.presentation.navigation.Screen
import app.solina.player.presentation.recap.RecapHomeCard
import app.solina.player.presentation.utils.HomeMediaFilter
import app.solina.player.presentation.utils.HomeVideoList
import app.solina.player.presentation.utils.homeVideoList
import app.solina.player.presentation.utils.videoQueueForPlayer
import app.solina.player.presentation.viewmodel.AppearanceViewModel
import app.solina.player.presentation.viewmodel.HomeCustomizationViewModel
import app.solina.player.presentation.viewmodel.HomeMediaViewModel
import app.solina.player.presentation.viewmodel.PlayerViewModel
import app.solina.player.presentation.viewmodel.RecapEntryViewModel
import app.solina.player.presentation.viewmodel.SettingsViewModel
import app.solina.player.presentation.viewmodel.StatsViewModel
import app.solina.player.presentation.viewmodel.StreamingProviderLoginViewModel
import app.solina.player.presentation.viewmodel.VideoViewModel
import app.solina.player.presentation.viewmodel.sharedPlayerViewModel
import app.solina.player.ui.theme.LocalSolinaPlayerDarkTheme
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.ui.theme.extractSeedColor
import app.solina.player.ui.theme.generateColorSchemeFromSeed
import app.solina.player.utils.formatDuration
import app.solina.player.ui.theme.ShapeCache
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import racra.compose.smooth_corner_rect_library.AbsoluteSmoothCornerShape

private const val HomeLoadingPlaceholderMinDurationMillis = 1200L
private const val HomeScrollRestoreGraceMillis = 1_500L

/** A Home song a long press opened options for, with the queue that playing it from there uses. */
private data class HomeSongOptions(
    val song: Song,
    val queueSongs: ImmutableList<Song>,
    val queueName: String,
    /** Play builds the full library queue, as tapping a Home library preview does. */
    val playFromLibrary: Boolean = false
)

/**
 * Search pill for Home: read-only tap target that opens unified music + video Search.
 * Clean opaque surface so scrolling content never peeks behind its rounded corners.
 */
@Composable
private fun HomeSearchBar(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .height(50.dp),
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.32f)
            .compositeOver(MaterialTheme.colorScheme.surfaceContainerLowest)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = stringResource(R.string.cd_search_icon),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = stringResource(R.string.home_search_placeholder),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    navController: NavController,
    paddingValuesParent: PaddingValues,
    playerViewModel: PlayerViewModel = sharedPlayerViewModel(),
    settingsViewModel: SettingsViewModel = hiltViewModel(),
    streamingLoginViewModel: StreamingProviderLoginViewModel = hiltViewModel(),
    onOpenSidebar: () -> Unit
) {
    val context = LocalContext.current
    val isBenchmarkMode = remember {
        (context as? android.app.Activity)?.intent?.getBooleanExtra("is_benchmark", false) ?: false
    }
    val statsViewModel: StatsViewModel = hiltViewModel()
    val recapEntryViewModel: RecapEntryViewModel = hiltViewModel()
    val homeContext = androidx.compose.ui.platform.LocalContext.current
    val homeMediaViewModel: HomeMediaViewModel = hiltViewModel()
    val homeCustomizationViewModel: HomeCustomizationViewModel = hiltViewModel()
    val videoViewModel: VideoViewModel = hiltViewModel()

    val homeSections by homeCustomizationViewModel.sections.collectAsStateWithLifecycle()
    val layoutPrefs by homeCustomizationViewModel.layoutPrefs.collectAsStateWithLifecycle()

    // Home scope chips moved to Music tools in the tidy-Home round, so Home
    // is always ALL. Do not restore a saved AUDIO/VIDEO mode from an older
    // build: with no chips left on Home it would silently hide the recently
    // added videos (or music) with no way to clear it here.
    val mode = HomeMode.ALL
    val privateMode = layoutPrefs.hideHomeHistory
    val allVideos by videoViewModel.videos.collectAsStateWithLifecycle()
    val videoCount = allVideos.size
    val holder = videoViewModel.videoPlaybackHolder
    val pendingResume by holder.pendingResumePromptMs.collectAsStateWithLifecycle()
    pendingResume?.let { target ->
        LaunchedEffect(target) { holder.pause() }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { holder.dismissResumePrompt() },
            title = { Text(stringResource(R.string.video_resume_prompt_title,
                android.text.format.DateUtils.formatElapsedTime(target / 1000))) },
            confirmButton = {
                TextButton(onClick = { holder.acceptResumePrompt(); holder.resume() }) {
                    Text(stringResource(R.string.video_resume_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { holder.restartFromBeginning(); holder.resume() }) {
                    Text(stringResource(R.string.video_resume_start_over))
                }
            }
        )
    }

    val videoProgressMap by videoViewModel.videoProgressMap.collectAsStateWithLifecycle()
    val unfinishedVideos by videoViewModel.unfinishedVideos.collectAsStateWithLifecycle()
    val videoResumeUri by videoViewModel.videoResumeUri.collectAsStateWithLifecycle()
    val videoResumePositionMs by videoViewModel.videoResumePositionMs.collectAsStateWithLifecycle()
    val videoResumeAtMs by videoViewModel.videoResumeAtMs.collectAsStateWithLifecycle()
    val musicResumeSongId by playerViewModel.musicResumeSongId.collectAsStateWithLifecycle()
    val musicResumePositionMs by playerViewModel.musicResumePositionMs.collectAsStateWithLifecycle()
    val musicResumeAtMs by playerViewModel.musicResumeAtMs.collectAsStateWithLifecycle()
    val lastPlaybackKind by playerViewModel.lastPlaybackKind.collectAsStateWithLifecycle()
    val allSongs by playerViewModel.allSongsFlow.collectAsStateWithLifecycle()

    val isSectionVisible: (HomeSectionId) -> Boolean = { id ->
        homeSections.firstOrNull { it.id == id.name }?.visible ?: true
    }

    val unfilteredDaily by playerViewModel.dailyMixSongs.collectAsStateWithLifecycle()
    val dailyMixSongs = remember(unfilteredDaily, layoutPrefs.filterShortAudioInMix) {
        HomeMediaFilter.filterMusicForHome(unfilteredDaily, layoutPrefs.filterShortAudioInMix).toImmutableList()
    }
    val curatedYourMixSongs by playerViewModel.yourMixSongs.collectAsStateWithLifecycle()
    val homeMixPreviewSongs by playerViewModel.homeMixPreviewSongs.collectAsStateWithLifecycle()
    val playbackHistory by playerViewModel.playbackHistory.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    val usesFallbackHomeMix = remember(curatedYourMixSongs, dailyMixSongs) {
        curatedYourMixSongs.isEmpty() && dailyMixSongs.isEmpty()
    }
    val rawYourMixSongs = remember(curatedYourMixSongs, dailyMixSongs, homeMixPreviewSongs) {
        when {
            curatedYourMixSongs.isNotEmpty() -> curatedYourMixSongs
            dailyMixSongs.isNotEmpty() -> dailyMixSongs
            else -> homeMixPreviewSongs
        }
    }

    // Apply user-toggleable smart filter to exclude ringtones, call recordings & short clips.
    val yourMixSongs = remember(rawYourMixSongs, layoutPrefs.filterShortAudioInMix) {
        HomeMediaFilter.filterMusicForHome(rawYourMixSongs, layoutPrefs.filterShortAudioInMix)
            .toImmutableList()
    }
    // Continue Watching hero (2026-12-28): the monitor video and its
    // same-folder, date-added-ordered list are derived below, once the
    // resume/inline video state is known.

    var homePlaceholderRefreshGeneration by rememberSaveable { mutableIntStateOf(0) }
    var hasHomeLoadingMinimumElapsed by rememberSaveable(homePlaceholderRefreshGeneration) {
        mutableStateOf(false)
    }
    LaunchedEffect(homePlaceholderRefreshGeneration, yourMixSongs.isEmpty()) {
        if (yourMixSongs.isEmpty()) {
            hasHomeLoadingMinimumElapsed = false
            delay(HomeLoadingPlaceholderMinDurationMillis)
            hasHomeLoadingMinimumElapsed = true
        } else {
            hasHomeLoadingMinimumElapsed = true
        }
    }
    val shouldShowYourMixLoadingPlaceholder = yourMixSongs.isEmpty() && !hasHomeLoadingMinimumElapsed

    val recentSongIds = remember(playbackHistory) {
        collectRecentlyPlayedSongIds(
            playbackHistory = playbackHistory,
            maxItems = 64
        )
    }
    val recentlyPlayedSourceSongsInitialValue = remember(recentSongIds) {
        if (recentSongIds.isEmpty()) persistentListOf<Song>() else null
    }
    val recentlyPlayedSourceSongs by remember(recentSongIds, playerViewModel) {
        playerViewModel.observeSongs(recentSongIds)
            .map<List<Song>, List<Song>?> { it }
    }.collectAsStateWithLifecycle(initialValue = recentlyPlayedSourceSongsInitialValue)
    val latestRecentlyPlayedSongs = remember(playbackHistory, recentlyPlayedSourceSongs) {
        val sourceSongs = recentlyPlayedSourceSongs ?: return@remember emptyList()
        mapRecentlyPlayedSongs(
            playbackHistory = playbackHistory,
            songs = sourceSongs,
            maxItems = 64
        )
    }
    var recentlyPlayedSongs by rememberSaveable { mutableStateOf(latestRecentlyPlayedSongs) }
    val latestRecentlyPlayedSongsState = rememberUpdatedState(latestRecentlyPlayedSongs)
    LaunchedEffect(latestRecentlyPlayedSongs, lifecycleOwner) {
        val isHomeVisible = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        recentlyPlayedSongs = if (recentlyPlayedSongs.isEmpty() || !isHomeVisible) {
            latestRecentlyPlayedSongs
        } else {
            recentlyPlayedSongs.withUpdatedSongs(latestRecentlyPlayedSongs)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                recentlyPlayedSongs = latestRecentlyPlayedSongsState.value
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    val recentlyPlayedQueue = remember(recentlyPlayedSongs) {
        recentlyPlayedSongs.map { it.song }.toImmutableList()
    }

    ReportDrawnWhen {
        yourMixSongs.isNotEmpty() || hasHomeLoadingMinimumElapsed || isBenchmarkMode
    }

    val yourMixSubtitle = stringResource(R.string.home_your_mix_subtitle)
    val yourMixQueueName = stringResource(R.string.home_your_mix_queue_name)
    val recentlyPlayedQueueName = stringResource(R.string.presentation_batch_b_queue_recently_played)

    val initialCurrentSong = remember(playerViewModel) {
        playerViewModel.stablePlayerState.value.currentSong
    }
    val currentSong by remember(playerViewModel.stablePlayerState) {
        playerViewModel.stablePlayerState.map { it.currentSong }
    }.collectAsStateWithLifecycle(initialValue = initialCurrentSong)
    val isShuffleEnabled by remember(playerViewModel.stablePlayerState) {
        playerViewModel.stablePlayerState
            .map { it.isShuffleEnabled }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val isPlaying by remember(playerViewModel.stablePlayerState) {
        playerViewModel.stablePlayerState
            .map { it.isPlaying }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomGradientHeight = navBarBottom + 18.dp

    var showOptionsBottomSheet by remember { mutableStateOf(false) }
    var showChangelogBottomSheet by remember { mutableStateOf(false) }
    var showBetaInfoBottomSheet by remember { mutableStateOf(false) }
    var showStreamingProviderSheet by remember { mutableStateOf(false) }
    var showYourMixFullSheet by remember { mutableStateOf(false) }
    var songForOptions by remember { mutableStateOf<HomeSongOptions?>(null) }
    var videoForOptions by remember { mutableStateOf<VideoItem?>(null) }
    val inlineVideo by holder.currentVideo.collectAsStateWithLifecycle()
    val inlineVideoUri = inlineVideo?.contentUriString
    val inlineIsPlaying by holder.isPlaying.collectAsStateWithLifecycle()
    val resumeVideo = remember(videoResumeUri, allVideos) {
        videoResumeUri?.let { uri -> allVideos.firstOrNull { it.contentUriString == uri } }
    }
    val featuredSong = yourMixSongs.firstOrNull() ?: allSongs.firstOrNull()

    // Continue Watching hero (2026-12-28): the video monitor shows the
    // inline video, else the persisted resume video, else the most
    // recently unfinished one, else the latest-added video. The list
    // under it is that video's same-folder videos by date added,
    // newest first (see homeVideoList); the full list is also the
    // monitor's next/previous queue.
    val monitorVideo = inlineVideo ?: resumeVideo
        ?: if (privateMode) null else unfinishedVideos.firstOrNull()
        ?: homeVideoList(allVideos, null).queue.firstOrNull()
    val videoList = remember(allVideos, monitorVideo?.contentUriString) {
        homeVideoList(allVideos, monitorVideo?.contentUriString)
    }
    val monitorVideoPositionMs = when {
        monitorVideo == null -> 0L
        monitorVideo.contentUriString == videoResumeUri -> videoResumePositionMs
        else -> videoProgressMap[monitorVideo.contentUriString]?.positionMs ?: 0L
    }
    fun queueFor(video: VideoItem): List<String> =
        if (videoList.queue.any { it.contentUriString == video.contentUriString }) {
            videoList.queue.map { it.contentUriString }
        } else {
            listOf(video.contentUriString)
        }

    // Home monitor round 2 (2026-12-02): the persisted last-played song,
    // resolved from the library — the monitor's resume state when the
    // player has no current song (stopped / restarted).
    val lastPlayedSong = remember(musicResumeSongId, allSongs) {
        musicResumeSongId?.let { id -> allSongs.firstOrNull { it.id == id } }
    }
    val savedOrder by homeMediaViewModel.savedOrder.collectAsStateWithLifecycle()
    val activeQueue by remember(playerViewModel) {
        playerViewModel.playerUiState.map { it.currentPlaybackQueue }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = playerViewModel.playerUiState.value.currentPlaybackQueue)
    val resumeQueue = remember(activeQueue, savedOrder, lastPlayedSong, allSongs, yourMixSongs) {
        when {
            lastPlayedSong == null -> emptyList()
            activeQueue.any { it.id == lastPlayedSong.id } -> activeQueue
            lastPlayedSong.id in savedOrder -> {
                val byId = allSongs.associateBy { it.id }
                savedOrder.mapNotNull { byId[it] }
            }
            lastPlayedSong in yourMixSongs -> yourMixSongs
            else -> allSongs
        }
    }
    val resumeQueueName = when {
        resumeQueue === activeQueue -> playerViewModel.playerUiState.value.currentQueueSourceName
        resumeQueue === yourMixSongs -> yourMixQueueName
        else -> stringResource(R.string.tab_library)
    }

    fun resumeLastPlayedSong(song: Song, positionMs: Long) {
        playerViewModel.playSongs(
            songsToPlay = resumeQueue,
            startSong = song,
            queueName = resumeQueueName,
            startPositionMs = positionMs
        )
    }

    fun stepLastPlayedSong(song: Song, step: Int) {
        val index = resumeQueue.indexOfFirst { it.id == song.id }
        if (index < 0) return
        val neighbour = resumeQueue.getOrNull(index + step) ?: return
        playerViewModel.playSongs(
            songsToPlay = resumeQueue,
            startSong = neighbour,
            queueName = resumeQueueName,
            startPositionMs = 0L
        )
    }

    fun playMonitorVideo(video: VideoItem) {
        val queue = queueFor(video)
        val uri = video.contentUriString
        holder.playQueue(queue, queue.indexOf(uri), videoProgressMap[uri]?.positionMs ?: 0L)
    }

    fun stepMonitorVideo(step: Int) {
        if (inlineVideo == null) {
            val video = monitorVideo ?: return
            val queue = queueFor(video)
            val index = queue.indexOf(video.contentUriString) + step
            if (index in queue.indices) holder.playQueue(queue, index)
        } else if (step < 0) holder.seekToPrevious() else holder.seekToNext()
    }

    fun openFullVideoPlayerFromMonitor() {
        val video = inlineVideo
            ?: holder.currentVideo.value
            ?: monitorVideo
            ?: return
        val isLive = holder.currentVideo.value?.contentUriString == video.contentUriString
        val position = if (isLive) holder.positionMs.value else monitorVideoPositionMs
        val duration = if (isLive) holder.durationMs.value else video.durationMs
        val startPosition = if (duration > 0L && duration - position <= 1500L) 0L else position
        val queueUris = videoQueueForPlayer(video.contentUriString, holder.queueUris.value, queueFor(video))
        navController.navigateSafely(
            Screen.VideoPlayer.createRoute(
                startUri = video.contentUriString,
                queueUris = queueUris,
                startPositionMs = startPosition
            )
        )
    }

    // Open the full music player (Library route + expand the player sheet).
    // Round 2: with no current song, resume the last-played song first so
    // the full player opens on something.
    fun openFullMusicPlayerFromMonitor() {
        if (currentSong == null) {
            lastPlayedSong?.let { song ->
                resumeLastPlayedSong(song, musicResumePositionMs)
            }
        }
        if (navController.navigateSafely(Screen.Library.route)) {
            playerViewModel.requestExpandPlayerSheetAfterNavigation()
        }
    }

    val sheetState = rememberModalSheetState()
    val betaSheetState = rememberModalSheetState()
    val mixSheetState = rememberModalSheetState()
    val videoOptionsSheetState = rememberModalSheetState()
    val scope = rememberCoroutineScope()

    val homeStatsOverviewState by statsViewModel.homeOverviewState.collectAsStateWithLifecycle()
    val recapHomeCard by recapEntryViewModel.homeCard.collectAsStateWithLifecycle()

    val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val density = LocalDensity.current
    val scrollThresholdPx = remember(density) { with(density) { 8.dp.toPx() } }
    val isScrolledPastThreshold by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > scrollThresholdPx
        }
    }
    // Home redesign (2026-12-27): the big search bar is gone from Home
    // (Search has its own tab); the header search icon always shows.
    val showTopBarSearchAction = true

    var isRefreshing by remember { mutableStateOf(false) }
    val pullToRefreshState = rememberPullToRefreshState()

    var savedScrollIndex by rememberSaveable { mutableIntStateOf(0) }
    var savedScrollOffset by rememberSaveable { mutableIntStateOf(0) }
    var needsScrollRestore by rememberSaveable { mutableStateOf(false) }
    val lifecycleState = lifecycleOwner.lifecycle.currentStateAsState()
    val isHomeResumed by remember(lifecycleState) {
        derivedStateOf { lifecycleState.value.isAtLeast(Lifecycle.State.RESUMED) }
    }

    DisposableEffect(lifecycleOwner, listState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                savedScrollIndex = listState.firstVisibleItemIndex
                savedScrollOffset = listState.firstVisibleItemScrollOffset
                needsScrollRestore = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(
        needsScrollRestore,
        isHomeResumed,
        yourMixSongs.isNotEmpty(),
        dailyMixSongs.isNotEmpty(),
        recentlyPlayedSongs.size,
        homeStatsOverviewState,
        recapHomeCard
    ) {
        if (!needsScrollRestore || !isHomeResumed) return@LaunchedEffect
        val totalItems = listState.layoutInfo.totalItemsCount
        if (totalItems == 0) return@LaunchedEffect
        val targetIndex = savedScrollIndex.coerceIn(0, (totalItems - 1).coerceAtLeast(0))
        listState.scrollToItem(targetIndex, savedScrollOffset)
        if (listState.firstVisibleItemIndex == savedScrollIndex &&
            listState.firstVisibleItemScrollOffset == savedScrollOffset
        ) {
            needsScrollRestore = false
        }
    }

    LaunchedEffect(needsScrollRestore, isHomeResumed) {
        if (!needsScrollRestore || !isHomeResumed) return@LaunchedEffect
        launch {
            listState.interactionSource.interactions
                .filterIsInstance<DragInteraction.Start>()
                .first()
            needsScrollRestore = false
        }
        delay(HomeScrollRestoreGraceMillis)
        needsScrollRestore = false
    }

    Box(
        modifier = Modifier.fillMaxSize()
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                // Shared Home/Music/Video gradient header (LibraryDesign).
                HomeGradientTopBar(
                    onNavigationIconClick = {
                        navController.navigateSafely(Screen.Settings.route)
                    },
                    onMoreOptionsClick = {
                        showChangelogBottomSheet = true
                    },
                    onBetaClick = {
                        showBetaInfoBottomSheet = true
                    },
                    onStreamingClick = {
                        showStreamingProviderSheet = true
                    },
                    onMenuClick = onOpenSidebar,
                    onCustomizeClick = {
                        navController.navigateSafely(Screen.HomeCustomization.route)
                    },
                    onSearchClick = {
                        navController.navigateSafely(Screen.Search.route)
                    },
                    showSearchAction = showTopBarSearchAction,
                    showGreetingHeader = layoutPrefs.showGreetingHeader,
                    showChangelogButton = layoutPrefs.showChangelogInTopBar,
                    showBuildBadge = layoutPrefs.showBuildBadgeInTopBar,
                    isScrolled = isScrolledPastThreshold
                )
            }
        ) { innerPadding ->
            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = {
                    scope.launch {
                        isRefreshing = true
                        settingsViewModel.refreshLibrary()
                        playerViewModel.forceUpdateDailyMix()
                        videoViewModel.refreshVideos()
                        delay(700L)
                        isRefreshing = false
                    }
                },
                state = pullToRefreshState,
                modifier = Modifier.fillMaxSize(),
                indicator = {
                    PullToRefreshDefaults.LoadingIndicator(
                        state = pullToRefreshState,
                        isRefreshing = isRefreshing,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = innerPadding.calculateTopPadding() + 4.dp)
                    )
                }
            ) {
                // Hero-card round (2026-12-28): the old standalone monitor
                // is gone. The music monitor lives inside the Your Mix
                // card (music only) and the video monitor inside the
                // Continue Watching card (video only), one design/theme.
                val saveMoment: (app.solina.player.presentation.components.HomeMoment, String) -> Unit =
                    { mark, note ->
                        scope.launch {
                            val message = try {
                                homeMediaViewModel.saveMoment(mark.song, mark.video?.contentUriString, mark.position, note)
                                R.string.home_moment_saved
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                R.string.home_moment_failed
                            }
                            android.widget.Toast.makeText(homeContext, message, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                val musicMonitor: @Composable () -> Unit = {
                    HomeMonitorPanel(
                        onResize = { size -> homeCustomizationViewModel.updateLayout { it.copy(monitorSize = size) } },
                        onSaveMoment = saveMoment,
                        monitorSize = layoutPrefs.monitorSize,
                        scopeMode = HomeMode.AUDIO,
                        embedded = true,
                        playerViewModel = playerViewModel,
                        videoViewModel = videoViewModel,
                        inlineVideo = null,
                        resumeVideo = null,
                        featuredSong = featuredSong,
                        hasAnyMusic = allSongs.isNotEmpty(),
                        onPlayNow = {
                            val source = yourMixSongs.ifEmpty { allSongs }
                            if (source.isNotEmpty()) {
                                val shuffled = source.shuffled()
                                playerViewModel.playSongs(shuffled, shuffled.first(), yourMixQueueName)
                            }
                        },
                        onPlayFeaturedSong = { song ->
                            playerViewModel.playSongs(
                                songsToPlay = if (song in yourMixSongs) yourMixSongs else allSongs,
                                startSong = song,
                                queueName = yourMixQueueName
                            )
                        },
                        onOpenFullMusicPlayer = { openFullMusicPlayerFromMonitor() },
                        onOpenFullVideoPlayer = { openFullVideoPlayerFromMonitor() },
                        onVideoPlay = { video -> playMonitorVideo(video) },
                        onVideoStep = { step -> stepMonitorVideo(step) },
                        lastPlayedSong = lastPlayedSong,
                        lastPlayedPositionMs = musicResumePositionMs,
                        musicResumeAtMs = musicResumeAtMs,
                        videoResumeAtMs = videoResumeAtMs,
                        lastPlaybackKind = lastPlaybackKind,
                        videoResumePositionMs = monitorVideoPositionMs,
                        onResumeLastPlayedSong = { song, position ->
                            resumeLastPlayedSong(song, position)
                        },
                        onStepLastPlayedSong = { song, step ->
                            stepLastPlayedSong(song, step)
                        }
                    )
                }
                val videoMonitor: @Composable () -> Unit = {
                    HomeMonitorPanel(
                        onResize = { size -> homeCustomizationViewModel.updateLayout { it.copy(monitorSize = size) } },
                        onSaveMoment = saveMoment,
                        monitorSize = layoutPrefs.monitorSize,
                        scopeMode = HomeMode.VIDEO,
                        embedded = true,
                        playerViewModel = playerViewModel,
                        videoViewModel = videoViewModel,
                        inlineVideo = inlineVideo,
                        resumeVideo = monitorVideo,
                        featuredSong = null,
                        hasAnyMusic = false,
                        onPlayNow = {},
                        onPlayFeaturedSong = {},
                        onOpenFullMusicPlayer = { openFullMusicPlayerFromMonitor() },
                        onOpenFullVideoPlayer = { openFullVideoPlayerFromMonitor() },
                        onVideoPlay = { video -> playMonitorVideo(video) },
                        onVideoStep = { step -> stepMonitorVideo(step) },
                        lastPlayedSong = null,
                        lastPlayedPositionMs = 0L,
                        musicResumeAtMs = musicResumeAtMs,
                        videoResumeAtMs = videoResumeAtMs,
                        lastPlaybackKind = lastPlaybackKind,
                        videoResumePositionMs = monitorVideoPositionMs,
                        onResumeLastPlayedSong = { _, _ -> },
                        onStepLastPlayedSong = { _, _ -> }
                    )
                }
                AdaptiveHome(
                    state = listState,
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                    top = innerPadding.calculateTopPadding() + 6.dp,
                    bottom = paddingValuesParent.calculateBottomPadding() + navBarBottom + 36.dp,
                    spacing = 16.dp,
                    // One unified column: music hero, video hero, stats.
                    canSplit = false,
                    controls = {
                        if (allSongs.isEmpty() && allVideos.isEmpty()) {
                            item(key = "empty_audio_library") {
                                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text(stringResource(R.string.hub_empty), style = MaterialTheme.typography.titleMedium)
                                        TextButton(onClick = { navController.navigateSafely(Screen.Library.route) }) {
                                            Text(stringResource(R.string.tab_library))
                                        }
                                        TextButton(onClick = { settingsViewModel.refreshLibrary(); videoViewModel.refreshVideos() }) {
                                            Text(stringResource(R.string.hub_scan))
                                        }
                                    }
                                }
                            }
                        }
                        // Private mode hides the mix card; a playing song
                        // still gets its monitor, music only.
                        if (privateMode && isPlaying) {
                            item(key = "home_monitor_private", contentType = "home_monitor") {
                                Box(Modifier.padding(horizontal = 16.dp)) { musicMonitor() }
                            }
                        }
                    }
                ) { wideLibrary ->
                    // Hero-card round (2026-12-28): fixed order — music
                    // hero (monitor + Your Mix), video hero (Continue
                    // Watching monitor + same-folder list), then the
                    // rest, compact stats last. The Recently added
                    // music/videos sections are rooted out.
                    val fixedSectionOrder = listOf(
                        HomeSectionId.YOUR_MIX.name,
                        HomeSectionId.CONTINUE_WATCHING.name,
                        HomeSectionId.RECENTLY_PLAYED.name,
                        HomeSectionId.RECAP.name,
                        HomeSectionId.STATS.name
                    )
                    for (section in homeSections.sortedBy {
                        fixedSectionOrder.indexOf(it.id).let { i -> if (i < 0) 99 else i }
                    }) {
                        if (!section.visible) continue
                        val videoSection = section.id == HomeSectionId.CONTINUE_WATCHING.name
                        if (privateMode && !videoSection) continue
                        when (section.id) {
                            HomeSectionId.ENTRY_CARDS.name -> {
                                // Home monitor redesign (2026-12-02): the
                                // entry cards are gone — the monitor panel
                                // above replaces them. The section id is kept
                                // so saved layouts still load.
                            }
                            HomeSectionId.QUICK_SHORTCUTS.name -> {
                                // Home monitor round 2 (2026-12-02): the
                                // four quick tiles are gone — the sections
                                // stay reachable from the global nav bar.
                                // The section id is kept so saved layouts
                                // still load.
                            }
                            HomeSectionId.CONTINUE_WATCHING.name -> {
                                item(
                                    key = "continue_watching_hero",
                                    contentType = "continue_watching_hero"
                                ) {
                                    VideoHeroCard(
                                        monitor = if (allVideos.isEmpty()) null else videoMonitor,
                                        videoList = videoList,
                                        progressMap = if (privateMode) emptyMap() else videoProgressMap,
                                        showProgress = !privateMode && layoutPrefs.showVideoProgressOnHome,
                                        inlinePlayingUri = inlineVideoUri,
                                        inlineIsPlaying = inlineIsPlaying,
                                        onVideoClick = { video ->
                                            if (inlineVideoUri == video.contentUriString) holder.togglePlayPause()
                                            else playMonitorVideo(video)
                                        },
                                        onVideoLongClick = { videoForOptions = it },
                                        onResumeClick = {
                                            monitorVideo?.let { video ->
                                                if (inlineVideoUri == video.contentUriString) {
                                                    holder.togglePlayPause()
                                                } else {
                                                    playMonitorVideo(video)
                                                }
                                            }
                                        },
                                        onOpenAllClick = { navController.navigateSafely(Screen.VideoFolders.route) }
                                    )
                                }
                            }
                            HomeSectionId.YOUR_MIX.name -> {
                                if (isSectionVisible(HomeSectionId.YOUR_MIX)) {
                                    if (yourMixSongs.isEmpty()) {
                                        item(
                                            key = "your_mix_placeholder",
                                            contentType = "your_mix_placeholder"
                                        ) {
                                            HomeHeroCard {
                                                if (allSongs.isNotEmpty()) musicMonitor()
                                                if (shouldShowYourMixLoadingPlaceholder) {
                                                    YourMixLoadingPlaceholder()
                                                } else {
                                                    YourMixEmptyPlaceholder(
                                                        onRefresh = {
                                                            homePlaceholderRefreshGeneration++
                                                            settingsViewModel.refreshLibrary()
                                                            playerViewModel.forceUpdateDailyMix()
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        item(
                                            key = "your_mix_hero",
                                            contentType = "your_mix_hero"
                                        ) {
                                            YourMixHeroCard(
                                                artworkScheme = run {
                                                    val pair by playerViewModel
                                                        .currentAlbumArtColorSchemePair
                                                        .collectAsStateWithLifecycle()
                                                    val dark = LocalSolinaPlayerDarkTheme.current
                                                    pair?.let { if (dark) it.dark else it.light }
                                                },
                                                headerContent = if (allSongs.isEmpty()) null else musicMonitor,
                                                songs = yourMixSongs,
                                                subtitle = yourMixSubtitle,
                                                wide = wideLibrary,
                                                isShuffleEnabled = isShuffleEnabled,
                                                currentSongId = currentSong?.id,
                                                isPlaying = isPlaying,
                                                onPlayShuffled = {
                                                    if (usesFallbackHomeMix) {
                                                        playerViewModel.shuffleAllSongs(queueName = yourMixQueueName)
                                                    } else {
                                                        playerViewModel.playSongsShuffled(
                                                            songsToPlay = yourMixSongs,
                                                            queueName = yourMixQueueName,
                                                            startAtZero = true,
                                                        )
                                                    }
                                                },
                                                onRefreshMix = {
                                                    playerViewModel.forceUpdateDailyMix()
                                                },
                                                onOpenAllMix = {
                                                    showYourMixFullSheet = true
                                                },
                                                onSongClick = { song ->
                                                    if (usesFallbackHomeMix) {
                                                        playerViewModel.showAndPlaySongFromLibrary(song, queueName = yourMixQueueName)
                                                    } else {
                                                        playerViewModel.showAndPlaySong(song, yourMixSongs, yourMixQueueName)
                                                    }
                                                },
                                                onSongLongClick = { song ->
                                                    songForOptions = HomeSongOptions(
                                                        song, yourMixSongs, yourMixQueueName, playFromLibrary = usesFallbackHomeMix
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            HomeSectionId.RECAP.name -> {
                                recapHomeCard?.let { entry ->
                                    item(
                                        key = "recap_home_card",
                                        contentType = "recap_home_card"
                                    ) {
                                        RecapHomeCard(
                                            entry = entry,
                                            onOpen = { navController.navigateSafely(Screen.Recap.createRoute(entry.year)) },
                                            onDismiss = { recapEntryViewModel.dismissHomeCard(entry.year) },
                                            modifier = Modifier.animateItem()
                                        )
                                    }
                                }
                            }
                            HomeSectionId.DAILY_MIX.name -> {
                                // Merged into the single mix card above
                                // (Your Mix already falls back to Daily
                                // Mix songs); Daily Mix screen stays
                                // reachable from Music tools.
                            }
                            HomeSectionId.RECENTLY_PLAYED.name -> {
                                if (isSectionVisible(HomeSectionId.RECENTLY_PLAYED) &&
                                    recentlyPlayedSongs.size >= RecentlyPlayedSectionMinSongsToShow
                                ) {
                                    item(
                                        key = "recently_played_section",
                                        contentType = "recently_played_section"
                                    ) {
                                        RecentlyPlayedSection(
                                            songs = remember(recentlyPlayedSongs) { recentlyPlayedSongs.toImmutableList() },
                                            onSongClick = { song ->
                                                if (recentlyPlayedQueue.isNotEmpty()) {
                                                    playerViewModel.playSongs(
                                                        songsToPlay = recentlyPlayedQueue,
                                                        startSong = song,
                                                        queueName = recentlyPlayedQueueName
                                                    )
                                                }
                                            },
                                            onSongLongClick = { song ->
                                                songForOptions = HomeSongOptions(song, recentlyPlayedQueue, recentlyPlayedQueueName)
                                            },
                                            onOpenAllClick = {
                                                navController.navigateSafely(Screen.RecentlyPlayed.route)
                                            },
                                            themeStateHolder = playerViewModel.themeStateHolder,
                                            currentSongId = currentSong?.id,
                                            contentPadding = PaddingValues(start = 8.dp, end = 24.dp)
                                        )
                                    }
                                }
                            }
                            HomeSectionId.STATS.name -> {
                                if (isSectionVisible(HomeSectionId.STATS)) {
                                    item(
                                        key = "listening_stats_preview",
                                        contentType = "listening_stats_preview"
                                    ) {
                                        StatsOverviewCard(
                                            state = homeStatsOverviewState,
                                            onClick = { navController.navigateSafely(Screen.Stats.route) },
                                            videoCount = videoCount,
                                            inProgressVideosCount = videoProgressMap.size,
                                            showVideoSummary = mode != HomeMode.AUDIO && layoutPrefs.showVideoSummaryInStats
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Subtle protective fade behind the Android bottom gesture bar so text never clashes with the pill.
        if (bottomGradientHeight > 0.dp) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .height(bottomGradientHeight)
                    .background(
                        brush = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                0.45f to MaterialTheme.colorScheme.background.copy(alpha = 0.65f),
                                1.0f to MaterialTheme.colorScheme.background
                            )
                        )
                    )
            )
        }
    }

    if (showOptionsBottomSheet) {
        GlassModalBottomSheet(
            onDismissRequest = { showOptionsBottomSheet = false },
            sheetState = sheetState
        ) {
            HomeOptionsBottomSheet(
                onNavigateToMashup = {
                    scope.launch {
                        sheetState.hide()
                    }.invokeOnCompletion {
                        if (!sheetState.isVisible) {
                            showOptionsBottomSheet = false
                            navController.navigateSafely(Screen.DJSpace.route)
                        }
                    }
                }
            )
        }
    }
    if (showChangelogBottomSheet) {
        GlassModalBottomSheet(
            onDismissRequest = { showChangelogBottomSheet = false },
            sheetState = sheetState
        ) {
            ChangelogBottomSheet()
        }
    }
    if (showBetaInfoBottomSheet) {
        GlassModalBottomSheet(
            onDismissRequest = { showBetaInfoBottomSheet = false },
            sheetState = betaSheetState,
        ) {
            BetaInfoBottomSheet()
        }
    }
    if (showYourMixFullSheet && yourMixSongs.isNotEmpty()) {
        GlassModalBottomSheet(
            onDismissRequest = { showYourMixFullSheet = false },
            sheetState = mixSheetState
        ) {
            YourMixFullListSheetContent(
                songs = yourMixSongs,
                currentSongId = currentSong?.id,
                isPlaying = isPlaying,
                onPlayShuffled = {
                    showYourMixFullSheet = false
                    if (usesFallbackHomeMix) {
                        playerViewModel.shuffleAllSongs(queueName = yourMixQueueName)
                    } else {
                        playerViewModel.playSongsShuffled(
                            songsToPlay = yourMixSongs,
                            queueName = yourMixQueueName,
                            startAtZero = true
                        )
                    }
                },
                onSongClick = { song ->
                    showYourMixFullSheet = false
                    if (usesFallbackHomeMix) {
                        playerViewModel.showAndPlaySongFromLibrary(song, queueName = yourMixQueueName)
                    } else {
                        playerViewModel.showAndPlaySong(song, yourMixSongs, yourMixQueueName)
                    }
                },
                onSongLongClick = { song ->
                    showYourMixFullSheet = false
                    songForOptions = HomeSongOptions(
                        song, yourMixSongs, yourMixQueueName, playFromLibrary = usesFallbackHomeMix
                    )
                }
            )
        }
    }
    videoForOptions?.let { selectedVideo ->
        val savedPos = videoProgressMap[selectedVideo.contentUriString]?.positionMs ?: 0L
        val recentQueue = queueFor(selectedVideo)
        GlassModalBottomSheet(
            onDismissRequest = { videoForOptions = null },
            sheetState = videoOptionsSheetState
        ) {
            HomeVideoOptionsSheetContent(
                video = selectedVideo,
                savedPositionMs = if (privateMode) 0L else savedPos,
                onResumeOrPlay = {
                    videoForOptions = null
                    navController.navigateSafely(
                        Screen.VideoPlayer.createRoute(
                            startUri = selectedVideo.contentUriString,
                            queueUris = recentQueue,
                            startPositionMs = if (privateMode) -1L else savedPos
                        )
                    )
                },
                onPlayFromStart = {
                    videoForOptions = null
                    navController.navigateSafely(
                        Screen.VideoPlayer.createRoute(
                            startUri = selectedVideo.contentUriString,
                            queueUris = recentQueue,
                            startPositionMs = 0L
                        )
                    )
                },
                onOpenFolders = {
                    videoForOptions = null
                    navController.navigateSafely(Screen.VideoFolders.route)
                }
            )
        }
    }
    if (showStreamingProviderSheet && CloudFeatures.ENABLED) {
        val isNavidromeLoggedIn by streamingLoginViewModel.isNavidromeLoggedIn.collectAsStateWithLifecycle()
        val isJellyfinLoggedIn by streamingLoginViewModel.isJellyfinLoggedIn.collectAsStateWithLifecycle()
        StreamingProviderSheet(
            onDismissRequest = { showStreamingProviderSheet = false },
            isNavidromeLoggedIn = isNavidromeLoggedIn,
            onNavigateToNavidromeDashboard = {
                navController.navigateSafely(Screen.NavidromeDashboard.route)
            },
            isJellyfinLoggedIn = isJellyfinLoggedIn,
            onNavigateToJellyfinDashboard = {
                navController.navigateSafely(Screen.JellyfinDashboard.route)
            }
        )
    }
    songForOptions?.let { (song, queueSongs, queueName, playFromLibrary) ->
        RecentlyPlayedSongOptionsSheet(
            song = song,
            queueSongs = queueSongs,
            queueName = queueName,
            playFromLibrary = playFromLibrary,
            playerViewModel = playerViewModel,
            onDismiss = { songForOptions = null },
            onSongDeleted = { deletedSong ->
                recentlyPlayedSongs = recentlyPlayedSongs.withoutSong(deletedSong.id)
            },
            onNavigateToAlbum = { selectedSong ->
                navController.navigateSafelyReplacing(
                    route = Screen.AlbumDetail.createRoute(selectedSong.albumId),
                    patternToPop = Screen.AlbumDetail.route
                )
            },
            onNavigateToArtist = { artistId ->
                navController.navigateSafelyReplacing(
                    route = Screen.ArtistDetail.createRoute(artistId),
                    patternToPop = Screen.ArtistDetail.route
                )
            },
            onNavigateToGenre = { selectedSong ->
                selectedSong.genre?.let {
                    navController.navigateSafely(
                        Screen.GenreDetail.createRoute(
                            java.net.URLEncoder.encode(it, "UTF-8")
                        )
                    )
                }
            }
        )
    }
}

@Composable
private fun YourMixLoadingPlaceholder() {
    SolinaLoadingState(
        label = stringResource(R.string.mini_player_loading_audio),
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun YourMixEmptyPlaceholder(
    onRefresh: () -> Unit
) {
    SolinaEmptyState(
        title = stringResource(R.string.home_empty_placeholder_title),
        subtitle = stringResource(R.string.home_empty_placeholder_subtitle),
        icon = Icons.Rounded.MusicNote,
        action = {
            FilledTonalButton(
                onClick = onRefresh,
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = stringResource(R.string.home_empty_placeholder_refresh))
            }
        }
    )
}

/**
 * Redesigned "Your Mix" hero card:
 * - Single-line crisp title that never breaks mid-word ("You / r / Mix")
 * - Respects user Appearance customisation (`yourMixCard` corners & palette)
 * - Refresh button to regenerate the mix + "View all" sheet for the full queue
 * - Artwork strip prioritizes songs with actual album art & renders vivid tonal fallbacks
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun YourMixHeroCard(
    artworkScheme: androidx.compose.material3.ColorScheme? = null,
    headerContent: (@Composable () -> Unit)? = null,
    songs: List<Song>,
    subtitle: String,
    wide: Boolean,
    isShuffleEnabled: Boolean,
    currentSongId: String?,
    isPlaying: Boolean,
    onPlayShuffled: () -> Unit,
    onRefreshMix: () -> Unit,
    onOpenAllMix: () -> Unit,
    onSongClick: (Song) -> Unit,
    onSongLongClick: (Song) -> Unit,
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val mixCardAppearance = appearance.yourMixCard
    val mixPalette = effectivePalette(mixCardAppearance.palette, appearance.homeSectionPalette)
    // Artwork gradient (2026-12-30): an explicit user palette still
    // wins; otherwise the current song cover's scheme tints the card,
    // falling back to the theme gradient when there is no art.
    val colors = mixPalette?.let { MaterialTheme.colorScheme.withPalette(it) }
        ?: artworkScheme
        ?: MaterialTheme.colorScheme
    val cardShape = mixCardAppearance.effectiveCorners.toShape()
    val gradientColors = rememberAnimatedGradientColors(
        listOf(colors.primaryContainer, colors.secondaryContainer, colors.tertiaryContainer)
    )

    val totalDurationMs = remember(songs) { songs.sumOf { it.duration } }
    val previewSongs = remember(songs) { songs.take(3) }
    val artSongs = remember(songs) { HomeMediaFilter.prioritizeArtworkSongs(songs, limit = 5) }

    val headerRow: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenAllMix),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.home_your_mix_queue_name),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = RoundedSans,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp,
                        lineHeight = 32.sp
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface.copy(alpha = 0.74f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = onRefreshMix,
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = colors.surface.copy(alpha = 0.55f),
                    contentColor = colors.onSurface
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.home_mix_refresh_cd),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }

    val artStrip: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .height(38.dp)
                        .width((38 + 24 * (artSongs.size - 1).coerceAtLeast(0)).dp)
                ) {
                    artSongs.forEachIndexed { index, song ->
                        SongArtworkTile(
                            songId = song.id,
                            albumArtUrl = song.albumArtUriString,
                            contentDescription = null,
                            shape = CircleShape,
                            iconSize = 18.dp,
                            modifier = Modifier
                                .size(38.dp)
                                .align(Alignment.CenterStart)
                                .offset(x = (24 * index).dp)
                                .border(2.dp, colors.surface, CircleShape)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                EqBars(
                    isPlaying = isPlaying,
                    color = colors.primary,
                    modifier = Modifier.size(width = 22.dp, height = 20.dp)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MixStatChip(
                    text = stringResource(R.string.home_music_count_label, songs.size),
                    onClick = onOpenAllMix
                )
                MixStatChip(
                    text = HomeMediaFilter.formatCompactMixDuration(totalDurationMs),
                    onClick = onOpenAllMix
                )
            }
        }
    }

    val playButton: @Composable () -> Unit = {
        FilledTonalButton(
            onClick = onPlayShuffled,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = if (isShuffleEnabled) colors.primary else colors.tertiaryContainer,
                contentColor = if (isShuffleEnabled) colors.onPrimary else colors.onTertiaryContainer
            )
        ) {
            Icon(
                painter = painterResource(R.drawable.rounded_shuffle_24),
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.home_your_mix_play),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }

    val previewList: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            previewSongs.forEach { song ->
                SongListItemFavs(
                    cardCorners = 16.dp,
                    songId = song.id,
                    title = song.title,
                    artist = song.displayArtist.ifBlank { stringResource(R.string.unknown_artist) },
                    albumArtUrl = song.albumArtUriString,
                    isPlaying = isPlaying,
                    isCurrentSong = song.id == currentSongId,
                    onClick = { onSongClick(song) },
                    onLongClick = { onSongLongClick(song) }
                )
            }
            if (songs.size > previewSongs.size) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onOpenAllMix,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.home_mix_view_all, songs.size),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = null,
                            tint = colors.onSurface,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(cardShape)
            .background(
                brush = Brush.linearGradient(gradientColors),
                shape = cardShape
            )
            .padding(18.dp)
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // Music monitor, unified into this card (2026-12-28).
        headerContent?.invoke()
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(
                    modifier = Modifier.weight(0.46f),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    headerRow()
                    artStrip()
                    playButton()
                }
                Column(
                    modifier = Modifier.weight(0.54f),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    previewList()
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(13.dp)) {
                headerRow()
                artStrip()
                playButton()
                previewList()
            }
        }
      }
    }
}


/**
 * Shared hero-card shell (2026-12-28): one gradient/theme family for the
 * music hero (monitor + Your Mix) and the video hero (Continue Watching
 * monitor + same-folder list), following the Your Mix card appearance.
 */
@Composable
private fun HomeHeroCard(
    modifier: Modifier = Modifier,
    artworkScheme: androidx.compose.material3.ColorScheme? = null,
    appearanceViewModel: AppearanceViewModel = hiltViewModel(),
    content: @Composable () -> Unit
) {
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val mixPalette = effectivePalette(appearance.yourMixCard.palette, appearance.homeSectionPalette)
    val colors = mixPalette?.let { MaterialTheme.colorScheme.withPalette(it) }
        ?: artworkScheme
        ?: MaterialTheme.colorScheme
    val cardShape = appearance.yourMixCard.effectiveCorners.toShape()
    val gradientColors = rememberAnimatedGradientColors(
        listOf(colors.primaryContainer, colors.secondaryContainer, colors.tertiaryContainer)
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(cardShape)
            .background(
                brush = Brush.linearGradient(gradientColors),
                shape = cardShape
            )
            .padding(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { content() }
    }
}

/**
 * Continue Watching video hero, mirrored on the Your Mix hero structure
 * (UI unification, 2026-12-30): monitor at the top inside the same
 * gradient card, then title (never crowded by chips) + subtitle with a
 * circular resume button where Your Mix has refresh, a thumbnail-stack
 * + chips meta row, a full-width tertiary resume button where Your Mix
 * has Play today's mix, then the rows and View all. The Dec 28
 * behaviour is unchanged: dedicated video-only monitor, same-folder
 * videos date-added desc, recent highlighted at its natural position,
 * 7-row window, fallback latest-added.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoHeroCard(
    monitor: (@Composable () -> Unit)?,
    videoList: HomeVideoList,
    progressMap: Map<String, VideoProgressEntry>,
    showProgress: Boolean,
    inlinePlayingUri: String?,
    inlineIsPlaying: Boolean,
    onVideoClick: (VideoItem) -> Unit,
    onVideoLongClick: (VideoItem) -> Unit,
    onResumeClick: () -> Unit,
    onOpenAllClick: () -> Unit,
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val mixPalette = effectivePalette(appearance.yourMixCard.palette, appearance.homeSectionPalette)
    val folderName = videoList.folderPath?.substringAfterLast('/')?.ifBlank { null }
    val totalDurationMs = remember(videoList.queue) { videoList.queue.sumOf { it.durationMs } }
    // Artwork gradient from the current video thumbnail, reusing the
    // Kotlin seed extraction; null (no frame / extraction failure)
    // falls back to the theme gradient in HomeHeroCard.
    val heroContext = LocalContext.current
    val heroDark = LocalSolinaPlayerDarkTheme.current
    val currentVideoForArt = videoList.visible.getOrNull(videoList.currentVisibleIndex)
        ?: videoList.queue.firstOrNull()
    val artworkScheme by androidx.compose.runtime.produceState<
        androidx.compose.material3.ColorScheme?
    >(initialValue = null, currentVideoForArt?.contentUriString, heroDark) {
        val video = currentVideoForArt
        value = if (video == null) {
            null
        } else {
            runCatching {
                val bitmap = loadVideoThumbnailBitmap(heroContext, video)
                if (bitmap == null) {
                    null
                } else {
                    val pair = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        generateColorSchemeFromSeed(extractSeedColor(bitmap))
                    }
                    if (heroDark) pair.dark else pair.light
                }
            }.getOrNull()
        }
    }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val isInlinePlaying = inlineIsPlaying && inlinePlayingUri != null &&
        videoList.queue.any { it.contentUriString == inlinePlayingUri }
    val currentVideo = videoList.visible.getOrNull(videoList.currentVisibleIndex)
    val currentProgress = currentVideo?.let { progressMap[it.contentUriString] }
    val hasResumePosition = showProgress && currentProgress != null &&
        currentProgress.positionMs > 0L

    val colors = mixPalette?.let { MaterialTheme.colorScheme.withPalette(it) }
        ?: artworkScheme
        ?: MaterialTheme.colorScheme
    HomeHeroCard(
        modifier = modifier,
        artworkScheme = artworkScheme,
        appearanceViewModel = appearanceViewModel
    ) {
        if (videoList.queue.isNotEmpty()) {
            monitor?.invoke()
        }
        // Title row: identical to Your Mix (title + subtitle, circular
        // action at the end). Chips live in the meta row below, so the
        // title is never truncated by them.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenAllClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.home_continue_only),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = RoundedSans,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp,
                        lineHeight = 32.sp
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = folderName ?: stringResource(R.string.home_continue_watching_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface.copy(alpha = 0.74f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (videoList.queue.isNotEmpty()) {
                Spacer(modifier = Modifier.width(8.dp))
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.ContextClick
                        )
                        onResumeClick()
                    },
                    modifier = Modifier.size(48.dp),
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = colors.surface.copy(alpha = 0.55f),
                        contentColor = colors.onSurface
                    )
                ) {
                    Icon(
                        imageVector = if (isInlinePlaying) {
                            Icons.Rounded.Pause
                        } else {
                            Icons.Rounded.PlayArrow
                        },
                        contentDescription = stringResource(
                            if (hasResumePosition) R.string.video_resume
                            else R.string.home_video_action_play
                        ),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        if (videoList.queue.isEmpty()) {
            SolinaEmptyState(
                title = stringResource(R.string.video_no_videos_title),
                subtitle = stringResource(R.string.video_no_videos_subtitle),
                icon = Icons.Rounded.VideoLibrary,
                compact = true,
                action = {
                    TextButton(onClick = onOpenAllClick) {
                        Text(stringResource(R.string.home_video_library))
                    }
                }
            )
        } else {
            // Meta row: thumbnail stack + playing bars + count/duration
            // chips, exactly where Your Mix puts artwork stack + chips.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val stackVideos = remember(videoList.queue) { videoList.queue.take(5) }
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .width((38 + 24 * (stackVideos.size - 1).coerceAtLeast(0)).dp)
                    ) {
                        stackVideos.forEachIndexed { index, video ->
                            VideoThumbnail(
                                video = video,
                                modifier = Modifier
                                    .size(38.dp)
                                    .align(Alignment.CenterStart)
                                    .offset(x = (24 * index).dp)
                                    .clip(CircleShape)
                                    .border(2.dp, colors.surface, CircleShape)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    PlayingEqIcon(
                        modifier = Modifier.size(width = 22.dp, height = 20.dp),
                        color = colors.primary,
                        isPlaying = isInlinePlaying
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixStatChip(
                        text = stringResource(R.string.home_video_count_label, videoList.queue.size),
                        onClick = onOpenAllClick
                    )
                    MixStatChip(
                        text = HomeMediaFilter.formatCompactMixDuration(totalDurationMs),
                        onClick = onOpenAllClick
                    )
                }
            }

            // Full-width tertiary button, same place/height/radius as
            // Play today's mix; resumes the monitor video (or pauses it
            // while it is playing inline).
            FilledTonalButton(
                onClick = {
                    haptic.performHapticFeedback(
                        androidx.compose.ui.hapticfeedback.HapticFeedbackType.ContextClick
                    )
                    onResumeClick()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (isInlinePlaying) colors.primary else colors.tertiaryContainer,
                    contentColor = if (isInlinePlaying) colors.onPrimary else colors.onTertiaryContainer
                )
            ) {
                Icon(
                    imageVector = if (isInlinePlaying) {
                        Icons.Rounded.Pause
                    } else {
                        Icons.Rounded.PlayArrow
                    },
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (hasResumePosition) R.string.video_resume
                        else R.string.home_video_action_play
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                videoList.visible.forEachIndexed { index, video ->
                    val isCurrent = index == videoList.currentVisibleIndex
                    val progress = progressMap[video.contentUriString]
                    val progressFraction = if (showProgress && progress != null && video.durationMs > 0) {
                        (progress.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .combinedClickable(
                                onClick = {
                                    haptic.performHapticFeedback(
                                        androidx.compose.ui.hapticfeedback.HapticFeedbackType.ContextClick
                                    )
                                    onVideoClick(video)
                                },
                                onLongClick = { onVideoLongClick(video) }
                            ),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isCurrent) {
                                colors.primaryContainer.copy(alpha = 0.56f)
                            } else {
                                colors.surfaceContainer
                            }
                        ),
                        elevation = CardDefaults.cardElevation(0.dp)
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.padding(11.dp).fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                VideoThumbnail(
                                    video = video,
                                    progressFraction = 0f,
                                    showEpisodeBadge = true,
                                    modifier = Modifier
                                        .width(82.dp)
                                        .height(46.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                )
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = video.displayTitle,
                                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isCurrent) colors.primary else colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = listOf(
                                            HomeMediaFilter.cleanVideoSubtitle(
                                                video,
                                                stringResource(R.string.home_unknown_artist)
                                            ),
                                            formatDuration(video.durationMs)
                                        ).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                                        color = colors.onSurface.copy(alpha = 0.72f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (isCurrent) {
                                    Spacer(Modifier.width(12.dp))
                                    PlayingEqIcon(
                                        modifier = Modifier.size(width = 18.dp, height = 16.dp),
                                        color = colors.primary,
                                        isPlaying = isInlinePlaying
                                    )
                                }
                            }
                            // Watched-progress thin bar under the row,
                            // only where a saved position exists.
                            if (progressFraction > 0.01f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 11.dp)
                                        .padding(bottom = 8.dp)
                                        .height(3.dp)
                                        .clip(CircleShape)
                                        .background(colors.onSurface.copy(alpha = 0.14f))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(progressFraction)
                                            .height(3.dp)
                                            .clip(CircleShape)
                                            .background(colors.primary)
                                    )
                                }
                            }
                        }
                    }
                }
                if (videoList.queue.size > videoList.visible.size) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = onOpenAllClick,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.home_continue_watching_view_all,
                                    videoList.queue.size
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = null,
                                tint = colors.onSurface,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MixStatChip(
    text: String,
    onClick: () -> Unit = {}
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.62f),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongListItemFavs(
    modifier: Modifier = Modifier,
    cardCorners: Dp = 12.dp,
    songId: String = "",
    title: String,
    artist: String,
    albumArtUrl: String?,
    isPlaying: Boolean,
    isCurrentSong: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (isCurrentSong) colors.primaryContainer.copy(alpha = 0.56f) else colors.surfaceContainer
    val contentColor = if (isCurrentSong) colors.primary else colors.onSurface
    val unknownArtist = stringResource(R.string.home_unknown_artist)
    val cleanArtist = remember(artist, unknownArtist) {
        HomeMediaFilter.cleanArtistDisplay(artist, unknownArtist)
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(cardCorners))
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                } else {
                    Modifier.clickable(onClick = onClick)
                }
            ),
        shape = RoundedCornerShape(cardCorners),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Row(
            modifier = Modifier
                .padding(11.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(0.9f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SongArtworkTile(
                    songId = songId.ifEmpty { title },
                    albumArtUrl = albumArtUrl,
                    contentDescription = stringResource(R.string.cd_album_art_for_title, title),
                    shape = RoundedCornerShape(10.dp),
                    iconSize = 22.dp,
                    modifier = Modifier.size(46.dp)
                )
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                        fontWeight = if (isCurrentSong) FontWeight.Bold else FontWeight.Medium,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = cleanArtist,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                        color = contentColor.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (isCurrentSong) {
                Spacer(Modifier.width(12.dp))
                PlayingEqIcon(
                    modifier = Modifier
                        .weight(0.1f)
                        .size(width = 18.dp, height = 16.dp),
                    color = colors.primary,
                    isPlaying = isPlaying
                )
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun SongListItemFavsWrapper(
    song: Song,
    playerViewModel: PlayerViewModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val stablePlayerState by playerViewModel.stablePlayerState.collectAsStateWithLifecycle()

    SongListItemFavs(
        modifier = modifier,
        cardCorners = 0.dp,
        songId = song.id,
        title = song.title,
        artist = song.displayArtist.ifBlank { stringResource(R.string.unknown_artist) },
        albumArtUrl = song.albumArtUriString,
        isPlaying = stablePlayerState.isPlaying,
        isCurrentSong = song.id == stablePlayerState.currentSong?.id,
        onClick = onClick
    )
}
