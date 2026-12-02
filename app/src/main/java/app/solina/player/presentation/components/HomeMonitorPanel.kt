package app.solina.player.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.presentation.viewmodel.PlayerViewModel
import app.solina.player.presentation.viewmodel.VideoViewModel
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.utils.formatDuration

/** Height of the Home monitor panel: 30% of the screen height, like the reference banner. */
private const val MONITOR_HEIGHT_FRACTION = 0.30f

private enum class MonitorMode { HERO, MUSIC, VIDEO }

/**
 * Home monitor panel (Home redesign, 2026-12-02): a full-width panel at the
 * very top of Home, the same size as the hero banner in the reference
 * mockup (~30% of the screen height).
 *
 * What it shows, in priority order:
 * - the video that is playing (or paused) in the app video holder,
 * - the music that is playing (or paused) in the app music player,
 * - otherwise the hero banner: "Enjoy Your Music" + Play Now (shuffle all),
 *   with the last added music as the featured item on first launch.
 *
 * Music and video each have their own monitor graphics: music gets album
 * art + animated equalizer + wave seek bar; video gets the live video
 * itself + transport + wave seek bar. Playback itself is app-scoped (the
 * shared PlayerViewModel / VideoPlaybackHolder), so leaving Home never
 * stops it — it simply moves to the floating now-playing bar.
 */
@Composable
fun HomeMonitorPanel(
    playerViewModel: PlayerViewModel,
    videoViewModel: VideoViewModel,
    inlineVideo: VideoItem?,
    resumeVideo: VideoItem?,
    featuredSong: Song?,
    hasAnyMusic: Boolean,
    onPlayNow: () -> Unit,
    onPlayFeaturedSong: (Song) -> Unit,
    onOpenFullMusicPlayer: () -> Unit,
    onOpenFullVideoPlayer: () -> Unit,
    onVideoPlay: (VideoItem) -> Unit,
    onVideoStep: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val stablePlayerState by playerViewModel.stablePlayerState.collectAsStateWithLifecycle()
    val currentSong = stablePlayerState.currentSong
    val isMusicPlaying = stablePlayerState.isPlaying
    val musicDurationMs = stablePlayerState.totalDuration
    val musicPositionMs by playerViewModel.currentPlaybackPosition.collectAsStateWithLifecycle()

    val holder = videoViewModel.videoPlaybackHolder
    val inlinePlayer by holder.player.collectAsStateWithLifecycle()
    val inlineIsPlaying by holder.isPlaying.collectAsStateWithLifecycle()
    val inlinePositionMs by holder.positionMs.collectAsStateWithLifecycle()
    val inlineDurationMs by holder.durationMs.collectAsStateWithLifecycle()
    val holderCurrentVideo by holder.currentVideo.collectAsStateWithLifecycle()

    val activeVideo = inlineVideo ?: holderCurrentVideo ?: resumeVideo
    val mode = when {
        inlineIsPlaying -> MonitorMode.VIDEO
        isMusicPlaying -> MonitorMode.MUSIC
        currentSong != null -> MonitorMode.MUSIC
        activeVideo != null -> MonitorMode.VIDEO
        else -> MonitorMode.HERO
    }

    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val panelShape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(screenHeight * MONITOR_HEIGHT_FRACTION)
            .clip(panelShape)
    ) {
        when (mode) {
            MonitorMode.HERO -> MonitorHeroContent(
                featuredSong = featuredSong,
                hasAnyMusic = hasAnyMusic,
                onPlayNow = onPlayNow,
                onPlayFeaturedSong = onPlayFeaturedSong
            )

            MonitorMode.MUSIC -> MonitorMusicContent(
                song = currentSong!!,
                isPlaying = isMusicPlaying,
                positionMs = musicPositionMs,
                durationMs = musicDurationMs,
                onPlayPause = { playerViewModel.playPause() },
                onPrevious = { playerViewModel.previousSong() },
                onNext = { playerViewModel.nextSong() },
                onSeek = { playerViewModel.seekTo(it) },
                onOpenFullPlayer = onOpenFullMusicPlayer
            )

            MonitorMode.VIDEO -> MonitorVideoContent(
                video = activeVideo!!,
                player = inlinePlayer,
                isPlaying = inlineIsPlaying,
                positionMs = inlinePositionMs,
                durationMs = inlineDurationMs,
                onPlayPause = {
                    if (inlinePlayer == null) onVideoPlay(activeVideo) else holder.togglePlayPause()
                },
                onPrevious = { onVideoStep(-1) },
                onNext = { onVideoStep(1) },
                onSeek = { holder.seekTo(it) },
                onOpenFullPlayer = onOpenFullVideoPlayer
            )
        }
    }
}

/** Idle state: hero banner. Featured song (last added music on first launch) is the backdrop. */
@Composable
private fun MonitorHeroContent(
    featuredSong: Song?,
    hasAnyMusic: Boolean,
    onPlayNow: () -> Unit,
    onPlayFeaturedSong: (Song) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val hasArt = !featuredSong?.albumArtUriString.isNullOrBlank()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(
                        colors.primaryContainer,
                        colors.secondaryContainer,
                        colors.tertiaryContainer
                    )
                )
            )
            .then(
                if (featuredSong != null) {
                    Modifier.clickable { onPlayFeaturedSong(featuredSong) }
                } else {
                    Modifier
                }
            )
    ) {
        if (hasArt) {
            SongArtworkTile(
                songId = featuredSong!!.id,
                albumArtUrl = featuredSong.albumArtUriString,
                contentDescription = null,
                shape = RectangleShape,
                modifier = Modifier.fillMaxSize()
            )
            // Scrim so the headline and Play Now stay legible on any art.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.35f),
                                Color.Black.copy(alpha = 0.15f),
                                Color.Black.copy(alpha = 0.65f)
                            )
                        )
                    )
            )
        }
        val onHeroContent = if (hasArt) Color.White else colors.onSurface
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.home_monitor_hero_title),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = RoundedSans
                    ),
                    color = onHeroContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.home_monitor_hero_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = onHeroContent.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (featuredSong != null) {
                    Text(
                        text = featuredSong.title,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = onHeroContent.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Button(
                onClick = onPlayNow,
                enabled = hasAnyMusic,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary
                ),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.height(44.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.home_monitor_play_now),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Music monitor: full-bleed album art + animated equalizer + transport + wave seek bar. */
@Composable
private fun MonitorMusicContent(
    song: Song,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenFullPlayer: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        SongArtworkTile(
            songId = song.id,
            albumArtUrl = song.albumArtUriString,
            contentDescription = null,
            shape = RectangleShape,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Black.copy(alpha = 0.55f),
                            Color.Black.copy(alpha = 0.15f),
                            Color.Black.copy(alpha = 0.65f)
                        )
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold
                        ),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = song.displayArtist,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onOpenFullPlayer,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInFull,
                        contentDescription = stringResource(R.string.home_open_full_player),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column {
                EqBars(
                    isPlaying = isPlaying,
                    color = Color.White,
                    modifier = Modifier.size(width = 24.dp, height = 20.dp)
                )
                Spacer(Modifier.height(4.dp))
                MonitorTransport(
                    isPlaying = isPlaying,
                    onPlayPause = onPlayPause,
                    onPrevious = onPrevious,
                    onNext = onNext,
                    contentColor = Color.White,
                    modifier = Modifier.fillMaxWidth()
                )
                MonitorSeekBar(
                    positionMs = positionMs,
                    durationMs = durationMs,
                    isPlaying = isPlaying,
                    onSeek = onSeek,
                    contentColor = Color.White,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/** Video monitor: the live video itself + transport + wave seek bar. */
@Composable
private fun MonitorVideoContent(
    video: VideoItem,
    player: ExoPlayer?,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenFullPlayer: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        if (player != null) {
            AndroidView(
                factory = { context ->
                    PlayerView(context).apply {
                        this.player = player
                        useController = false
                    }
                },
                update = { view -> view.player = player },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            VideoThumbnail(
                video = video,
                modifier = Modifier.fillMaxSize()
            )
        }
        // Bottom scrim so transport + seek stay legible over the video.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Black.copy(alpha = 0.25f),
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.65f)
                        )
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = video.displayTitle,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onOpenFullPlayer,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInFull,
                        contentDescription = stringResource(R.string.home_open_full_player),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column {
                MonitorTransport(
                    isPlaying = isPlaying,
                    onPlayPause = onPlayPause,
                    onPrevious = onPrevious,
                    onNext = onNext,
                    contentColor = Color.White,
                    modifier = Modifier.fillMaxWidth()
                )
                MonitorSeekBar(
                    positionMs = positionMs,
                    durationMs = durationMs,
                    isPlaying = isPlaying,
                    onSeek = onSeek,
                    contentColor = Color.White,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/** Previous / play-pause / next transport row shared by the music and video monitors. */
@Composable
private fun MonitorTransport(
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
    ) {
        IconButton(onClick = onPrevious, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = Icons.Rounded.SkipPrevious,
                contentDescription = stringResource(R.string.previous_track),
                tint = contentColor,
                modifier = Modifier.size(26.dp)
            )
        }
        Surface(
            onClick = onPlayPause,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(44.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_pause else R.string.cd_play
                    ),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        IconButton(onClick = onNext, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = Icons.Rounded.SkipNext,
                contentDescription = stringResource(R.string.next_track),
                tint = contentColor,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

/** Wave-shaped seek bar with elapsed / total labels, shared by both monitors. */
@Composable
private fun MonitorSeekBar(
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    val fraction = if (durationMs > 0) {
        (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val shownFraction = if (dragging) dragFraction else fraction
    Column(modifier = modifier) {
        WavySliderExpressive(
            value = { shownFraction },
            onValueChange = {
                dragging = true
                dragFraction = it
            },
            onValueCommit = {
                dragging = false
                onSeek((dragFraction * durationMs).toLong())
            },
            isPlaying = isPlaying,
            activeTrackColor = contentColor,
            inactiveTrackColor = contentColor.copy(alpha = 0.35f),
            thumbColor = contentColor,
            strokeWidth = 5.dp,
            thumbRadius = 8.dp,
            wavelength = 30.dp,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatDuration(
                    if (dragging) (dragFraction * durationMs).toLong() else positionMs
                ),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.85f)
            )
            Text(
                text = formatDuration(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.85f)
            )
        }
    }
}

/**
 * Four quick tiles (Music / Videos / Favorites / Recent) linking to existing
 * sections — the screenshot's tile row, in the current light theme.
 */
@Composable
fun HomeQuickTiles(
    onMusicClick: () -> Unit,
    onVideosClick: () -> Unit,
    onFavoritesClick: () -> Unit,
    onRecentClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HomeQuickTile(
            labelRes = R.string.home_music_card_title,
            icon = Icons.Rounded.MusicNote,
            tint = MaterialTheme.colorScheme.primary,
            onClick = onMusicClick,
            modifier = Modifier.weight(1f)
        )
        HomeQuickTile(
            labelRes = R.string.home_video_card_title,
            icon = Icons.Rounded.VideoLibrary,
            tint = MaterialTheme.colorScheme.tertiary,
            onClick = onVideosClick,
            modifier = Modifier.weight(1f)
        )
        HomeQuickTile(
            labelRes = R.string.library_tab_liked,
            icon = Icons.Rounded.Favorite,
            tint = MaterialTheme.colorScheme.error,
            onClick = onFavoritesClick,
            modifier = Modifier.weight(1f)
        )
        HomeQuickTile(
            labelRes = R.string.home_shortcut_recent,
            icon = Icons.Rounded.History,
            tint = MaterialTheme.colorScheme.secondary,
            onClick = onRecentClick,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun HomeQuickTile(
    labelRes: Int,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.height(76.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(tint.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(22.dp)
                )
            }
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
