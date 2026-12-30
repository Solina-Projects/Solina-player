package app.solina.player.utils

import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines
import kotlinx.coroutines.yield
import kotlin.random.Random

/**
 * Anchored queue shuffle and neighbour artwork selection. The logic
 * lives in the Rust queue engine (`queue.rs`, op 38); this object only
 * marshals songs to indices/URIs and back.
 *
 * Failure semantics: if the native core is unavailable the shuffle is
 * the identity order (the queue plays unshuffled rather than not at
 * all) and neighbour artwork is empty (palette preload just misses).
 * There is no Kotlin duplicate of the shuffle.
 */
object QueueUtils {

    /**
     * Queue size from which the suspending shuffle yields once before
     * the native call, so sibling coroutines get a turn. The native
     * Fisher-Yates itself is a single O(n) pass fast enough at any real
     * queue size that the old periodic yielding inside the loop is not
     * needed.
     */
    private const val SHUFFLE_YIELD_BATCH = 512

    /**
     * Shuffles [currentQueue] around [anchorIndex]: with [startAtZero]
     * the anchor song leads, otherwise it stays at its own position and
     * the rest shuffle around it. [seed] feeds `kotlin.random.Random`
     * (XorWow) in the Rust engine, so a fixed seed reproduces the old
     * Kotlin permutation exactly; production draws a fresh seed from
     * [Random.Default], as the old code drew from it directly.
     */
    suspend fun buildAnchoredShuffleQueueSuspending(
        currentQueue: List<Song>,
        anchorIndex: Int,
        startAtZero: Boolean = false,
        seed: Long = Random.Default.nextLong()
    ): List<Song> {
        if (currentQueue.size <= 1) return currentQueue.toList()
        if (currentQueue.size >= SHUFFLE_YIELD_BATCH) yield()
        val order = CoreEngines.shufflePermutation(
            size = currentQueue.size,
            anchorIndex = anchorIndex,
            startAtZero = startAtZero,
            seed = seed
        ) ?: return currentQueue.toList()
        return List(order.size) { idx -> currentQueue[order[idx]] }
    }

    /**
     * Album art URIs of the songs within [radius] of [index] in [queue], without the song at
     * [index] itself. Positions outside the queue and songs without artwork are skipped, and
     * neighbours that share an album only appear once.
     */
    fun neighborArtworkUris(queue: List<Song>, index: Int, radius: Int = 1): List<String> {
        // Only the window around the index crosses to Rust, to bound the
        // payload on large queues; every selection decision (index in
        // range, radius, centre exclusion, blank, distinct) is Rust's.
        val low = (index.toLong() - radius.toLong()).coerceIn(0L, queue.size.toLong()).toInt()
        val highExclusive =
            (index.toLong() + radius.toLong() + 1L).coerceIn(0L, queue.size.toLong()).toInt()
        val window = if (low < highExclusive) {
            queue.subList(low, highExclusive).map { it.albumArtUriString }
        } else {
            emptyList()
        }
        return CoreEngines.neighborArtworkUris(
            queueSize = queue.size,
            index = index,
            radius = radius,
            windowStart = low,
            window = window
        ) ?: emptyList()
    }
}
