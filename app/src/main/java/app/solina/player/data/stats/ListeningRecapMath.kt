package app.solina.player.data.stats

import app.solina.player.data.rust.CoreEngines
import app.solina.player.data.stats.PlaybackStatsRepository.PlaybackSpan
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import timber.log.Timber

/** The part of a calendar year a recap covers. */
internal data class RecapBounds(
    val startMillis: Long,
    /** Inclusive: the last millisecond of the year, or now while the year is still running. */
    val endMillis: Long,
    val isYearComplete: Boolean,
    /** Calendar days from January 1 to [endMillis], both included. */
    val daysInRange: Int
)

/** Release decade most of the tagged listening came from. */
internal data class DecadeShare(
    /** Start year of the decade, e.g. 1990. */
    val decade: Int,
    /** Share of all listening, tagged or not, from 0 to 1. */
    val share: Float
)

/** Years a recap can be built for; outside them epoch arithmetic is meaningless or overflows. */
internal val RecapYearRange = 1970..9999

/**
 * Bounds of [year] in [zoneId] as of [nowMillis]: January 1 up to the end of the year, or up to
 * now while the year is still running. Null for a year that has not started yet.
 *
 * Timezone-shaped, so this stays in Kotlin; the aggregation over these bounds runs in Rust.
 */
internal fun recapYearBounds(year: Int, zoneId: ZoneId, nowMillis: Long): RecapBounds? {
    if (year !in RecapYearRange) return null
    val firstDay = LocalDate.of(year, 1, 1)
    val start = firstDay.atStartOfDay(zoneId).toInstant().toEpochMilli()
    if (start > nowMillis) return null
    val nextYearStart = firstDay.plusYears(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
    val isYearComplete = nowMillis >= nextYearStart
    val end = if (isYearComplete) nextYearStart - 1 else nowMillis
    val lastDay = Instant.ofEpochMilli(end).atZone(zoneId).toLocalDate()
    return RecapBounds(
        startMillis = start,
        endMillis = end,
        isYearComplete = isYearComplete,
        daysInRange = (ChronoUnit.DAYS.between(firstDay, lastDay) + 1).toInt()
    )
}

/**
 * The zone's offset transitions covering [fromMillis]..[toMillis], widened by a few days on
 * both sides so local day/year boundaries just outside the range still resolve. This is the
 * only timezone data the Rust stats engine receives; it derives civil dates, local hours and
 * years from it. Null when the table cannot be built or exceeds the engine cap, in which case
 * callers surface empty stats (and log) instead of guessing offsets.
 */
internal fun zoneOffsetTable(
    zoneId: ZoneId,
    fromMillis: Long,
    toMillis: Long
): CoreEngines.ZoneOffsetTable? {
    val marginMs = 4L * 24 * 60 * 60 * 1000
    val widenedFrom = if (fromMillis < Long.MIN_VALUE + marginMs) {
        Long.MIN_VALUE
    } else {
        fromMillis - marginMs
    }
    val widenedTo = if (toMillis > Long.MAX_VALUE - marginMs) {
        Long.MAX_VALUE
    } else {
        toMillis + marginMs
    }
    return runCatching {
        val rules = zoneId.rules
        var cursor = Instant.ofEpochMilli(widenedFrom)
        val initialOffsetSeconds = rules.getOffset(cursor).totalSeconds
        val transitions = mutableListOf<Pair<Long, Int>>()
        var lastTransitionMs = Long.MIN_VALUE
        while (true) {
            val next = rules.nextTransition(cursor) ?: break
            val nextMs = next.instant.toEpochMilli()
            if (nextMs > widenedTo) break
            if (nextMs <= lastTransitionMs) {
                // Defensive: nextTransition is documented as strictly after the
                // given instant; never spin if a zone rules provider disagrees.
                cursor = next.instant.plusMillis(1)
                continue
            }
            transitions += nextMs to next.offsetAfter.totalSeconds
            if (transitions.size > CoreEngines.STATS_MAX_TRANSITIONS) {
                Timber.tag("PlaybackStats").w(
                    "Offset transition table over cap for %s; stats will show empty",
                    zoneId.id
                )
                return null
            }
            lastTransitionMs = nextMs
            cursor = next.instant
        }
        CoreEngines.ZoneOffsetTable(initialOffsetSeconds, transitions)
    }.onFailure { throwable ->
        Timber.tag("PlaybackStats").w(throwable, "Building offset table failed; stats will show empty")
    }.getOrNull()
}

/** Listened time per local hour of the day (index 0 is midnight), splitting spans at hour edges. */
internal fun hourlyDurations(spans: List<PlaybackSpan>, zoneId: ZoneId): LongArray {
    if (spans.isEmpty()) return LongArray(24)
    val table = zoneOffsetTable(
        zoneId,
        fromMillis = spans.minOf { it.startMillis },
        toMillis = spans.maxOf { it.endMillis }
    ) ?: return LongArray(24)
    return CoreEngines.statsHourlyDurations(
        table,
        spans.map { it.startMillis to it.endMillis }
    ) ?: LongArray(24)
}

/**
 * The part of the day with the most listening per hour: early bird 05–11, daytime 11–17,
 * evening 17–22 and night owl 22–05. Windows differ in length, so they are compared by their
 * hourly average rather than their total. Ties go to the earlier window.
 */
internal fun classifyPersonality(hourly: LongArray): ListeningPersonality {
    require(hourly.size == 24) { "Expected 24 hourly totals, got ${hourly.size}" }
    val ordinal = CoreEngines.statsClassifyPersonality(hourly) ?: return ListeningPersonality.EARLY_BIRD
    return ListeningPersonality.entries[ordinal]
}

/**
 * The release decade with the most listening, from listened time per release year. Untagged
 * years (0 or implausible) are ignored, so the result is null when too little listening is
 * tagged to say anything, or when no decade stands out among the tagged listening.
 */
internal fun dominantDecade(listenedMsByReleaseYear: Map<Int, Long>, totalMs: Long): DecadeShare? {
    val (decade, share) = CoreEngines.statsDominantDecade(
        listenedMsByReleaseYear.entries.map { it.key to it.value },
        totalMs
    ) ?: return null
    return DecadeShare(decade = decade, share = share)
}

/** Index of the largest value (the first one on ties), or null when nothing is above zero. */
internal fun peakIndex(values: List<Long>): Int? = CoreEngines.statsPeakIndex(values)
