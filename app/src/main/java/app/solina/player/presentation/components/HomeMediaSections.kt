package app.solina.player.presentation.components

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.VideoProgressEntry
import app.solina.player.presentation.utils.HomeMediaFilter
import app.solina.player.presentation.viewmodel.AppearanceViewModel
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.utils.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val budgetKb = (Runtime.getRuntime().maxMemory() / 1024 / 24).coerceIn(2048L, 16384L).toInt()
    private val cache = object : LruCache<String, Bitmap>(budgetKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun trim(critical: Boolean) {
        cache.trimToSize(if (critical) 0 else budgetKb / 4)
    }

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
private val thumbnailLocks = Array(32) { Mutex() }

/** A video frame thumbnail loaded from MediaStore (cached via [VideoThumbnailCache]), with an optional watched-progress strip. */
@Composable
fun VideoThumbnail(
    video: VideoItem,
    modifier: Modifier = Modifier,
    progressFraction: Float = 0f
) {
    val context = LocalContext.current
    val uri = video.contentUriString
    val cacheKey = remember(uri, video.dateModifiedSec, video.sizeBytes) {
        "$uri#${video.dateModifiedSec}:${video.sizeBytes}"
    }
    val bitmap = androidx.compose.runtime.key(cacheKey) {
        val cached = remember { VideoThumbnailCache.get(cacheKey) }
        produceState<Bitmap?>(cached) {
            if (cached != null) return@produceState
            value = withContext(Dispatchers.IO) {
                val lock = thumbnailLocks[cacheKey.hashCode() and 31]
                lock.withLock {
                    VideoThumbnailCache.get(cacheKey) ?: thumbnailDecodeLimiter.withPermit {
                        decodeThumbnail(context, video)?.also { VideoThumbnailCache.put(cacheKey, it) }
                    }
                }
            }
        }.value
    }

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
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
 * Recently added music as a fixed 4-across row (Home monitor redesign,
 * 2026-12-02): four cards across the screen width, no scrolling. Tapping a
 * card plays it; the playing card shows a moving equalizer + play/pause
 * overlay ON the artwork, without any size change — playback details live
 * in the monitor panel above.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecentlyAddedMusicRow(
    songs: List<Song>,
    onSongClick: (Song) -> Unit,
    onOpenAllClick: () -> Unit,
    onSongLongClick: ((Song) -> Unit)? = null,
    onPlayAllClick: (() -> Unit)? = null,
    currentSongId: String? = null,
    isPlaying: Boolean = false,
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    if (songs.isEmpty()) return
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val recent = appearance.effectiveRecentMusicCards
    val fontScale = recent.fontScale
    val cardCorners = recent.effectiveCorners
    val thumbCorners = cardCorners.insetBy(4)
    val unknownArtist = stringResource(R.string.home_unknown_artist)
    val shownSongs = remember(songs) { songs.take(4) }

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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            shownSongs.forEach { song ->
                val cleanArtist = remember(song.displayArtist, unknownArtist) {
                    HomeMediaFilter.cleanArtistDisplay(song.displayArtist, unknownArtist)
                }
                val isCurrent = song.id == currentSongId
                Card(
                    modifier = Modifier
                        .weight(1f)
                        .clip(cardCorners.toShape())
                        .combinedClickable(
                            onClick = { onSongClick(song) },
                            onLongClick = { onSongLongClick?.invoke(song) }
                        ),
                    shape = cardCorners.toShape(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    ),
                    elevation = CardDefaults.cardElevation(0.dp)
                ) {
                    Column(modifier = Modifier.padding(7.dp)) {
                        Box {
                            SongArtworkTile(
                                songId = song.id,
                                albumArtUrl = song.albumArtUriString,
                                contentDescription = null,
                                shape = thumbCorners.toShape(),
                                iconSize = 30.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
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
                                    text = formatDuration(song.duration),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp * fontScale,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    color = Color.White
                                )
                            }
                            // Playing overlay: scrim + moving EQ + play/pause,
                            // drawn on top — the card never changes size.
                            if (isCurrent) {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(Color.Black.copy(alpha = 0.45f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        EqBars(
                                            isPlaying = isPlaying,
                                            color = Color.White,
                                            modifier = Modifier.size(width = 24.dp, height = 20.dp)
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(36.dp)
                                                .clip(CircleShape)
                                                .background(Color.White),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (isPlaying) {
                                                    Icons.Rounded.Pause
                                                } else {
                                                    Icons.Rounded.PlayArrow
                                                },
                                                contentDescription = null,
                                                tint = Color.Black,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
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
        }
    }
}

/**
 * Recently added videos as a fixed 4-across row (Home monitor redesign,
 * 2026-12-02): four cards across the screen width, no scrolling. Tapping a
 * card plays the video IN the monitor panel above; the card itself only
 * shows a play/pause overlay, without any size change.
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
    // The video playing in the monitor panel (Home redesign): the card only
    // shows a play/pause overlay — the video itself lives in the monitor.
    inlinePlayingUri: String? = null,
    inlineIsPlaying: Boolean = false,
    modifier: Modifier = Modifier,
    appearanceViewModel: AppearanceViewModel = hiltViewModel()
) {
    if (videos.isEmpty()) return
    val appearance by appearanceViewModel.appearance.collectAsStateWithLifecycle()
    val recent = appearance.effectiveRecentVideoCards
    val fontScale = recent.fontScale
    val cardCorners = recent.effectiveCorners
    val thumbCorners = cardCorners.insetBy(4)
    val unknownFolder = stringResource(R.string.video_folder_unknown)
    val shownVideos = remember(videos) { videos.take(4) }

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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            shownVideos.forEach { video ->
                val progressFraction = if (showProgressStrip) {
                    progressMap[video.contentUriString]?.fraction ?: 0f
                } else 0f
                val subtitle = remember(video.path, video.width, video.height, video.sizeBytes, unknownFolder) {
                    HomeMediaFilter.cleanVideoSubtitle(video, unknownFolder)
                }
                val isInline = inlinePlayingUri == video.contentUriString
                Card(
                    modifier = Modifier
                        .weight(1f)
                        .clip(cardCorners.toShape())
                        .combinedClickable(
                            onClick = { onVideoClick(video) },
                            onLongClick = { onVideoLongClick?.invoke(video) }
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
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isInline && inlineIsPlaying) {
                                        Icons.Rounded.Pause
                                    } else {
                                        Icons.Rounded.PlayArrow
                                    },
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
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
        }
    }
}


private fun decodeThumbnail(context: android.content.Context, video: VideoItem): Bitmap? {
    val key = video.contentUriString
    return runCatching {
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
