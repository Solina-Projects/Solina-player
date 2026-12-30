package app.solina.player.presentation.viewmodel

import app.solina.player.data.rust.CoreEngines

/**
 * Hands the playlist tags of the queue entries a rebuild replaces back out, one per entry.
 *
 * A song can sit in the queue more than once with different tags, for example once from the
 * playlist and once added by hand through Play next. Looking tags up by song id alone would give
 * the hand-added copy the playlist's tag. The pool keeps one tag per tagged entry instead, so a
 * song never comes back with more tagged copies than it had, and a song the player did not hold
 * gets no tag.
 *
 * The pool knows how many copies of a song carry each tag, not where each copy belongs. That is
 * enough for a shuffle, which places the copies at random anyway. A rebuild into an order that
 * knows its entries' own tags, such as the original order turning shuffle off goes back to,
 * uses those by position instead. Tags are handed out before untagged copies, so when a rebuild
 * keeps fewer copies of a song than the player held, the copy that stays keeps the tag.
 *
 * The hand-out lives in the Rust queue engine (`queue.rs`, op 38) as one
 * batch call. Failure semantics: if the native core is unavailable every
 * rebuilt entry is untagged — playback is unaffected, only playlist
 * transitions stay off for that rebuild.
 */
internal object PlaylistTagPool {

    /**
     * The tag for each rebuilt entry of [requests] (media ids in rebuild
     * order), drawn from [entries] (each queue entry's media id and
     * playlist tag in player order, null for no tag). [consume] sets
     * aside the tag of an entry the rebuild keeps as it is, and
     * [skipIndex] is that kept entry's rebuilt position, which receives
     * no hand-out (-1 when nothing is kept).
     */
    fun assign(
        entries: List<Pair<String, String?>>,
        consume: Pair<String, String?>?,
        requests: List<String>,
        skipIndex: Int = -1
    ): List<String?> =
        CoreEngines.assignPlaylistTags(entries, consume, requests, skipIndex)
            ?: List(requests.size) { null }
}
