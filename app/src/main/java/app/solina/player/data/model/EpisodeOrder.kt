package app.solina.player.data.model

internal object EpisodeOrder {
    private val pattern = Regex("""(?i)(?:^|[\s._-])(?:s(\d{1,3})[ ._-]*e|([0-9]{1,3})x|ep?\.?\s*|قسمت\s*)(\d{1,4})(?!\d)""")
    fun key(name: String): Pair<String, Int>? {
        val normalized = name.lowercase().map { it.digitToIntOrNull()?.digitToChar() ?: it }.joinToString("")
        val found = pattern.find(normalized) ?: return null
        val season = found.groupValues[1].toIntOrNull() ?: found.groupValues[2].toIntOrNull() ?: 1
        val title = normalized.take(found.range.first).replace('.', ' ').replace('_', ' ').trim()
        return title to (season * 10000 + found.groupValues[3].toInt())
    }
    fun sorted(items: List<VideoItem>): List<VideoItem> {
        val groups = items.mapIndexedNotNull { index, item ->
            key(item.displayTitle)?.let { Triple(index, it.first, it.second) }
        }.groupBy { it.second }
        if (groups.isEmpty()) return items
        val result = items.toMutableList()
        for (slots in groups.values) {
            val ordered = slots.sortedBy { it.third }
            slots.forEachIndexed { index, slot -> result[slot.first] = items[ordered[index].first] }
        }
        return result
    }
}
