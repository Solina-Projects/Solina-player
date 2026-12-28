package app.solina.player.presentation.utils

import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.parentFolderPath

/**
 * The video list under the Home Continue Watching monitor
 * (hero-card round, 2026-12-28).
 *
 * Ordering rule Nasser asked for: videos are listed by the date/time they
 * were added (downloaded), newest first. When there is a recently played
 * video, the list is that video's same-folder videos in that order, so
 * the recent video sits in the list exactly where its added date puts it
 * among its folder mates — highlighted as the current one. Without a
 * recent video (or a usable folder), the list falls back to the
 * latest-added videos overall.
 */
data class HomeVideoList(
    /** Full ordered list; also the monitor's next/previous queue. */
    val queue: List<VideoItem>,
    /** The window actually shown on Home (contains the current video). */
    val visible: List<VideoItem>,
    /** Index of the current/recent video inside [visible], or -1. */
    val currentVisibleIndex: Int,
    /** Folder the list came from, or null for the overall fallback. */
    val folderPath: String?
)

/** Newest-added first; ties broken by modified date, then title. */
fun sortVideosByDateAddedDesc(videos: List<VideoItem>): List<VideoItem> =
    videos.sortedWith(
        compareByDescending<VideoItem> { it.dateAddedSec }
            .thenByDescending { it.dateModifiedSec }
            .thenBy { it.displayTitle.lowercase() }
    )

fun homeVideoList(
    allVideos: List<VideoItem>,
    currentUri: String?,
    windowSize: Int = 7
): HomeVideoList {
    val sorted = sortVideosByDateAddedDesc(allVideos)
    val current = currentUri?.let { uri -> sorted.firstOrNull { it.contentUriString == uri } }
    val folder = current?.parentFolderPath()?.takeIf { it.isNotBlank() }
    val sameFolder = folder?.let { path -> sorted.filter { it.parentFolderPath() == path } }
    // A one-video folder gives no list context; fall back to latest overall.
    val useFolder = sameFolder != null && sameFolder.size >= 2
    val queue = if (useFolder) sameFolder else sorted
    val currentIndex = current?.let { video ->
        queue.indexOfFirst { it.contentUriString == video.contentUriString }
    } ?: -1
    val size = windowSize.coerceAtLeast(1)
    val start = when {
        queue.size <= size -> 0
        currentIndex < 0 -> 0
        else -> (currentIndex - size / 2).coerceIn(0, queue.size - size)
    }
    val visible = queue.drop(start).take(size)
    return HomeVideoList(
        queue = queue,
        visible = visible,
        currentVisibleIndex = if (currentIndex < 0) -1 else currentIndex - start,
        folderPath = if (useFolder) folder else null
    )
}
