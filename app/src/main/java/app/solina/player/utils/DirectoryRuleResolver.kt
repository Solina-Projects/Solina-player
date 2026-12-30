package app.solina.player.utils

import app.solina.player.data.rust.CoreEngines
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves directory allow/deny rules using the nearest ancestor match strategy.
 * A more specific rule (longer path) always overrides a parent rule. Allowed rules
 * take precedence over blocked rules at the same depth to enable explicit overrides
 * inside excluded trees.
 *
 * The matching lives in the Rust scan engine (`scan.rs`, op 39) as one
 * batch classification; [isBlockedBatch] is the one-call form for list
 * callers, and [isBlocked] memoizes per path so streaming cursor loops
 * over many songs in the same folders do not re-cross JNI per row.
 *
 * Failure semantics: if the native core is unavailable the rules are
 * treated as absent — nothing is blocked and the scan proceeds (logged
 * once per resolver). Blocking everything instead would empty the
 * library scan; scanning an excluded folder only re-adds songs the user
 * can exclude again.
 */
class DirectoryRuleResolver(
    private val allowed: Set<String>,
    private val blocked: Set<String>
) {
    private val cache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var failureLogged = false

    fun isBlocked(path: String): Boolean {
        if (allowed.isEmpty() && blocked.isEmpty()) return false
        cache[path]?.let { return it }
        val verdict = classify(listOf(path))?.first() ?: run {
            logFailureOnce()
            return false
        }
        if (cache.size > MAX_CACHED_PATHS) cache.clear()
        cache[path] = verdict
        return verdict
    }

    /** Batch form of [isBlocked], one native call for the whole list. */
    fun isBlockedBatch(paths: List<String>): List<Boolean> {
        if (paths.isEmpty()) return emptyList()
        if (allowed.isEmpty() && blocked.isEmpty()) return List(paths.size) { false }
        return classify(paths) ?: run {
            logFailureOnce()
            List(paths.size) { false }
        }
    }

    private fun classify(paths: List<String>): List<Boolean>? =
        CoreEngines.classifyBlocked(allowed, blocked, paths)

    private fun logFailureOnce() {
        if (!failureLogged) {
            failureLogged = true
            Timber.tag("DirectoryRuleResolver")
                .w("Rust core unavailable; directory rules ignored, scan proceeds unfiltered")
        }
    }

    private companion object {
        const val MAX_CACHED_PATHS = 8_192
    }
}
