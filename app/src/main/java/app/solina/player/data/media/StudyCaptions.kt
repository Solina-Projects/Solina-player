package app.solina.player.data.media

internal data class StudyCue(val start: Long, val end: Long, val text: String)

internal object StudyCaptions {
    private val clock = Regex("""(?:(\d{1,2}):)?([0-5]\d):([0-5]\d)[.,](\d{3})""")
    private val tag = Regex("""<[^>\n]{1,120}>""")
    private fun time(raw: String): Long? {
        val parts = clock.matchEntire(raw)?.groupValues ?: return null
        return (((parts[1].toLongOrNull() ?: 0L) * 60 + parts[2].toLong()) * 60 +
            parts[3].toLong()) * 1000 + parts[4].toLong()
    }
    fun read(input: java.io.InputStream): List<StudyCue> {
        val buffer = ByteArray(3 * 1024 * 1024 + 1)
        var n = 0
        while (n < buffer.size) {
            val count = input.read(buffer, n, buffer.size - n)
            if (count <= 0) break
            n += count
        }
        require(n < buffer.size)
        return parse(VideoSubtitleNormalizer.decode(buffer.copyOf(n)).text)
    }
    fun parse(text: String): List<StudyCue> = buildList {
        val lines = text.lineSequence().iterator()
        while (lines.hasNext() && size < 30000) {
            val line = lines.next().trim()
            if ("-->" !in line) continue
            val start = time(line.substringBefore("-->").trim()) ?: continue
            val end = time(line.substringAfter("-->").trim().substringBefore(' ')) ?: continue
            val words = StringBuilder()
            while (lines.hasNext()) {
                val word = lines.next().trim()
                if (word.isEmpty()) break
                if (words.length < 500) words.appendLine(word.take(500))
            }
            val label = words.toString().replace(tag, "").trim()
            if (end > start && label.isNotEmpty()) add(StudyCue(start, end, label))
        }
    }.sortedBy { it.start }

    fun at(cues: List<StudyCue>, ms: Long): StudyCue? {
        val result = cues.binarySearchBy(ms) { it.start }
        val cue = cues.getOrNull(if (result >= 0) result else -result - 2)
        return cue?.takeIf { ms < it.end }
    }
}
