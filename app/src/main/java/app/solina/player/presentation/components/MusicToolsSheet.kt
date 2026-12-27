package app.solina.player.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import app.solina.player.R
import app.solina.player.presentation.navigation.Screen
import app.solina.player.presentation.navigation.navigateSafely
import app.solina.player.presentation.viewmodel.HomeCustomizationViewModel
import app.solina.player.presentation.viewmodel.HomeMediaViewModel
import app.solina.player.presentation.viewmodel.PlayerViewModel
import app.solina.player.presentation.viewmodel.VideoViewModel
import kotlinx.coroutines.flow.map

/**
 * Music-section home for the tools that used to crowd Home
 * (2026-12-27 Home redesign): scope chips, Manage pins / Pair music
 * and video (HomeShelf), timed/BPM mixes, Export/Import queue and
 * moments (HomeDiscovery), plus the Daily Mix entry. Nothing was
 * deleted — it all moved here from Home.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicToolsSheet(
    navController: NavController,
    playerViewModel: PlayerViewModel,
    onDismiss: () -> Unit,
    homeMediaViewModel: HomeMediaViewModel = hiltViewModel(),
    homeCustomizationViewModel: HomeCustomizationViewModel = hiltViewModel(),
    videoViewModel: VideoViewModel = hiltViewModel()
) {
    val layoutPrefs by homeCustomizationViewModel.layoutPrefs.collectAsStateWithLifecycle()
    val allSongs by playerViewModel.allSongsFlow.collectAsStateWithLifecycle()
    val allVideos by videoViewModel.videos.collectAsStateWithLifecycle()
    val playbackHistory by playerViewModel.playbackHistory.collectAsStateWithLifecycle()
    val currentSong by remember(playerViewModel.stablePlayerState) {
        playerViewModel.stablePlayerState.map { it.currentSong }
    }.collectAsStateWithLifecycle(initialValue = playerViewModel.stablePlayerState.value.currentSong)
    val activeQueue by remember(playerViewModel) {
        playerViewModel.playerUiState.map { it.currentPlaybackQueue }
    }.collectAsStateWithLifecycle(
        initialValue = playerViewModel.playerUiState.value.currentPlaybackQueue
    )
    var mode by remember { mutableStateOf(HomeMode.ALL) }
    val holder = videoViewModel.videoPlaybackHolder
    val privateMode = layoutPrefs.hideHomeHistory

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.music_tools_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 20.dp)
            )
            FilledTonalButton(
                onClick = {
                    onDismiss()
                    navController.navigateSafely(Screen.DailyMixScreen.route)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
            ) {
                Text(text = stringResource(R.string.presentation_batch_b_daily_mix_title))
            }
            HomeModes(mode, playerViewModel) { mode = it }
            if (!privateMode) {
                HomeShelf(
                    homeMediaViewModel, mode, allSongs, allVideos, layoutPrefs,
                    update = homeCustomizationViewModel::updateLayout,
                    navigate = { route ->
                        onDismiss()
                        navController.navigateSafely(route)
                    },
                    play = { queue, position, name ->
                        queue.firstOrNull()?.let {
                            playerViewModel.playSongs(queue, it, name, startPositionMs = position)
                        }
                    },
                    watch = { video, position ->
                        if (position >= 0L) holder.playBookmark(video.contentUriString, position)
                        else holder.play(video.contentUriString)
                    }
                )
            }
            HomeDiscovery(
                homeMediaViewModel, mode, allSongs, allVideos,
                if (privateMode) emptyList() else playbackHistory,
                layoutPrefs.mixStyle,
                { style -> homeCustomizationViewModel.updateLayout { it.copy(mixStyle = style) } },
                layoutPrefs.filterShortAudioInMix, privateMode, currentSong, activeQueue,
                play = { queue, position, name ->
                    queue.firstOrNull()?.let {
                        playerViewModel.playSongs(queue, it, name, startPositionMs = position)
                    }
                },
                watch = { video, position ->
                    if (position > 0L) holder.playBookmark(video.contentUriString, position)
                    else holder.play(video.contentUriString)
                }
            )
        }
    }
}
