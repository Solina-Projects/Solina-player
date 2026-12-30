package app.solina.player.presentation.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.solina.player.R
import app.solina.player.presentation.components.LibraryGradientHeader
import app.solina.player.presentation.components.LibraryHeaderButton
import app.solina.player.presentation.components.LibraryMainActionPill
import app.solina.player.presentation.components.VideoSelectionActionsHost
import app.solina.player.presentation.components.VideoHiddenFoldersBanner
import app.solina.player.presentation.components.VideoLibraryEmptyState
import app.solina.player.presentation.components.rememberVideoAccessState
import app.solina.player.presentation.components.subcomps.SelectionActionRow
import app.solina.player.presentation.navigation.Screen
import app.solina.player.presentation.navigation.navigateSafely
import app.solina.player.presentation.viewmodel.VideoViewModel
import app.solina.player.ui.theme.RoundedSans

/**
 * Video library: local videos only, newest first. Music never appears here.
 * Tapping a video opens the separate video player.
 *
 * UI unification (2026-12-30): same gradient header, Play all pill and
 * song-row cards as the Music library / Video folders.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoLibraryScreen(
    navController: NavController,
    videoViewModel: VideoViewModel = hiltViewModel()
) {
    val videos by videoViewModel.videos.collectAsStateWithLifecycle()
    val videoCount by videoViewModel.videoCount.collectAsStateWithLifecycle()
    val rawVideoCount by videoViewModel.rawVideoCount.collectAsStateWithLifecycle()
    val hiddenFolderCount by videoViewModel.hiddenFolderCount.collectAsStateWithLifecycle()
    val videosLoaded by videoViewModel.videosLoaded.collectAsStateWithLifecycle()
    val videoAccess = rememberVideoAccessState { videoViewModel.refreshVideos() }
    val progressMap by videoViewModel.videoProgressMap.collectAsStateWithLifecycle()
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
                        text = pluralStringResource(
                            R.plurals.video_count,
                            videoCount,
                            videoCount
                        ),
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
            if (videos.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, start = 10.dp, end = 10.dp)
                        .height(42.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LibraryMainActionPill(
                        text = stringResource(R.string.video_play_all),
                        icon = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        onClick = {
                            navController.navigateSafely(
                                Screen.VideoPlayer.createRoute(
                                    startUri = videos.first().contentUriString,
                                    queueUris = videos.map { it.contentUriString }
                                )
                            )
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (isSelectionMode) {
                SelectionActionRow(
                    selectedCount = selectedUris.size,
                    onSelectAll = {
                        videoViewModel.selectAllVideos(videos.map { it.contentUriString })
                    },
                    onDeselect = { videoViewModel.clearVideoSelection() },
                    onOptionsClick = { videoViewModel.openVideoSelectionSheet() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            if (videos.isNotEmpty() && hiddenFolderCount > 0) {
                VideoHiddenFoldersBanner(
                    hiddenFolderCount = hiddenFolderCount,
                    onShowAllFolders = { videoViewModel.clearHiddenFolders() },
                    onManageHiddenFolders = {
                        navController.navigateSafely(Screen.VideoFolders.route)
                    },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
            if (videos.isEmpty()) {
                VideoLibraryEmptyState(
                    hasVideoAccess = videoAccess.granted,
                    onRequestVideoAccess = videoAccess.request,
                    videosLoaded = videosLoaded,
                    rawVideoCount = rawVideoCount,
                    hiddenFolderCount = hiddenFolderCount,
                    onShowAllFolders = { videoViewModel.clearHiddenFolders() },
                    onManageHiddenFolders = {
                        navController.navigateSafely(Screen.VideoFolders.route)
                    },
                    onRefresh = { videoViewModel.refreshVideos() },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            } else {
                VideoFilesList(
                    videos = videos,
                    progressMap = progressMap,
                    isGrid = false,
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
            }
        }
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
