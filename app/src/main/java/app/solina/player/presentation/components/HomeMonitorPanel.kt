package app.solina.player.presentation.components

import androidx.compose.foundation.background
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs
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
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.data.preferences.LastPlaybackKind
import app.solina.player.data.preferences.SeekBarStyleNames
import app.solina.player.presentation.viewmodel.AppearanceViewModel
import app.solina.player.presentation.viewmodel.PlayerViewModel
import app.solina.player.presentation.viewmodel.VideoViewModel
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.utils.formatDuration

/** Height of the Home monitor panel: ~17.85% of the screen height (15% less than round 2's 21%). */
private const val MONITOR_HEIGHT_FRACTION = 0.1517f

private enum class MonitorMode { HERO, MUSIC, VIDEO }

/**
 * Home monitor panel: embedded at the top of the music hero card
 * (music only) and the Continue Watching video hero card (video only),
 * ~15% of the screen height (15% less than before, 2026-12-28).
 *
 * What it shows, in priority order:
 * - the video that is playing in the app video holder,
 * - the music that is playing in the app music player,
 * - otherwise the most recently played of a paused song / paused video
 *   (by saved timestamp), so a stop or an app restart comes back to the
 *   previous state, resumable — the paused song falls back to the
 *   persisted last-played song when the player has no current song,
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
    // Round 2 (2026-12-02): the persisted last-played song, for the
    // resume state when the player has no current song.
    lastPlayedSong: Song?,
    lastPlayedPositionMs: Long,
    musicResumeAtMs: Long,
    videoResumeAtMs: Long,
    lastPlaybackKind: LastPlaybackKind?,
    videoResumePositionMs: Long,
    onResumeLastPlayedSong: (Song, Long) -> Unit,
    onStepLastPlayedSong: (Song, Int) -> Unit,
    onSaveMoment: (HomeMoment, String) -> Unit,
    onResize: (Int) -> Unit,
    monitorSize: Int = 1,
    scopeMode: HomeMode = HomeMode.ALL,
    // Hero-card round (2026-12-28): embedded inside a hero card, so the
    // panel drops its own outer margin and uses the card's inner radius.
    embedded: Boolean = false,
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

    // scopeMode is a hard constraint in the hero cards: the music card's
    // monitor never shows video and the video card's never shows music,
    // even while the other kind is playing.
    val activeVideo = if (scopeMode == HomeMode.AUDIO) null
        else inlineVideo ?: holderCurrentVideo ?: resumeVideo
    // Round 2: the live song, or the persisted last-played one when the
    // player has nothing (stopped / restarted) — its position is the
    // saved one, not the live playback position.
    val monitorSong = if (scopeMode == HomeMode.VIDEO) null
        else currentSong ?: lastPlayedSong
    val monitorPositionMs = if (currentSong != null) musicPositionMs else lastPlayedPositionMs
    var overrideMode by remember(scopeMode, inlineIsPlaying, isMusicPlaying,
        activeVideo?.contentUriString, monitorSong?.id) { mutableStateOf<MonitorMode?>(null) }
    val mode = overrideMode ?: when {
        inlineIsPlaying && activeVideo != null -> MonitorMode.VIDEO
        isMusicPlaying && monitorSong != null -> MonitorMode.MUSIC
        scopeMode == HomeMode.VIDEO && activeVideo != null -> MonitorMode.VIDEO
        scopeMode == HomeMode.AUDIO && monitorSong != null -> MonitorMode.MUSIC
        monitorSong != null && activeVideo != null ->
            if (
                resolveFloatingPlaybackKind(
                    hasMusic = true,
                    hasVideo = true,
                    isMusicPlaying = isMusicPlaying,
                    isVideoPlaying = inlineIsPlaying,
                    lastPlaybackKind = lastPlaybackKind,
                    musicResumeAtMs = musicResumeAtMs,
                    videoResumeAtMs = videoResumeAtMs
                ) == LastPlaybackKind.VIDEO
            ) {
                MonitorMode.VIDEO
            } else {
                MonitorMode.MUSIC
            }
        monitorSong != null -> MonitorMode.MUSIC
        activeVideo != null -> MonitorMode.VIDEO
        else -> MonitorMode.HERO
    }

    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    // Every size is 15% shorter than before (2026-12-28): compact
    // 144→122dp, standard 196–230→167–196dp, large 250–340→213–289dp.
    val panelHeight = when (monitorSize) {
        0 -> 122.dp
        2 -> (screenHeight * 0.2635f).coerceIn(213.dp, 289.dp)
        else -> (screenHeight * MONITOR_HEIGHT_FRACTION).coerceIn(167.dp, 196.dp)
    }
    val panelShape = RoundedCornerShape(if (embedded) 20.dp else 24.dp)
    val animatedHeight by animateDpAsState(panelHeight, label = "Monitor height")
    val palette by playerViewModel.currentAlbumArtColorSchemePair.collectAsStateWithLifecycle()
    val coverColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f)
        palette?.dark?.primary else palette?.light?.primary
    val expand by rememberUpdatedState(if (mode == MonitorMode.VIDEO) onOpenFullVideoPlayer else onOpenFullMusicPlayer)
    val resize by rememberUpdatedState(onResize)
    val switchable = monitorSong != null && activeVideo != null
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = if (embedded) 0.dp else 16.dp)
            .height(animatedHeight *
                LocalConfiguration.current.fontScale.coerceIn(1f, 1.5f))
            .clip(panelShape)
    ) {
        // Round 3 (2026-12-02): playback layout stays English (LTR) in
        // every language — Persian RTL must not mirror the monitor's
        // transport / seek bar / title row.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            when (mode) {
            MonitorMode.HERO -> MonitorHeroContent(
                featuredSong = featuredSong,
                hasAnyMusic = hasAnyMusic,
                onPlayNow = onPlayNow,
                onPlayFeaturedSong = onPlayFeaturedSong
            )

            MonitorMode.MUSIC -> MonitorMusicContent(
                song = monitorSong!!,
                tint = coverColor ?: MaterialTheme.colorScheme.primary,
                compact = monitorSize == 0,
                actions = {
                    HomePlaybackActions({ HomeMoment(monitorSong, null, monitorPositionMs) },
                        monitorSize, onResize, onSaveMoment)
                },
                isPlaying = isMusicPlaying,
                positionMs = monitorPositionMs,
                durationMs = if (currentSong != null) musicDurationMs else monitorSong.duration,
                onPlayPause = {
                    if (currentSong != null) {
                        playerViewModel.playPause()
                    } else {
                        onResumeLastPlayedSong(monitorSong, monitorPositionMs)
                    }
                },
                onPrevious = {
                    if (currentSong != null) {
                        playerViewModel.previousSong()
                    } else {
                        onStepLastPlayedSong(monitorSong, -1)
                    }
                },
                onNext = {
                    if (currentSong != null) {
                        playerViewModel.nextSong()
                    } else {
                        onStepLastPlayedSong(monitorSong, 1)
                    }
                },
                onSeek = { position ->
                    if (currentSong != null) {
                        playerViewModel.seekTo(position)
                    } else {
                        onResumeLastPlayedSong(monitorSong, position)
                    }
                },
                onOpenFullPlayer = onOpenFullMusicPlayer
            )

            MonitorMode.VIDEO -> MonitorVideoContent(
                video = activeVideo!!,
                compact = monitorSize == 0,
                actions = {
                    HomePlaybackActions({ HomeMoment(null, activeVideo,
                        if (inlinePlayer != null) inlinePositionMs else videoResumePositionMs) },
                        monitorSize, onResize, onSaveMoment)
                },
                player = inlinePlayer,
                isPlaying = inlineIsPlaying,
                // No live player (resume state): show the saved position.
                positionMs = if (inlinePlayer != null) inlinePositionMs else videoResumePositionMs,
                durationMs = inlineDurationMs.takeIf { it > 0 } ?: activeVideo.durationMs,
                onPlayPause = {
                    if (inlinePlayer == null) onVideoPlay(activeVideo) else holder.togglePlayPause()
                },
                onPrevious = { onVideoStep(-1) },
                onNext = { onVideoStep(1) },
                onSeek = { position ->
                    if (inlinePlayer == null) holder.playBookmark(activeVideo.contentUriString, position)
                    else holder.seekTo(position)
                },
                onOpenFullPlayer = onOpenFullVideoPlayer
            )
        }
        }
        // Keep gestures off transport controls and the seek bar. The title
        // area handles swipes, while the menu remains a tap-accessible fallback.
        if (mode != MonitorMode.HERO) {
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .padding(horizontal = 106.dp).height(62.dp)
                .pointerInput(mode, switchable) {
                    var delta = Offset.Zero
                    val threshold = 26.dp.toPx()
                    detectDragGestures(
                        onDragStart = { delta = Offset.Zero },
                        onDragEnd = {
                            if (abs(delta.y) > abs(delta.x) && delta.y < -threshold) expand()
                            else if (switchable && abs(delta.x) > threshold && abs(delta.x) > abs(delta.y)) {
                                overrideMode = if (mode == MonitorMode.MUSIC) MonitorMode.VIDEO else MonitorMode.MUSIC
                            }
                        },
                        onDrag = { change, amount -> change.consume(); delta += amount }
                    )
                }
                .pointerInput(monitorSize) {
                    var distance = 0f
                    val threshold = 22.dp.toPx()
                    detectDragGesturesAfterLongPress(
                        onDragStart = { distance = 0f },
                        onDragEnd = {
                            if (abs(distance) > threshold) {
                                resize((monitorSize + if (distance > 0) 1 else -1).coerceIn(0, 2))
                            }
                        },
                        onDrag = { change, amount -> change.consume(); distance += amount.y }
                    )
                }
            ) {
                Box(Modifier.align(Alignment.TopCenter).padding(top = 5.dp).size(34.dp, 4.dp)
                    .background(Color.White.copy(alpha = 0.65f), CircleShape))
            }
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
    tint: Color,
    song: Song,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenFullPlayer: () -> Unit,
    compact: Boolean,
    actions: @Composable () -> Unit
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
                            tint.copy(alpha = 0.22f),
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
                            fontWeight = FontWeight.Bold,
                            fontSize = MaterialTheme.typography.titleSmall.fontSize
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
                actions()
                IconButton(
                    onClick = onOpenFullPlayer,
                    modifier = Modifier.size(48.dp)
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
                if (!compact && LocalConfiguration.current.screenHeightDp > 1100) EqBars(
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
                if (!compact) MonitorSeekBar(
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
    onOpenFullPlayer: () -> Unit,
    compact: Boolean,
    actions: @Composable () -> Unit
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
                        fontWeight = FontWeight.Bold,
                        fontSize = MaterialTheme.typography.titleSmall.fontSize
                    ),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                actions()
                IconButton(
                    onClick = onOpenFullPlayer,
                    modifier = Modifier.size(48.dp)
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
                if (!compact) MonitorSeekBar(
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
    modifier: Modifier = Modifier,
    large: Boolean = false
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
    ) {
        IconButton(onClick = onPrevious, modifier = Modifier.size(if (large) 64.dp else 36.dp)) {
            Icon(
                imageVector = Icons.Rounded.SkipPrevious,
                contentDescription = stringResource(R.string.previous_track),
                tint = contentColor,
                modifier = Modifier.size(if (large) 40.dp else 26.dp)
            )
        }
        Surface(
            onClick = onPlayPause,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(if (large) 76.dp else 44.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_pause else R.string.cd_play
                    ),
                    modifier = Modifier.size(if (large) 44.dp else 24.dp)
                )
            }
        }
        IconButton(onClick = onNext, modifier = Modifier.size(if (large) 64.dp else 36.dp)) {
            Icon(
                imageVector = Icons.Rounded.SkipNext,
                contentDescription = stringResource(R.string.next_track),
                tint = contentColor,
                modifier = Modifier.size(if (large) 40.dp else 26.dp)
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
    modifier: Modifier = Modifier,
    // Round 3 (2026-12-02): the monitor seek bar follows the Customise
    // seek-bar style (wavy / classic / mountain wave).
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    val seekBarStyle by appearanceViewModel.seekBarStyle.collectAsStateWithLifecycle()
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    val fraction = if (durationMs > 0) {
        (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val shownFraction = if (dragging) dragFraction else fraction
    Column(modifier = modifier) {
        when (seekBarStyle) {
            SeekBarStyleNames.CLASSIC -> Slider(
                value = shownFraction,
                onValueChange = {
                    dragging = true
                    dragFraction = it
                },
                onValueChangeFinished = {
                    dragging = false
                    onSeek((dragFraction * durationMs).toLong())
                },
                colors = SliderDefaults.colors(
                    thumbColor = contentColor,
                    activeTrackColor = contentColor,
                    inactiveTrackColor = contentColor.copy(alpha = 0.35f)
                ),
                modifier = Modifier.fillMaxWidth()
            )
            SeekBarStyleNames.MOUNTAIN -> MountainWaveSlider(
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
                modifier = Modifier.fillMaxWidth()
            )
            else -> WavySliderExpressive(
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
        }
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

@Composable
internal fun CarControls(player: PlayerViewModel) {
    val state by player.stablePlayerState.collectAsStateWithLifecycle()
    val song = state.currentSong ?: return
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    androidx.compose.material3.AssistChip(onClick = { open = true },
        label = { Text(stringResource(R.string.study_car)) })
    if (!open) return
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { open = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                modifier = Modifier.padding(12.dp)) {
                Text(song.title, style = MaterialTheme.typography.headlineMedium, maxLines = 1)
                Text(song.artist, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    MonitorTransport(state.isPlaying, { player.playPause() }, { player.previousSong() },
                        { player.nextSong() }, MaterialTheme.colorScheme.onBackground, large = true)
                }
                Button(onClick = { open = false }) { Text(stringResource(R.string.cd_close)) }
            }
        }
    }
}
