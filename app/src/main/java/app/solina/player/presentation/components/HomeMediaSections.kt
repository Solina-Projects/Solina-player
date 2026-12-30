package app.solina.player.presentation.components

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solina.player.data.model.Song
import app.solina.player.data.model.VideoItem
import app.solina.player.utils.EpisodeBadgeParser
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
    progressFraction: Float = 0f,
    // Episode badge (S01 E08) parsed confidently from the title; off by
    // default so monitors/mini-bars stay clean, on in list rows.
    showEpisodeBadge: Boolean = false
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
        if (showEpisodeBadge) {
            val badge = remember(video.displayTitle) {
                EpisodeBadgeParser.badgeText(video.displayTitle)
            }
            if (badge != null) {
                // Badge text is always LTR Western digits, even in RTL.
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides LayoutDirection.Ltr
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 4.dp, bottom = if (progressFraction > 0.01f) 7.dp else 4.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
                            )
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = badge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 9.5.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
            }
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

/**
 * The cached/decoded thumbnail bitmap for [video], for artwork colour
 * extraction. Returns null when no frame can be decoded.
 */
suspend fun loadVideoThumbnailBitmap(
    context: android.content.Context,
    video: VideoItem
): Bitmap? {
    val cacheKey = "${video.contentUriString}#${video.dateModifiedSec}:${video.sizeBytes}"
    VideoThumbnailCache.get(cacheKey)?.let { return it }
    return withContext(Dispatchers.IO) {
        val lock = thumbnailLocks[cacheKey.hashCode() and 31]
        lock.withLock {
            VideoThumbnailCache.get(cacheKey)
                ?: thumbnailDecodeLimiter.withPermit {
                    decodeThumbnail(context, video)?.also {
                        VideoThumbnailCache.put(cacheKey, it)
                    }
                }
        }
    }
}
