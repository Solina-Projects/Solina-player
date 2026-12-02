package app.solina.player.presentation.components

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.VideoProgressEntry
import app.solina.player.data.preferences.CornerRadii
import app.solina.player.presentation.utils.HomeMediaFilter
import app.solina.player.presentation.viewmodel.AppearanceViewModel
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.utils.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Home media sections (feature/music-and-video). Music and video stay cleanly
 * separated while sharing cohesive Material 3 Expressive visual craft and deep
 * user customisation.
 */

/** Bounded in-memory LRU cache for video frame thumbnails so scrolling never flashes or re-decodes. */
object VideoThumbnailCache {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

/**
 * Song artwork surface that displays [SmartImage] when album art exists, or a tasteful
 * deterministic tonal gradient with a crisp music glyph when artwork is missing —
 * avoiding monotonous flat-grey note walls across Home cards and mix previews.
 */
@Composable
fun SongArtworkTile(
    songId: String,
    albumArtUrl: String?,
    contentDescription: String?,
    shape: Shape,
    modifier: Modifier = Modifier,
    iconSize: Dp = 28.dp
) {
    if (!albumArtUrl.isNullOrBlank()) {
        SmartImage(
            model = albumArtUrl,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            shape = shape,
            modifier = modifier
        )
    } else {
        val colors = MaterialTheme.colorScheme
        val toneIndex = remember(songId) { abs(songId.hashCode()) % 4 }
        val (startColor, endColor, iconTint) = when (toneIndex) {
            0 -> Triple(colors.primaryContainer, colors.secondaryContainer, colors.onPrimaryContainer)
            1 -> Triple(colors.secondaryContainer, colors.tertiaryContainer, colors.onSecondaryContainer)
            2 -> Triple(colors.tertiaryContainer, colors.primaryContainer, colors.onTertiaryContainer)
            else -> Triple(colors.surfaceContainerHighest, colors.primaryContainer.copy(alpha = 0.7f), colors.primary)
        }
        Box(
            modifier = modifier
                .clip(shape)
                .background(Brush.linearGradient(listOf(startColor, endColor))),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.MusicNote,
                contentDescription = contentDescription,
                tint = iconTint.copy(alpha = 0.8f),
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/** Caps simultaneous thumbnail decodes so fast scrolling a big library cannot starve the CPU. */
private val thumbnailDecodeLimiter = Semaphore(3)

/** A video frame thumbnail loaded from MediaStore (cached via [VideoThumbnailCache]), with an optional watched-progress strip. */
@Composable
fun VideoThumbnail(
    video: VideoItem,
    modifier: Modifier = Modifier,
    progressFraction: Float = 0f
) {
    val context = LocalContext.current
    val key = video.contentUriString
    val cached = VideoThumbnailCache.get(key)
    val bitmap by produceState<Bitmap?>(initialValue = cached, key) {
        if (value != null) return@produceState
        val loaded = withContext(Dispatchers.IO) {
          thumbnailDecodeLimiter.withPermit {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(
                        Uri.parse(key),
                        Size(320, 180),
                        null
                    )
                } else {
                    null
                }
            }.getOrNull() ?: runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, Uri.parse(key))
                    // ~10% into the video (1..60 s) instead of a fixed 1 s, which is
                    // very often a black intro frame.
                    val frameTimeUs = (video.durationMs * 100L).coerceIn(1_000_000L, 60_000_000L)
                    retriever.getScaledFrameAtTime(
                        frameTimeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        320,
                        180
                    )
                } finally {
                    runCatching { retriever.release() }
                }
            }.getOrNull()
          }
        }
        if (loaded != null) {
            VideoThumbnailCache.put(key, loaded)
            value = loaded
        }
    }

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
        } else {
            ShimmerBox(modifier = Modifier.matchParentSize())
            Icon(
                imageVector = Icons.Rounded.VideoLibrary,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(28.dp)
            )
        }
        val clampedProgress = progressFraction.coerceIn(0f, 1f)
        if (clampedProgress > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color.Black.copy(alpha = 0.45f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(clampedProgress)
                        .height(3.dp)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
    }
}

/**
 * One-tap customizable shortcut strip for quick access to high-frequency destinations.
 * Users can show/hide or reorder it from Customise Home.
 */
@Composable
fun HomeQuickShortcutsRow(
    onRecentlyPlayedClick: () -> Unit,
    onVideoFoldersClick: () -> Unit,
    onEqualizerClick: () -> Unit,
    onDailyMixClick: () -> Unit,
    onAppearanceClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    data class ShortcutItem(
        val key: String,
        val labelRes: Int,
        val icon: ImageVector,
        val onClick: () -> Unit
    )
    val shortcuts = remember(
        onRecentlyPlayedClick,
        onVideoFoldersClick,
        onEqualizerClick,
        onDailyMixClick,
        onAppearanceClick
    ) {
        listOf(
            ShortcutItem("recent", R.string.home_shortcut_recent, Icons.Rounded.History, onRecentlyPlayedClick),
            ShortcutItem("folders", R.string.home_shortcut_video_folders, Icons.Rounded.Folder, onVideoFoldersClick),
            ShortcutItem("daily_mix", R.string.home_shortcut_daily_mix, Icons.Rounded.AutoAwesome, onDailyMixClick),
            ShortcutItem("eq", R.string.home_shortcut_equalizer, Icons.Rounded.Equalizer, onEqualizerClick),
            ShortcutItem("style", R.string.home_shortcut_appearance, Icons.Rounded.Palette, onAppearanceClick)
        )
    }

    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(shortcuts, key = { it.key }) { item ->
            Surface(
                onClick = item.onClick,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(17.dp)
                    )
                    Text(
                        text = stringResource(item.labelRes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Horizontal row of recently added music with readable typography, vivid fallback artwork,
 * Play All action, and long-press song options.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecentlyAddedMusicRow(
    songs: List<Song>,
    onSongClick: (Song) -> Unit,
    onOpenAllClick: () -> Unit,
    onSongLongClick: ((Song) -> Unit)? = null,
    onPlayAllClick: (() -> Unit)? = null,
    // Home redesign (2026-12-01): inline playback. When the currently
    // playing song is in this list the 5-across row becomes 3 items — the
    // playing song + its previous and next neighbours — with the playing
    // song centred, wider and 20% taller, album art as its background,
    // transport + seek bar inside, and a full-size button to the full player.
    playingSongId: String? = null,
    isPlaying: Boolean = false,
    positionMs: Long = 0L,
    durationMs: Long = 0L,
    onPlayPause: () -> Unit = {},
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
    onSeek: (Long) -> Unit = {},
    onOpenFullPlayer: () -> Unit = {},
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    if (songs.isEmpty()) return
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val recent = appearance.effectiveRecentMusicCards
    val cardScale = recent.scale
    val fontScale = recent.fontScale
    val cardCorners = recent.effectiveCorners
    val thumbCorners = cardCorners.insetBy(4)
    val unknownArtist = stringResource(R.string.home_unknown_artist)

    val playingIndex = songs.indexOfFirst { it.id == playingSongId }
    val isInlinePlaying = playingIndex >= 0

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.home_recent_music_title),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = RoundedSans
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (onPlayAllClick != null) {
                    Surface(
                        onClick = onPlayAllClick,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(R.string.home_play_all),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                TextButton(
                    onClick = onOpenAllClick,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.home_see_all),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp)
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val gap = recent.gap.dp
            val contentWidth = maxWidth - 32.dp
            // Refinements (2026-12-01): the 5-across / 3-item switch
            // animates instead of jump-cutting — crossfade + scale, and
            // AnimatedContent's size transform grows/shrinks the row.
            AnimatedContent(
                targetState = isInlinePlaying,
                transitionSpec = {
                    (fadeIn(animationSpec = tween(250)) +
                        scaleIn(initialScale = 0.96f, animationSpec = tween(250))) togetherWith
                        (fadeOut(animationSpec = tween(200)) +
                            scaleOut(targetScale = 0.96f, animationSpec = tween(200)))
                },
                label = "homeMusicRowMode"
            ) { inline ->
                if (!inline) {
                // Three spacious cards are easier to scan than five compressed tiles.
                val shown = songs.take(3)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    shown.forEach { song ->
                        HomeRecentMusicCard(
                            song = song,
                            unknownArtist = unknownArtist,
                            cardCorners = cardCorners,
                            thumbCorners = thumbCorners,
                            cardScale = cardScale,
                            fontScale = fontScale,
                            onClick = { onSongClick(song) },
                            onLongClick = { onSongLongClick?.invoke(song) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            } else {
                val window = homeInlineWindow(songs, playingIndex)
                val playing = songs[playingIndex]
                val sideW = (contentWidth - gap * 2) * (1f / 3.55f)
                val sideH = sideW + 52.dp * cardScale
                val centerH = sideH * 1.2f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(centerH),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    window.forEach { song ->
                        if (song.id == playing.id) {
                            HomeInlineMusicPlayerCard(
                                song = song,
                                unknownArtist = unknownArtist,
                                isPlaying = isPlaying,
                                positionMs = positionMs,
                                durationMs = durationMs,
                                onPlayPause = onPlayPause,
                                onPrevious = onPrevious,
                                onNext = onNext,
                                onSeek = onSeek,
                                onOpenFullPlayer = onOpenFullPlayer,
                                cardCorners = cardCorners,
                                fontScale = fontScale,
                                modifier = Modifier
                                    .weight(1.55f)
                                    .fillMaxHeight()
                            )
                        } else {
                            HomeRecentMusicCard(
                                song = song,
                                unknownArtist = unknownArtist,
                                cardCorners = cardCorners,
                                thumbCorners = thumbCorners,
                                cardScale = cardScale,
                                fontScale = fontScale,
                                onClick = { onSongClick(song) },
                                onLongClick = { onSongLongClick?.invoke(song) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(sideH)
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

/** Compact music card: square artwork + title + artist. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeRecentMusicCard(
    song: Song,
    unknownArtist: String,
    cardCorners: CornerRadii,
    thumbCorners: CornerRadii,
    cardScale: Float,
    fontScale: Float,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val cleanArtist = remember(song.displayArtist, unknownArtist) {
        HomeMediaFilter.cleanArtistDisplay(song.displayArtist, unknownArtist)
    }
    Card(
        modifier = modifier
            .clip(cardCorners.toShape())
            .combinedClickable(
                onClick = onClick,
                onLongClick = { onLongClick?.invoke() }
            ),
        shape = cardCorners.toShape(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Column(modifier = Modifier.padding(7.dp)) {
            SongArtworkTile(
                songId = song.id,
                albumArtUrl = song.albumArtUriString,
                contentDescription = null,
                shape = thumbCorners.toShape(),
                iconSize = 30.dp * cardScale,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
            )
            Spacer(Modifier.height(7.dp))
            Text(
                text = song.title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 12.5.sp * fontScale,
                    fontWeight = FontWeight.SemiBold
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = cleanArtist,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 11.sp * fontScale
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** The playing song, centred: full-bleed album art, transport + seek bar inside. */
@Composable
private fun HomeInlineMusicPlayerCard(
    song: Song,
    unknownArtist: String,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenFullPlayer: () -> Unit,
    cardCorners: CornerRadii,
    fontScale: Float,
    modifier: Modifier = Modifier
) {
    val cleanArtist = remember(song.displayArtist, unknownArtist) {
        HomeMediaFilter.cleanArtistDisplay(song.displayArtist, unknownArtist)
    }
    // Refinements (2026-12-01): fade + grow in when the playing song
    // changes. Same composition slot, so no view is recreated.
    val switchAnim = remember { Animatable(0f) }
    LaunchedEffect(song.id) {
        switchAnim.snapTo(0f)
        switchAnim.animateTo(1f, tween(250))
    }
    Card(
        modifier = modifier.graphicsLayer {
            alpha = switchAnim.value
            val scale = 0.97f + 0.03f * switchAnim.value
            scaleX = scale
            scaleY = scale
        },
        shape = cardCorners.toShape(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            SongArtworkTile(
                songId = song.id,
                albumArtUrl = song.albumArtUriString,
                contentDescription = null,
                shape = RectangleShape,
                modifier = Modifier.fillMaxSize()
            )
            // Scrim so the white controls and text stay legible on any art.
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
                    .padding(10.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = song.title,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontSize = 13.sp * fontScale,
                                fontWeight = FontWeight.Bold
                            ),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = cleanArtist,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 11.sp * fontScale
                            ),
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
                    HomeInlineTransport(
                        isPlaying = isPlaying,
                        onPlayPause = onPlayPause,
                        onPrevious = onPrevious,
                        onNext = onNext,
                        previousDesc = stringResource(R.string.previous_track),
                        nextDesc = stringResource(R.string.next_track),
                        contentColor = Color.White,
                        modifier = Modifier.fillMaxWidth()
                    )
                    HomeInlineSeekBar(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        onSeek = onSeek,
                        contentColor = Color.White,
                        trackColor = Color.White.copy(alpha = 0.35f),
                        modifier = Modifier.fillMaxWidth(),
                        isPlaying = isPlaying
                    )
                }
            }
        }
    }
}

/**
 * The 5-across / 3-item window: the playing item + its previous and next
 * neighbours, clamped to the list edges.
 */
private fun <T> homeInlineWindow(items: List<T>, playingIndex: Int): List<T> {
    if (items.size <= 3 || playingIndex < 0) return items.take(3)
    val start = (playingIndex - 1).coerceIn(0, items.size - 3)
    return items.subList(start, start + 3)
}

/** Previous / play-pause / next transport row for the inline player cards. */
@Composable
private fun HomeInlineTransport(
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    previousDesc: String,
    nextDesc: String,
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
                contentDescription = previousDesc,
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
                contentDescription = nextDesc,
                tint = contentColor,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

/** Compact seek bar with elapsed / total labels, for the inline player cards. */
@Composable
private fun HomeInlineSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    contentColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
    // Refinements (2026-12-01): wave-shaped like the full player's
    // seek bar — the same WavySliderExpressive, only smaller.
    isPlaying: Boolean = true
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
                onSeek((it * durationMs).toLong())
            },
            modifier = Modifier.fillMaxWidth(),
            activeTrackColor = contentColor,
            inactiveTrackColor = trackColor,
            thumbColor = contentColor,
            strokeWidth = 5.dp,
            thumbRadius = 8.dp,
            wavelength = 30.dp,
            isPlaying = isPlaying,
            semanticsLabel = stringResource(R.string.cd_playback_position)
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
 * Horizontal row of recently added videos with 16:9 thumbnails, optional watched-progress
 * strip, clean folder/resolution metadata (no raw MIME strings), and long-press actions.
 *
 * Home redesign (2026-12-01): 5 videos across the width; tapping one plays it inline
 * and the row becomes 3 — the playing video + its previous and next neighbours — with
 * the playing video centred, wider, its video area 20% taller than a side card, transport
 * + seek bar below it, swipe forward/back for next/previous, and a full-size button for
 * fullscreen. Sorted by date added, newest first.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecentlyAddedVideosRow(
    videos: List<VideoItem>,
    onVideoClick: (VideoItem) -> Unit,
    onOpenAllClick: () -> Unit,
    onVideoLongClick: ((VideoItem) -> Unit)? = null,
    progressMap: Map<String, VideoProgressEntry> = emptyMap(),
    title: String? = null,
    showProgressStrip: Boolean = true,
    // Round 22, item 5: inline playback inside one card at a time.
    inlinePlayingUri: String? = null,
    inlinePlayer: ExoPlayer? = null,
    inlineIsPlaying: Boolean = false,
    onInlinePlayPause: (VideoItem) -> Unit = {},
    // Home redesign (2026-12-01): inline transport + swipe + fullscreen.
    inlinePositionMs: Long = 0L,
    inlineDurationMs: Long = 0L,
    onInlineSeek: (Long) -> Unit = {},
    onInlineNext: (VideoItem) -> Unit = {},
    onInlinePrevious: (VideoItem) -> Unit = {},
    onOpenFullPlayer: (VideoItem) -> Unit = {},
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    if (videos.isEmpty()) return
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val recent = appearance.effectiveRecentVideoCards
    val cardScale = recent.scale
    val fontScale = recent.fontScale
    val cardCorners = recent.effectiveCorners
    val thumbCorners = cardCorners.insetBy(4)
    val unknownFolder = stringResource(R.string.video_folder_unknown)

    val playingIndex = videos.indexOfFirst { it.contentUriString == inlinePlayingUri }
    val isInlinePlaying = playingIndex >= 0

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = title ?: stringResource(R.string.home_recent_videos_title),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = RoundedSans
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(
                onClick = onOpenAllClick,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(R.string.home_see_all),
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val gap = recent.gap.dp
            val contentWidth = maxWidth - 32.dp
            // Refinements (2026-12-01): the 5-across / 3-item switch
            // animates instead of jump-cutting — crossfade + scale, and
            // AnimatedContent's size transform grows/shrinks the row.
            // Keyed only on the inline state (not the playing video) so
            // the live PlayerView is never recreated on track switches.
            AnimatedContent(
                targetState = isInlinePlaying,
                transitionSpec = {
                    (fadeIn(animationSpec = tween(250)) +
                        scaleIn(initialScale = 0.96f, animationSpec = tween(250))) togetherWith
                        (fadeOut(animationSpec = tween(200)) +
                            scaleOut(targetScale = 0.96f, animationSpec = tween(200)))
                },
                label = "homeVideoRowMode"
            ) { inline ->
                if (!inline) {
                // Match the music row's more generous three-card rhythm.
                val shown = videos.take(3)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    shown.forEach { video ->
                        val progressFraction = if (showProgressStrip) {
                            progressMap[video.contentUriString]?.fraction ?: 0f
                        } else {
                            0f
                        }
                        HomeRecentVideoCard(
                            video = video,
                            progressFraction = progressFraction,
                            unknownFolder = unknownFolder,
                            cardCorners = cardCorners,
                            thumbCorners = thumbCorners,
                            cardScale = cardScale,
                            fontScale = fontScale,
                            onClick = { onVideoClick(video) },
                            onLongClick = { onVideoLongClick?.invoke(video) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            } else {
                val window = homeInlineWindow(videos, playingIndex)
                val playing = videos[playingIndex]
                val sideW = (contentWidth - gap * 2) * (1f / 3.55f)
                val sideH = sideW * 9f / 16f + 52.dp * cardScale
                val videoH = sideH * 1.2f
                val density = LocalDensity.current
                val swipeThresholdPx = with(density) { 48.dp.toPx() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    window.forEach { video ->
                        if (video.contentUriString == playing.contentUriString) {
                            HomeInlineVideoPlayerCard(
                                video = video,
                                inlinePlayer = inlinePlayer,
                                inlineIsPlaying = inlineIsPlaying,
                                positionMs = inlinePositionMs,
                                durationMs = inlineDurationMs,
                                videoHeight = videoH,
                                onPlayPause = { onInlinePlayPause(video) },
                                onPrevious = { onInlinePrevious(video) },
                                onNext = { onInlineNext(video) },
                                onSeek = onInlineSeek,
                                onOpenFullPlayer = { onOpenFullPlayer(video) },
                                cardCorners = cardCorners,
                                thumbCorners = thumbCorners,
                                fontScale = fontScale,
                                modifier = Modifier
                                    .weight(1.55f)
                                    .pointerInput(video.contentUriString) {
                                        var totalX = 0f
                                        detectHorizontalDragGestures(
                                            onDragStart = { totalX = 0f },
                                            onDragEnd = {
                                                if (totalX < -swipeThresholdPx) {
                                                    onInlineNext(video)
                                                } else if (totalX > swipeThresholdPx) {
                                                    onInlinePrevious(video)
                                                }
                                            },
                                            onHorizontalDrag = { _, dragAmount ->
                                                totalX += dragAmount
                                            }
                                        )
                                    }
                            )
                        } else {
                            val progressFraction = if (showProgressStrip) {
                                progressMap[video.contentUriString]?.fraction ?: 0f
                            } else {
                                0f
                            }
                            HomeRecentVideoCard(
                                video = video,
                                progressFraction = progressFraction,
                                unknownFolder = unknownFolder,
                                cardCorners = cardCorners,
                                thumbCorners = thumbCorners,
                                cardScale = cardScale,
                                fontScale = fontScale,
                                onClick = { onVideoClick(video) },
                                onLongClick = { onVideoLongClick?.invoke(video) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(sideH)
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

/** Compact video card: 16:9 thumbnail + title + subtitle + duration badge. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeRecentVideoCard(
    video: VideoItem,
    progressFraction: Float,
    unknownFolder: String,
    cardCorners: CornerRadii,
    thumbCorners: CornerRadii,
    cardScale: Float,
    fontScale: Float,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val subtitle = remember(video.path, video.width, video.height, video.sizeBytes, unknownFolder) {
        HomeMediaFilter.cleanVideoSubtitle(video, unknownFolder)
    }
    Card(
        modifier = modifier
            .clip(cardCorners.toShape())
            .combinedClickable(
                onClick = onClick,
                onLongClick = { onLongClick?.invoke() }
            ),
        shape = cardCorners.toShape(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Column(modifier = Modifier.padding(7.dp)) {
            Box {
                VideoThumbnail(
                    video = video,
                    progressFraction = progressFraction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(thumbCorners.toShape())
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(5.dp)
                        .background(
                            Color.Black.copy(alpha = 0.72f),
                            RoundedCornerShape(6.dp)
                        )
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = formatDuration(video.durationMs),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp * fontScale,
                            fontWeight = FontWeight.Medium
                        ),
                        color = Color.White
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(32.dp * cardScale)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp * cardScale)
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            Text(
                text = video.displayTitle,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 12.5.sp * fontScale,
                    fontWeight = FontWeight.SemiBold
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 11.sp * fontScale
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** The playing video, centred: live video area + transport + seek bar below it. */
@Composable
private fun HomeInlineVideoPlayerCard(
    video: VideoItem,
    inlinePlayer: ExoPlayer?,
    inlineIsPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    videoHeight: Dp,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenFullPlayer: () -> Unit,
    cardCorners: CornerRadii,
    thumbCorners: CornerRadii,
    fontScale: Float,
    modifier: Modifier = Modifier
) {
    // Refinements (2026-12-01): fade + grow in when the playing video
    // changes. Same composition slot, so the live PlayerView is never
    // recreated — only its alpha/scale animate.
    val switchAnim = remember { Animatable(0f) }
    LaunchedEffect(video.contentUriString) {
        switchAnim.snapTo(0f)
        switchAnim.animateTo(1f, tween(250))
    }
    Card(
        modifier = modifier.graphicsLayer {
            alpha = switchAnim.value
            val scale = 0.97f + 0.03f * switchAnim.value
            scaleX = scale
            scaleY = scale
        },
        shape = cardCorners.toShape(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Column(modifier = Modifier.padding(7.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(videoHeight)
                    .clip(thumbCorners.toShape())
                    .background(Color.Black)
            ) {
                if (inlinePlayer != null) {
                    AndroidView(
                        factory = { context ->
                            PlayerView(context).apply {
                                player = inlinePlayer
                                useController = false
                            }
                        },
                        update = { view -> view.player = inlinePlayer },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    VideoThumbnail(
                        video = video,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { onPlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (inlineIsPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (inlineIsPlaying) R.string.cd_pause else R.string.cd_play
                        ),
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = video.displayTitle,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 12.5.sp * fontScale,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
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
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            HomeInlineTransport(
                isPlaying = inlineIsPlaying,
                onPlayPause = onPlayPause,
                onPrevious = onPrevious,
                onNext = onNext,
                previousDesc = stringResource(R.string.video_previous_video),
                nextDesc = stringResource(R.string.video_next_video),
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            HomeInlineSeekBar(
                positionMs = positionMs,
                durationMs = if (durationMs > 0) durationMs else video.durationMs,
                onSeek = onSeek,
                contentColor = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f),
                modifier = Modifier.fillMaxWidth(),
                isPlaying = inlineIsPlaying
            )
        }
    }
}
