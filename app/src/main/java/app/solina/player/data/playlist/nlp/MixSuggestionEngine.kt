package app.solina.player.data.playlist.nlp

import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines
import java.util.Calendar

/** A time of day or occasion. Each label names a mood the offline engine understands.
 *  Ordinal order is part of the Rust protocol; do not reorder. */
enum class MixMoment { MORNING, STUDY, WORKOUT, FEEL_GOOD, CHILL_EVENING, LATE_NIGHT, PARTY }

/** One composer pill. The UI renders it; tapping one fills the request with its text. */
sealed interface MixSuggestion {
    /** Stable across recompositions and days; unique within one set of suggestions. */
    val key: String

    /** Something the user asked for before (and got results). */
    data class Recent(val text: String) : MixSuggestion {
        override val key: String by lazy { "recent:" + NlpText.normalize(text) }
    }

    /** An artist with enough songs to fill a mix; [rediscover] marks one not played in a while. */
    data class Artist(val name: String, val rediscover: Boolean = false) : MixSuggestion {
        override val key: String by lazy { "artist:" + NlpText.normalize(name) }
    }

    data class Genre(val name: String) : MixSuggestion {
        override val key: String by lazy { "genre:" + NlpText.normalize(name) }
    }

    /** A genre from one decade, e.g. 90s rock; [decade] is its first year. */
    data class DecadeGenre(val decade: Int, val genre: String) : MixSuggestion {
        override val key: String by lazy { "decade:$decade:" + NlpText.normalize(genre) }
    }

    data class Moment(val moment: MixMoment) : MixSuggestion {
        override val key get() = "moment:" + moment.name
    }
}

/** Per-song listening history, as DailyMixManager records it. */
data class MixSuggestionPlays(val playCount: Int, val lastPlayedMs: Long)

/**
 * Suggestions for the Smart Mix composer, built from the user's own library and habits instead
 * of a fixed list (which offered artists the library didn't have, and moods the engine didn't
 * know). Candidates are ranked by theme:
 *
 * 1. **You**: recent requests, then the most played artists.
 * 2. **Library**: the largest genres, and a genre's strongest decade.
 * 3. **Now**: moments for the time of day, and an artist to rediscover.
 *
 * No two pills may read the same (a recent "Workout" hides the Workout moment, an artist named
 * like a genre hides the genre), judged by [textOf] in [suggest]. Every suggestion must produce
 * a mix: candidates [canMix] rejects are dropped and replaced by the next best one. The
 * survivors fill [ROWS] rows in order, as evenly as possible. Picks rotate daily (seeded by
 * the date) among the strongest candidates.
 *
 * Candidate generation runs in Rust (`mix.rs`) as one batched op. [suggest] keeps only the
 * small selection loop so arbitrary [canMix]/[textOf] predicates still work; production uses
 * the single suggest-with-probes op instead (see NlpPlaylistGenerator), where the probes and
 * localized-text duplicate checks run inside Rust — never per-candidate JNI.
 */
object MixSuggestionEngine {
    const val ROWS = 3
    const val MAX_PER_ROW = 4

    /**
     * [textOf] is what a pill shows (and fills in), used to keep duplicates out; the UI passes the
     * localized text. [canMix] is called lazily, only for candidates that could still make the cut.
     * On native failure the result is empty rows.
     */
    fun suggest(
        songs: List<Song>,
        plays: Map<String, MixSuggestionPlays>,
        recentRequests: List<String>,
        nowMs: Long,
        calendar: Calendar = Calendar.getInstance().apply { timeInMillis = nowMs },
        canMix: (MixSuggestion) -> Boolean = { true },
        textOf: (MixSuggestion) -> String = ::defaultText,
    ): List<List<MixSuggestion>> {
        val (primary, spare) = CoreEngines.mixSuggestCandidates(
            songs = songs,
            plays = plays,
            recentRequests = recentRequests,
            nowMs = nowMs,
            year = calendar.get(Calendar.YEAR),
            dayOfYear = calendar.get(Calendar.DAY_OF_YEAR),
            hour = calendar.get(Calendar.HOUR_OF_DAY),
            dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK),
        ) ?: return emptyList()

        val chosen = LinkedHashMap<String, MixSuggestion>()
        val rejected = HashSet<String>()
        val shown = HashSet<String>()
        fun tryAdd(candidate: MixSuggestion) {
            if (chosen.size >= ROWS * MAX_PER_ROW || candidate.key in chosen || candidate.key in rejected) return
            val text = NlpText.normalize(textOf(candidate))
            if (text in shown) return
            if (canMix(candidate)) { chosen[candidate.key] = candidate; shown += text } else rejected += candidate.key
        }
        primary.forEach(::tryAdd)
        spare.forEach(::tryAdd)
        return distribute(chosen.values.toList())
    }

    private fun defaultText(suggestion: MixSuggestion): String = when (suggestion) {
        is MixSuggestion.Recent -> suggestion.text
        is MixSuggestion.Artist -> suggestion.name
        is MixSuggestion.Genre -> suggestion.name
        is MixSuggestion.DecadeGenre -> "${suggestion.decade} ${suggestion.genre}"
        is MixSuggestion.Moment -> suggestion.moment.name
    }

    /** Splits [items], in order, over up to [ROWS] rows whose sizes differ by at most one. */
    internal fun <T> distribute(items: List<T>): List<List<T>> {
        val sizes = CoreEngines.mixDistributeSizes(items.size) ?: return emptyList()
        var start = 0
        return sizes.map { size ->
            items.subList(start, start + size).also { start += size }
        }
    }

    /** Moments that fit the hour (and the weekend), most fitting first. */
    fun momentsFor(calendar: Calendar): List<MixMoment> =
        CoreEngines.mixMoments(
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.DAY_OF_WEEK),
        ).orEmpty()
}
