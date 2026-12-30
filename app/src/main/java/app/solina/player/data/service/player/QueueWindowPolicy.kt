package app.solina.player.data.service.player

import app.solina.player.data.rust.CoreEngines

/**
 * Arithmetic behind the crossfade queue window.
 *
 * [DualPlayerEngine] prepares the incoming crossfade player with only a slice of the queue
 * so preparing a transition stays cheap on very large queues. That slice becomes the master
 * timeline once the players swap, and the master timeline *is* the app's queue — the
 * MediaSession, the queue sheet, absolute-index queue edits and the snapshot persisted for
 * process death all read it. It therefore has to be spliced back to the full queue right
 * after the swap, or the queue silently shrinks to the window and the truncation is saved.
 *
 * The index maths lives in the Rust queue engine (`queue.rs`, op 38) and
 * is unit tested there and through this wrapper without an ExoPlayer.
 *
 * Failure semantics: if the native core is unavailable, [windowBounds]
 * returns the whole queue (the auxiliary player just prepares more) and
 * [restorePlan] returns null, the existing don't-splice path.
 */
internal object QueueWindowPolicy {

    /** Largest timeline handed to the auxiliary player while preparing a crossfade. */
    const val MAX_AUXILIARY_TIMELINE_ITEMS = 200

    /**
     * Half-open `[start, end)` slice of a [count]-item queue to prepare around
     * [targetIndex]. Returns the whole queue when it already fits in [maxItems].
     */
    fun windowBounds(
        targetIndex: Int,
        count: Int,
        maxItems: Int = MAX_AUXILIARY_TIMELINE_ITEMS
    ): Pair<Int, Int> =
        CoreEngines.queueWindowBounds(targetIndex, count, maxItems) ?: (0 to count)

    /** Ranges of the full queue missing from a windowed timeline, in splice order. */
    data class RestorePlan(
        /** Items after the window; appended first so the append indices stay valid. */
        val tail: IntRange?,
        /** Items before the window; prepended second, shifting the current index. */
        val head: IntRange?
    ) {
        val isNoOp: Boolean get() = tail == null && head == null
    }

    /**
     * Work needed to turn a window of [windowLength] items starting at [windowStart] back
     * into the full [queueSize]-item queue, or `null` when the window is not a valid slice
     * of that queue (the queue was edited while the window was in place, so the offsets can
     * no longer be trusted and splicing would duplicate or drop tracks).
     */
    fun restorePlan(windowStart: Int, windowLength: Int, queueSize: Int): RestorePlan? =
        CoreEngines.queueRestorePlan(windowStart, windowLength, queueSize)
            ?.let { RestorePlan(tail = it.tail, head = it.head) }
}
