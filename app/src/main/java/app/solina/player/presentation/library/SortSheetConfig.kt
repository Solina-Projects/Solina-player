package app.solina.player.presentation.library

/**
 * User-managed layout of one sort sheet: which methods are shown, and in what order.
 *
 * Entries are method keys (one per sort method, direction is separate). Invariant:
 * every enabled entry comes before every disabled entry, so the sheet's normal mode is
 * the enabled prefix and edit mode shows the two sections in stored order. Toggling a
 * method moves it to the end of its new section; moving swaps within a section only.
 * At least one method always stays enabled.
 */
data class SortSheetEntry(
    val methodKey: String,
    val enabled: Boolean
)

object SortSheetConfig {

    /**
     * Merges a stored config with the methods a sheet currently offers.
     *
     * Unknown or duplicated stored keys are dropped. Methods missing from the stored
     * config (newly added sorts, or first run with no stored config) are appended in
     * offered order: enabled ones at the end of the enabled section, ones in
     * [defaultDisabledMethodKeys] into the disabled section.
     */
    fun resolve(
        methodKeys: List<String>,
        defaultDisabledMethodKeys: Set<String> = emptySet(),
        stored: String?
    ): List<SortSheetEntry> {
        val offered = methodKeys.distinct()
        val offeredSet = offered.toSet()
        val entries = mutableListOf<SortSheetEntry>()
        val seen = mutableSetOf<String>()
        stored.orEmpty().split(',').forEach { part ->
            val key = part.substringBefore('=').trim()
            if (key.isEmpty() || key !in offeredSet || !seen.add(key)) return@forEach
            entries.add(SortSheetEntry(key, enabled = part.substringAfter('=', "1").trim() != "0"))
        }
        // Keep the enabled-first invariant even for hand-edited stored values.
        val normalized = entries.filter { it.enabled } + entries.filter { !it.enabled }
        val result = normalized.toMutableList()
        offered.filter { it !in seen }.forEach { key ->
            val entry = SortSheetEntry(key, enabled = key !in defaultDisabledMethodKeys)
            if (entry.enabled) {
                val lastEnabled = result.indexOfLast { it.enabled }
                result.add(lastEnabled + 1, entry)
            } else {
                result.add(entry)
            }
        }
        if (result.none { it.enabled } && result.isNotEmpty()) {
            result[0] = result[0].copy(enabled = true)
        }
        return result
    }

    fun encode(entries: List<SortSheetEntry>): String =
        entries.joinToString(",") { "${it.methodKey}=${if (it.enabled) 1 else 0}" }

    /** Enables/disables [methodKey]; disabling the last enabled method is a no-op. */
    fun toggle(entries: List<SortSheetEntry>, methodKey: String): List<SortSheetEntry> {
        val entry = entries.firstOrNull { it.methodKey == methodKey } ?: return entries
        if (entry.enabled && entries.count { it.enabled } <= 1) return entries
        val rest = entries.filter { it.methodKey != methodKey }
        val moved = entry.copy(enabled = !entry.enabled)
        return if (moved.enabled) {
            val lastEnabled = rest.indexOfLast { it.enabled }
            rest.toMutableList().apply { add(lastEnabled + 1, moved) }
        } else {
            rest + moved
        }
    }

    /** Moves [methodKey] one step ([delta] -1/+1) within its own section. */
    fun move(entries: List<SortSheetEntry>, methodKey: String, delta: Int): List<SortSheetEntry> {
        val index = entries.indexOfFirst { it.methodKey == methodKey }
        if (index < 0) return entries
        val target = index + delta
        if (target !in entries.indices) return entries
        if (entries[target].enabled != entries[index].enabled) return entries
        return entries.toMutableList().apply {
            val moved = removeAt(index)
            add(target, moved)
        }
    }
}
