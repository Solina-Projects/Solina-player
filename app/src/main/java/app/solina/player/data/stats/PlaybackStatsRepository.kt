package app.solina.player.data.stats

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.reflect.TypeToken
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines
import app.solina.player.utils.GenreParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import timber.log.Timber

@Singleton
class PlaybackStatsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val gson = Gson()
    private val historyFile = File(context.filesDir, "playback_history.json")
    private val atomicHistoryFile = AtomicFile(historyFile)
    private val fileLock = Any()
    private var cachedEvents: List<PlaybackEvent>? = null
    private val eventsType = object : TypeToken<MutableList<PlaybackEvent>>() {}.type
    private val _refreshVersion = MutableStateFlow(0L)
    val refreshFlow: StateFlow<Long> = _refreshVersion.asStateFlow()

    private val sessionGapThresholdMs = TimeUnit.MINUTES.toMillis(30)

    data class PlaybackEvent(
        val songId: String,
        val timestamp: Long,
        val durationMs: Long,
        val startTimestamp: Long? = null,
        val endTimestamp: Long? = null
    )

    data class PlaybackHistoryEntry(
        val songId: String,
        val timestamp: Long
    )

    data class SongPlaybackSummary(
        val songId: String,
        val title: String,
        val artist: String,
        val albumArtUri: String?,
        val totalDurationMs: Long,
        val playCount: Int
    )

    data class ArtistPlaybackSummary(
        val artist: String,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueSongs: Int
    )

    data class GenrePlaybackSummary(
        val genre: String,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueArtists: Int
    )

    data class AlbumPlaybackSummary(
        val album: String,
        val albumArtUri: String?,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueSongs: Int
    )

    data class TimelineEntry(
        val label: String,
        val totalDurationMs: Long,
        val playCount: Int
    )

    data class PlaybackSegment(
        val songId: String,
        val startMillis: Long,
        val endMillis: Long
    ) {
        val durationMs: Long
            get() = (endMillis - startMillis).coerceAtLeast(0L)
    }

    data class PlaybackSpan(
        val startMillis: Long,
        val endMillis: Long
    ) {
        val durationMs: Long
            get() = (endMillis - startMillis).coerceAtLeast(0L)
    }

    data class DayListeningDistribution(
        val bucketSizeMinutes: Int,
        val buckets: List<DailyListeningBucket>,
        val maxBucketDurationMs: Long,
        val days: List<DailyListeningDay>
    )

    data class DailyListeningBucket(
        val startMinute: Int,
        val endMinuteExclusive: Int,
        val totalDurationMs: Long
    )

    data class DailyListeningDay(
        val date: LocalDate,
        val buckets: List<DailyListeningBucket>,
        val totalDurationMs: Long
    )

    data class PlaybackStatsSummary(
        val range: StatsTimeRange,
        val startTimestamp: Long?,
        val endTimestamp: Long,
        val totalDurationMs: Long,
        val totalPlayCount: Int,
        val uniqueSongs: Int,
        val averageDailyDurationMs: Long,
        val songs: List<SongPlaybackSummary> = emptyList(),
        val topSongs: List<SongPlaybackSummary> = emptyList(),
        val topGenres: List<GenrePlaybackSummary> = emptyList(),
        val timeline: List<TimelineEntry>,
        val topArtists: List<ArtistPlaybackSummary>,
        val topAlbums: List<AlbumPlaybackSummary>,
        val activeDays: Int,
        val longestStreakDays: Int,
        val totalSessions: Int,
        val averageSessionDurationMs: Long,
        val longestSessionDurationMs: Long,
        val averageSessionsPerDay: Double,
        val dayListeningDistribution: DayListeningDistribution?,
        val peakTimeline: TimelineEntry?,
        val peakDayLabel: String?,
        val peakDayDurationMs: Long
    ) {
        /** True when anything was listened to in [range]; an all-zero summary means no history yet. */
        fun hasListeningActivity(): Boolean =
            totalDurationMs > 0L ||
                totalPlayCount > 0 ||
                uniqueSongs > 0 ||
                activeDays > 0 ||
                totalSessions > 0
    }

    suspend fun recordPlayback(
        songId: String,
        durationMs: Long,
        timestamp: Long = System.currentTimeMillis()
    ) = withContext(Dispatchers.IO) {
        if (songId.isBlank()) return@withContext
        val coercedTimestamp = timestamp.coerceAtLeast(0L)
        val coercedDuration = durationMs.coerceAtLeast(0L)
        val start = (coercedTimestamp - coercedDuration).coerceAtLeast(0L)
        val sanitizedEvent = PlaybackEvent(
            songId = songId,
            timestamp = coercedTimestamp,
            durationMs = coercedDuration,
            startTimestamp = start,
            endTimestamp = coercedTimestamp
        )
        val writeSucceeded = updateEventsAtomically { events ->
            val cutoff = sanitizedEvent.endMillis() - MAX_HISTORY_AGE_MS
            if (cutoff > 0) {
                events.removeAll { it.endMillis() < cutoff }
            }
            events += sanitizedEvent
            events
        }
        if (writeSucceeded) {
            notifyStatsChanged()
        }
    }

    /** Ids of the songs with at least one recorded play: the only songs a summary can show. */
    suspend fun loadPlayedSongIds(): Set<String> = withContext(Dispatchers.IO) {
        readEvents().mapTo(HashSet()) { it.songId }
    }

    suspend fun loadSummary(
        range: StatsTimeRange,
        songs: List<Song>,
        nowMillis: Long = System.currentTimeMillis()
    ): PlaybackStatsSummary = withContext(Dispatchers.IO) {
        val zoneId = ZoneId.systemDefault()
        val allEvents = readEvents()
        buildSummaryFromEvents(
            range = range,
            songs = songs,
            nowMillis = nowMillis,
            allEvents = allEvents,
            zoneId = zoneId
        )
    }

    /**
     * Aggregation runs in the Rust stats engine (the sole implementation).
     * Kotlin resolves the range bounds, builds the timeline buckets with
     * their labels, pre-resolves per-song fields for played songs only, and
     * supplies the zone's offset-transition table. On engine failure the
     * summary is empty (labels kept where known); recording is unaffected.
     */
    internal fun buildSummaryFromEvents(
        range: StatsTimeRange,
        songs: List<Song>,
        nowMillis: Long,
        allEvents: List<PlaybackEvent>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        rankingLimit: Int = TOP_RANKING_LIMIT
    ): PlaybackStatsSummary {
        val (startBound, endBound) = range.resolveBounds(allEvents, nowMillis, zoneId)
        val marshaled = marshalStats(songs, allEvents)
        val buckets = if (range == StatsTimeRange.ALL) {
            // ALL-time buckets span the merged listening years, which only
            // the engine knows; ask it for the span bounds first.
            val prepare = CoreEngines.statsPrepareAllTime(startBound, endBound, marshaled.events)
                ?: run {
                    Timber.tag("PlaybackStats").w("Stats engine unavailable; showing empty summary")
                    return emptySummary(range, startBound, endBound, emptyList())
                }
            createAllTimeBuckets(
                zoneId = zoneId,
                prepare = prepare,
                fallbackStart = prepare.effectiveStartMs ?: endBound
            )
        } else {
            createTimelineBuckets(range, zoneId, Instant.ofEpochMilli(endBound))
        }
        val distributionDays = when (range) {
            StatsTimeRange.DAY -> listOf(epochDayOf(startBound ?: endBound, zoneId))
            StatsTimeRange.WEEK -> {
                val firstDay = epochDayOf(startBound ?: endBound, zoneId)
                (0L until 7L).map { firstDay + it }
            }
            else -> emptyList()
        }
        val table = statsOffsetTable(zoneId, allEvents, buckets, startBound, endBound)
            ?: return emptySummary(range, startBound, endBound, buckets)
        val out = CoreEngines.statsSummary(
            startBound = startBound,
            endBound = endBound,
            rankingLimit = rankingLimit,
            maxSongStats = MAX_SONG_STATS_COUNT,
            sessionGapMs = sessionGapThresholdMs,
            buckets = buckets.map { CoreEngines.StatsBucketIn(it.startMillis, it.endMillis, it.inclusiveEnd) },
            distributionEpochDays = distributionDays,
            bucketSizeMinutes = DAY_DISTRIBUTION_BUCKET_MINUTES,
            table = table,
            songs = marshaled.songs,
            events = marshaled.events
        ) ?: run {
            Timber.tag("PlaybackStats").w("Stats engine unavailable; showing empty summary")
            return emptySummary(range, startBound, endBound, buckets)
        }
        return mapSummary(range, startBound, endBound, buckets, marshaled, out, rankingLimit)
    }

    private fun epochDayOf(epochMillis: Long, zoneId: ZoneId): Long =
        Instant.ofEpochMilli(epochMillis).atZone(zoneId).toLocalDate().toEpochDay()

    private fun emptySummary(
        range: StatsTimeRange,
        startBound: Long?,
        endBound: Long,
        buckets: List<TimelineBucket>
    ): PlaybackStatsSummary = PlaybackStatsSummary(
        range = range,
        startTimestamp = startBound,
        endTimestamp = endBound,
        totalDurationMs = 0L,
        totalPlayCount = 0,
        uniqueSongs = 0,
        averageDailyDurationMs = 0L,
        songs = emptyList(),
        topSongs = emptyList(),
        timeline = buckets.map { TimelineEntry(it.label, 0L, 0) },
        topGenres = emptyList(),
        topArtists = emptyList(),
        topAlbums = emptyList(),
        activeDays = 0,
        longestStreakDays = 0,
        totalSessions = 0,
        averageSessionDurationMs = 0L,
        longestSessionDurationMs = 0L,
        averageSessionsPerDay = 0.0,
        dayListeningDistribution = null,
        peakTimeline = null,
        peakDayLabel = null,
        peakDayDurationMs = 0L
    )

    private fun mapSummary(
        range: StatsTimeRange,
        startBound: Long?,
        endBound: Long,
        buckets: List<TimelineBucket>,
        marshaled: MarshaledStats,
        out: CoreEngines.StatsSummaryOut,
        rankingLimit: Int
    ): PlaybackStatsSummary {
        val allSongs = out.songs.map { entry ->
            SongPlaybackSummary(
                songId = marshaled.ids[entry.songIndex],
                title = marshaled.summaryTitles[entry.songIndex].orEmpty(),
                artist = marshaled.summaryArtists[entry.songIndex],
                albumArtUri = marshaled.albumArtUris[entry.songIndex],
                totalDurationMs = entry.totalDurationMs,
                playCount = entry.playCount
            )
        }
        val timelineEntries = buckets.zip(out.timeline) { bucket, (durationMs, playCount) ->
            TimelineEntry(label = bucket.label, totalDurationMs = durationMs, playCount = playCount)
        }
        return PlaybackStatsSummary(
            range = range,
            startTimestamp = startBound,
            endTimestamp = endBound,
            totalDurationMs = out.totalDurationMs,
            totalPlayCount = out.totalPlayCount,
            uniqueSongs = out.uniqueSongs,
            averageDailyDurationMs = out.averageDailyDurationMs,
            songs = allSongs,
            topSongs = allSongs.take(rankingLimit),
            timeline = timelineEntries,
            topGenres = out.topGenres.map {
                GenrePlaybackSummary(it.genre, it.totalDurationMs, it.playCount, it.uniqueArtists)
            },
            topArtists = out.topArtists.map {
                ArtistPlaybackSummary(it.artist, it.totalDurationMs, it.playCount, it.uniqueSongs)
            },
            topAlbums = out.topAlbums.map {
                AlbumPlaybackSummary(
                    album = it.album,
                    albumArtUri = it.firstKnownSongIndex
                        .takeIf { index -> index >= 0 }
                        ?.let { index -> marshaled.albumArtUris[index] },
                    totalDurationMs = it.totalDurationMs,
                    playCount = it.playCount,
                    uniqueSongs = it.uniqueSongs
                )
            },
            activeDays = out.activeDays,
            longestStreakDays = out.longestStreakDays,
            totalSessions = out.totalSessions,
            averageSessionDurationMs = out.averageSessionDurationMs,
            longestSessionDurationMs = out.longestSessionDurationMs,
            averageSessionsPerDay = out.averageSessionsPerDay,
            dayListeningDistribution = out.dayDistribution?.let { distribution ->
                fun mapBuckets(
                    buckets: List<CoreEngines.StatsDistributionBucket>
                ): List<DailyListeningBucket> = buckets.map {
                    DailyListeningBucket(it.startMinute, it.endMinuteExclusive, it.totalDurationMs)
                }
                DayListeningDistribution(
                    bucketSizeMinutes = DAY_DISTRIBUTION_BUCKET_MINUTES,
                    buckets = mapBuckets(distribution.buckets),
                    maxBucketDurationMs = distribution.maxBucketDurationMs,
                    days = distribution.days.map { day ->
                        DailyListeningDay(
                            date = LocalDate.ofEpochDay(day.epochDay),
                            buckets = mapBuckets(day.buckets),
                            totalDurationMs = day.totalDurationMs
                        )
                    }
                )
            },
            peakTimeline = out.peakTimelineIndex
                .takeIf { it in timelineEntries.indices }
                ?.let { timelineEntries[it] },
            peakDayLabel = out.peakDayOfWeek
                .takeIf { it in 1..7 }
                ?.let { DayOfWeek.of(it).getDisplayName(TextStyle.FULL, Locale.getDefault()) },
            peakDayDurationMs = out.peakDayDurationMs
        )
    }

    /**
     * The recap of calendar [year] as of [nowMillis], or null when that year has not started.
     * Its summary is aggregated exactly like the Stats year view, so both screens agree.
     */
    suspend fun loadRecap(
        year: Int,
        songs: List<Song>,
        nowMillis: Long = System.currentTimeMillis()
    ): ListeningRecap? {
        val allEvents = withContext(Dispatchers.IO) { readEvents() }
        return withContext(Dispatchers.Default) {
            buildRecapFromEvents(
                year = year,
                songs = songs,
                nowMillis = nowMillis,
                allEvents = allEvents,
                zoneId = ZoneId.systemDefault()
            )
        }
    }

    /** Listened time per local calendar year across the whole history, oldest year first. */
    suspend fun loadRecapYearTotals(): List<RecapYearTotal> {
        val allEvents = withContext(Dispatchers.IO) { readEvents() }
        return withContext(Dispatchers.Default) {
            recapYearTotals(allEvents, ZoneId.systemDefault())
        }
    }


    internal fun buildRecapFromEvents(
        year: Int,
        songs: List<Song>,
        nowMillis: Long,
        allEvents: List<PlaybackEvent>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ListeningRecap? {
        val bounds = recapYearBounds(year, zoneId, nowMillis) ?: return null
        // With "now" at the recap's end, the year range is exactly this calendar year,
        // twelve month buckets included. Aggregation runs in the Rust engine;
        // on failure the recap is null (empty display), like a future year.
        val buckets = createYearBuckets(zoneId, Instant.ofEpochMilli(bounds.endMillis))
        val marshaled = marshalStats(songs, allEvents)
        val table = statsOffsetTable(zoneId, allEvents, buckets, bounds.startMillis, bounds.endMillis)
            ?: return null
        val out = CoreEngines.statsRecap(
            startBound = bounds.startMillis,
            endBound = bounds.endMillis,
            rankingLimit = RECAP_RANKING_LIMIT,
            maxSongStats = MAX_SONG_STATS_COUNT,
            sessionGapMs = sessionGapThresholdMs,
            buckets = buckets.map { CoreEngines.StatsBucketIn(it.startMillis, it.endMillis, it.inclusiveEnd) },
            table = table,
            songs = marshaled.songs,
            events = marshaled.events,
            unknownArtist = UNKNOWN_ARTIST
        ) ?: run {
            Timber.tag("PlaybackStats").w("Stats engine unavailable; showing empty recap")
            return null
        }
        val summary = mapSummary(
            range = StatsTimeRange.YEAR,
            startBound = bounds.startMillis,
            endBound = bounds.endMillis,
            buckets = buckets,
            marshaled = marshaled,
            out = out.summary,
            rankingLimit = RECAP_RANKING_LIMIT
        )
        return ListeningRecap(
            year = year,
            isYearComplete = bounds.isYearComplete,
            summary = summary,
            daysInRange = bounds.daysInRange,
            uniqueArtists = out.uniqueArtists,
            uniqueAlbums = out.uniqueAlbums,
            monthlyDurationsMs = summary.timeline.map { it.totalDurationMs },
            hourlyDurationsMs = out.hourlyDurationsMs.toList(),
            personality = ListeningPersonality.entries[out.personalityOrdinal],
            favoriteDayOfWeek = out.favoriteDayOfWeek
                .takeIf { it in 1..7 }
                ?.let { DayOfWeek.of(it) },
            biggestDay = out.biggestDayEpochDay?.let { LocalDate.ofEpochDay(it) },
            biggestDayDurationMs = out.biggestDayDurationMs,
            firstSong = out.firstSongIndex.takeIf { it >= 0 }?.let { index ->
                RecapSong(
                    songId = marshaled.ids[index],
                    title = marshaled.recapTitles[index],
                    artist = marshaled.recapArtists[index],
                    albumArtUri = marshaled.albumArtUris[index]
                )
            },
            topDecade = out.topDecade,
            topDecadeShare = out.topDecadeShare
        )
    }

    /**
     * Listened time per local calendar year, oldest first. Overlapping events count once, and
     * a play running past midnight on New Year's Eve is split between both years.
     */
    internal fun recapYearTotals(
        allEvents: List<PlaybackEvent>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<RecapYearTotal> {
        if (allEvents.isEmpty()) return emptyList()
        val table = statsOffsetTable(zoneId, allEvents, emptyList(), null, null)
            ?: return emptyList()
        val totals = CoreEngines.statsYearTotals(
            table,
            allEvents.map { event ->
                CoreEngines.StatsEventIn(
                    songIndex = 0,
                    durationMs = event.durationMs,
                    endOrTimestamp = event.endTimestamp ?: event.timestamp,
                    startTimestamp = event.startTimestamp
                )
            }
        ) ?: run {
            Timber.tag("PlaybackStats").w("Stats engine unavailable; showing no year totals")
            return emptyList()
        }
        return totals.map { (year, listenedMs) -> RecapYearTotal(year = year, listenedMs = listenedMs) }
    }

    /** Played songs and events in the shape the Rust stats engine consumes. */
    private class MarshaledStats(
        val songs: List<CoreEngines.StatsSongIn>,
        val events: List<CoreEngines.StatsEventIn>,
        /** Parallel to [songs], for rebuilding display entries by index. */
        val ids: List<String>,
        val summaryTitles: List<String?>,
        val summaryArtists: List<String>,
        val albumArtUris: List<String?>,
        val recapTitles: List<String>,
        val recapArtists: List<String>
    )

    /**
     * Pre-resolves every per-song field the aggregation needs (title/artist/
     * album fallbacks, separated artist names with normalized keys, split
     * genres with their keys) and marshals only songs with at least one
     * event, plus one unknown placeholder per played id no longer in the
     * library. Library order follows `associateBy` (last duplicate wins);
     * unknown ids follow event encounter order.
     */
    private fun marshalStats(songs: List<Song>, allEvents: List<PlaybackEvent>): MarshaledStats {
        val songMap = songs.associateBy { it.id }
        val playedIds = allEvents.mapTo(HashSet()) { it.songId }
        val ids = mutableListOf<String>()
        val indexById = HashMap<String, Int>()
        val songsIn = mutableListOf<CoreEngines.StatsSongIn>()
        val summaryTitles = mutableListOf<String?>()
        val summaryArtists = mutableListOf<String>()
        val albumArtUris = mutableListOf<String?>()
        val recapTitles = mutableListOf<String>()
        val recapArtists = mutableListOf<String>()

        fun addSong(
            id: String,
            songIn: CoreEngines.StatsSongIn,
            summaryTitle: String?,
            summaryArtist: String,
            albumArtUri: String?,
            recapTitle: String,
            recapArtist: String
        ) {
            indexById[id] = ids.size
            ids += id
            songsIn += songIn
            summaryTitles += summaryTitle
            summaryArtists += summaryArtist
            albumArtUris += albumArtUri
            recapTitles += recapTitle
            recapArtists += recapArtist
        }

        for ((id, song) in songMap) {
            if (id !in playedIds) continue
            // A song tagged "House; Electronic" counts towards both genres.
            val genres = GenreParser.split(song.genre)
                .ifEmpty { listOf(UNKNOWN_GENRE) }
                .map { genre -> genre to GenreParser.key(genre) }
            val summaryTitle = song.title.takeIf { it.isNotBlank() }
                ?: song.path.substringAfterLast('/').ifBlank { null }
            val summaryArtist = song.displayArtist.takeIf { it.isNotBlank() } ?: UNKNOWN_ARTIST
            val recapTitle = song.title.ifBlank { song.path.substringAfterLast('/') }
            addSong(
                id = id,
                songIn = CoreEngines.StatsSongIn(
                    present = true,
                    summaryTitle = summaryTitle,
                    summaryArtist = summaryArtist,
                    recapTitle = recapTitle,
                    recapArtist = song.displayArtist,
                    albumKey = song.album.takeIf { it.isNotBlank() } ?: UNKNOWN_ALBUM,
                    albumId = song.albumId,
                    albumNonBlank = song.album.isNotBlank(),
                    year = song.year,
                    artistNames = statsArtistNames(song).map { it to it.normalizedArtistKey() },
                    genres = genres
                ),
                summaryTitle = summaryTitle,
                summaryArtist = summaryArtist,
                albumArtUri = song.albumArtUriString,
                recapTitle = recapTitle,
                recapArtist = song.displayArtist
            )
        }
        for (event in allEvents) {
            val id = event.songId
            if (id in indexById) continue
            addSong(
                id = id,
                songIn = CoreEngines.StatsSongIn(
                    present = false,
                    summaryTitle = null,
                    summaryArtist = UNKNOWN_ARTIST,
                    recapTitle = "",
                    recapArtist = "",
                    albumKey = UNKNOWN_ALBUM,
                    albumId = 0L,
                    albumNonBlank = false,
                    year = 0,
                    artistNames = listOf(UNKNOWN_ARTIST to UNKNOWN_ARTIST.normalizedArtistKey()),
                    genres = listOf(UNKNOWN_GENRE to GenreParser.key(UNKNOWN_GENRE))
                ),
                summaryTitle = null,
                summaryArtist = UNKNOWN_ARTIST,
                albumArtUri = null,
                recapTitle = "",
                recapArtist = ""
            )
        }

        val eventsIn = allEvents.map { event ->
            CoreEngines.StatsEventIn(
                songIndex = indexById.getValue(event.songId),
                durationMs = event.durationMs,
                endOrTimestamp = event.endTimestamp ?: event.timestamp,
                startTimestamp = event.startTimestamp
            )
        }
        return MarshaledStats(
            songs = songsIn,
            events = eventsIn,
            ids = ids,
            summaryTitles = summaryTitles,
            summaryArtists = summaryArtists,
            albumArtUris = albumArtUris,
            recapTitles = recapTitles,
            recapArtists = recapArtists
        )
    }

    /**
     * Offset-transition table covering every instant the aggregation can
     * touch: bounds, bucket edges, and event starts/ends including the
     * start inferred from a stored duration.
     */
    private fun statsOffsetTable(
        zoneId: ZoneId,
        allEvents: List<PlaybackEvent>,
        buckets: List<TimelineBucket>,
        startBound: Long?,
        endBound: Long?
    ): CoreEngines.ZoneOffsetTable? {
        var from = Long.MAX_VALUE
        var to = Long.MIN_VALUE
        fun include(instant: Long) {
            if (instant < from) from = instant
            if (instant > to) to = instant
        }
        startBound?.let(::include)
        endBound?.let(::include)
        buckets.forEach { include(it.startMillis); include(it.endMillis) }
        allEvents.forEach { event ->
            val end = event.endTimestamp ?: event.timestamp
            include(end)
            event.startTimestamp?.let(::include)
            include(saturatingSubtract(end, event.durationMs))
        }
        if (from == Long.MAX_VALUE) {
            from = 0L
            to = 0L
        }
        return zoneOffsetTable(zoneId, from, to)
    }

    private fun saturatingSubtract(value: Long, subtract: Long): Long = when {
        subtract > 0 && value < Long.MIN_VALUE + subtract -> Long.MIN_VALUE
        subtract < 0 && value > Long.MAX_VALUE + subtract -> Long.MAX_VALUE
        else -> value - subtract
    }

    suspend fun exportEventsForBackup(): List<PlaybackEvent> = withContext(Dispatchers.IO) {
        sanitizeEvents(readEvents())
    }

    suspend fun loadPlaybackHistory(limit: Int = DEFAULT_PLAYBACK_HISTORY_LIMIT): List<PlaybackHistoryEntry> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        val safeLimit = limit.coerceAtMost(MAX_PLAYBACK_HISTORY_LIMIT)
        readEvents()
            .asSequence()
            .sortedByDescending { event -> event.timestamp }
            .take(safeLimit)
            .map { event ->
                PlaybackHistoryEntry(
                    songId = event.songId,
                    timestamp = event.timestamp.coerceAtLeast(0L)
                )
            }
            .toList()
    }

    suspend fun importEventsFromBackup(
        events: List<PlaybackEvent>,
        clearExisting: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val writeSucceeded = updateEventsAtomically { existingEvents ->
            val base = if (clearExisting) {
                emptyList()
            } else {
                existingEvents
            }
            val merged = sanitizeEvents(base + events)
                .distinctBy { event ->
                    "${event.songId}:${event.startMillis()}:${event.endMillis()}:${event.durationMs}"
                }
                .sortedBy { event -> event.timestamp }
                .toMutableList()
            merged
        }
        if (writeSucceeded) {
            notifyStatsChanged()
        }
    }

    fun requestRefresh() {
        notifyStatsChanged()
    }

    private fun readEvents(): List<PlaybackEvent> {
        synchronized(fileLock) { cachedEvents }?.let { return it }
        val raw = synchronized(fileLock) { readRawHistoryLocked() }
        return parseEvents(raw).also { parsed ->
            synchronized(fileLock) { if (cachedEvents == null) cachedEvents = parsed }
        }
    }

    private fun readRawHistoryLocked(): String? {
        return runCatching {
            atomicHistoryFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
            .onFailure { throwable ->
                if (throwable !is FileNotFoundException) {
                    Timber.e(throwable, "Failed reading playback history")
                }
            }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun parseEvents(raw: String?): MutableList<PlaybackEvent> {
        if (raw.isNullOrBlank()) {
            return mutableListOf()
        }

        return runCatching {
            val element = gson.fromJson(raw, JsonElement::class.java)
            parseElement(element)
        }.getOrElse { throwable ->
            Timber.e(throwable, "Failed parsing playback history")
            mutableListOf()
        }
    }

    private fun parseElement(element: JsonElement?): MutableList<PlaybackEvent> {
        if (element == null || element.isJsonNull) return mutableListOf()
        if (element.isJsonArray) {
            val parsed: MutableList<PlaybackEvent> = gson.fromJson(element, eventsType)
            return sanitizeEvents(parsed).toMutableList()
        }
        return mutableListOf()
    }


    /**
     * Sanitizes events in the Rust engine (chunked there, so imports of any
     * size sanitize fully). If the engine is unavailable the events pass
     * through unchanged: persistence and recording must never lose history
     * because stats cannot be shown.
     */
    private fun sanitizeEvents(events: List<PlaybackEvent>): List<PlaybackEvent> {
        if (events.isEmpty()) return events
        val sanitized = CoreEngines.statsSanitize(
            events.map { event ->
                CoreEngines.StatsEventIn(
                    songIndex = 0,
                    durationMs = event.durationMs,
                    endOrTimestamp = event.endTimestamp ?: event.timestamp,
                    startTimestamp = event.startTimestamp
                )
            }
        ) ?: run {
            Timber.tag("PlaybackStats").w("Stats engine unavailable; keeping events unsanitized")
            return events
        }
        return events.zip(sanitized) { event, (safeEnd, finalDuration, finalStart) ->
            event.copy(
                timestamp = safeEnd,
                durationMs = finalDuration,
                startTimestamp = finalStart,
                endTimestamp = safeEnd
            )
        }
    }

    private fun statsArtistNames(song: Song?): List<String> {
        if (song == null) return listOf(UNKNOWN_ARTIST)

        val separatedArtists = song.artists
            .sortedByDescending { it.isPrimary }
            .map { it.name.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.normalizedArtistKey() }
        if (separatedArtists.isNotEmpty()) {
            return separatedArtists
        }

        val fallbackArtist = song.displayArtist.trim()
        return listOf(fallbackArtist.ifBlank { UNKNOWN_ARTIST })
    }

    private fun String.normalizedArtistKey(): String = trim().lowercase(Locale.ROOT)


    private fun updateEventsAtomically(
        transform: (MutableList<PlaybackEvent>) -> MutableList<PlaybackEvent>
    ): Boolean {
        repeat(MAX_FILE_UPDATE_RETRIES) {
            val rawSnapshot = synchronized(fileLock) { readRawHistoryLocked() }
            val updatedEvents = transform(parseEvents(rawSnapshot))
            val payload = serializeEvents(updatedEvents)

            val writeSucceeded = synchronized(fileLock) {
                val latestRaw = readRawHistoryLocked()
                if (latestRaw != rawSnapshot) {
                    return@synchronized false
                }
                val result = writePayloadLocked(payload)
                if (result) cachedEvents = null
                result
            }
            if (writeSucceeded) {
                return true
            }
        }

        val fallbackRawSnapshot = synchronized(fileLock) { readRawHistoryLocked() }
        val payload = serializeEvents(transform(parseEvents(fallbackRawSnapshot)))
        return synchronized(fileLock) {
            val result = writePayloadLocked(payload)
            if (result) cachedEvents = null
            result
        }
    }

    private fun serializeEvents(events: List<PlaybackEvent>): ByteArray {
        val sanitized = sanitizeEvents(events)
        return gson.toJson(sanitized).toByteArray(Charsets.UTF_8)
    }

    private fun writePayloadLocked(payload: ByteArray): Boolean {
        var outputStream: FileOutputStream? = null
        return runCatching {
            val parent = historyFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                Timber.w("Unable to ensure playback history directory: ${parent.absolutePath}")
            }
            outputStream = atomicHistoryFile.startWrite()
            outputStream?.write(payload)
            outputStream?.fd?.sync()
            outputStream?.let { atomicHistoryFile.finishWrite(it) }
            outputStream = null
            true
        }.onFailure { throwable ->
            outputStream?.let { stream -> atomicHistoryFile.failWrite(stream) }
            Timber.e(throwable, "Failed to persist playback history")
        }.getOrDefault(false)
    }


    private fun createTimelineBuckets(
        range: StatsTimeRange,
        zoneId: ZoneId,
        now: Instant
    ): List<TimelineBucket> {
        return when (range) {
            StatsTimeRange.DAY -> createDayBuckets(zoneId, now)
            StatsTimeRange.WEEK -> createWeekBuckets(zoneId, now)
            StatsTimeRange.MONTH -> createMonthBuckets(zoneId, now)
            StatsTimeRange.YEAR -> createYearBuckets(zoneId, now)
            // ALL-time buckets need the merged-span bounds from the engine;
            // buildSummaryFromEvents builds them via createAllTimeBuckets.
            StatsTimeRange.ALL -> emptyList()
        }
    }

    private fun createDayBuckets(zoneId: ZoneId, now: Instant): List<TimelineBucket> {
        val dayStart = now.atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant()
        // Kept as English "7am"-style labels on purpose: StatsScreen.convertHourLabel parses
        // them and re-formats the hour for the current locale and 12/24-hour setting.
        val formatter = DateTimeFormatter.ofPattern("ha", Locale.US)
        return (0 until 6).map { index ->
            val bucketStart = dayStart.plus(Duration.ofHours((index * 4).toLong()))
            val bucketEnd = bucketStart.plus(Duration.ofHours(4))
            val label = formatter.format(bucketStart.atZone(zoneId)).lowercase(Locale.US)
            TimelineBucket(
                label = label,
                startMillis = bucketStart.toEpochMilli(),
                endMillis = bucketEnd.toEpochMilli(),
                inclusiveEnd = false
            )
        }
    }

    private fun createWeekBuckets(zoneId: ZoneId, now: Instant): List<TimelineBucket> {
        val startOfWeek = now.atZone(zoneId)
            .toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY)) // Persian week starts Saturday
        return (0 until 7).map { index ->
            val day = startOfWeek.plusDays(index.toLong())
            val start = day.atStartOfDay(zoneId).toInstant()
            val end = day.plusDays(1).atStartOfDay(zoneId).toInstant()
            TimelineBucket(
                // Standalone forms: these are chart axis labels, not words inside a date.
                label = day.dayOfWeek.getDisplayName(TextStyle.SHORT_STANDALONE, Locale.getDefault()),
                startMillis = start.toEpochMilli(),
                endMillis = end.toEpochMilli(),
                inclusiveEnd = false
            )
        }
    }

    private fun createMonthBuckets(zoneId: ZoneId, now: Instant): List<TimelineBucket> {
        val yearMonth = YearMonth.from(now.atZone(zoneId))
        val daysInMonth = yearMonth.lengthOfMonth()
        val bucketCount = 4
        return buildList {
            repeat(bucketCount) { index ->
                val startDay = index * 7 + 1
                if (startDay > daysInMonth) {
                    return@repeat
                }
                val endDay = if (index == bucketCount - 1) {
                    daysInMonth
                } else {
                    minOf(startDay + 6, daysInMonth)
                }
                val start = yearMonth.atDay(startDay).atStartOfDay(zoneId).toInstant()
                val end = yearMonth.atDay(endDay).plusDays(1).atStartOfDay(zoneId).toInstant()
                add(
                    TimelineBucket(
                        label = context.getString(R.string.presentation_batch_g_stats_week_label, index + 1),
                        startMillis = start.toEpochMilli(),
                        endMillis = end.toEpochMilli(),
                        inclusiveEnd = false
                    )
                )
            }
        }
    }

    private fun createYearBuckets(zoneId: ZoneId, now: Instant): List<TimelineBucket> {
        val year = Year.from(now.atZone(zoneId))
        return (1..12).map { monthIndex ->
            val start = year.atMonth(monthIndex).atDay(1).atStartOfDay(zoneId).toInstant()
            val end = year.atMonth(monthIndex).atEndOfMonth().plusDays(1).atStartOfDay(zoneId).toInstant()
            TimelineBucket(
                // Standalone, not the in-date form: Russian would otherwise show "мая" ("of May").
                label = year.atMonth(monthIndex).month.getDisplayName(TextStyle.SHORT_STANDALONE, Locale.getDefault()),
                startMillis = start.toEpochMilli(),
                endMillis = end.toEpochMilli(),
                inclusiveEnd = false
            )
        }
    }


    private fun createAllTimeBuckets(
        zoneId: ZoneId,
        prepare: CoreEngines.StatsPrepareOut,
        fallbackStart: Long
    ): List<TimelineBucket> {
        val minTimestamp = if (prepare.hasSpans) prepare.minSpanStartMs else fallbackStart
        val maxTimestamp = if (prepare.hasSpans) prepare.maxSpanEndMs else fallbackStart
        val startYear = Instant.ofEpochMilli(minTimestamp).atZone(zoneId).year
        val endYear = Instant.ofEpochMilli(maxTimestamp).atZone(zoneId).year
        if (startYear > endYear) return emptyList()
        return (startYear..endYear).map { yearValue ->
            val year = Year.of(yearValue)
            val start = year.atDay(1).atStartOfDay(zoneId).toInstant()
            val end = year.plusYears(1).atDay(1).atStartOfDay(zoneId).toInstant()
            TimelineBucket(
                label = yearValue.toString(),
                startMillis = start.toEpochMilli(),
                endMillis = end.toEpochMilli(),
                inclusiveEnd = false
            )
        }
    }

    private fun StatsTimeRange.resolveBounds(
        events: List<PlaybackEvent>,
        nowMillis: Long,
        zoneId: ZoneId
    ): Pair<Long?, Long> {
        val nowInstant = Instant.ofEpochMilli(nowMillis)
        return when (this) {
            StatsTimeRange.DAY -> {
                val start = nowInstant.atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()
                start to nowMillis
            }
            StatsTimeRange.WEEK -> {
                val start = nowInstant.atZone(zoneId)
                    .toLocalDate()
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY)) // Persian week starts Saturday
                    .atStartOfDay(zoneId)
                    .toInstant()
                    .toEpochMilli()
                start to nowMillis
            }
            StatsTimeRange.MONTH -> {
                val start = YearMonth.from(nowInstant.atZone(zoneId))
                    .atDay(1)
                    .atStartOfDay(zoneId)
                    .toInstant()
                    .toEpochMilli()
                start to nowMillis
            }
            StatsTimeRange.YEAR -> {
                val start = nowInstant.atZone(zoneId)
                    .toLocalDate()
                    .withDayOfYear(1)
                    .atStartOfDay(zoneId)
                    .toInstant()
                    .toEpochMilli()
                start to nowMillis
            }
            StatsTimeRange.ALL -> {
                val start = events.minOfOrNull { it.startMillis() }
                start to nowMillis
            }
        }
    }

    private data class TimelineBucket(
        val label: String,
        val startMillis: Long,
        val endMillis: Long,
        val inclusiveEnd: Boolean
    )

    private fun PlaybackEvent.startMillis(): Long {
        val end = (endTimestamp ?: timestamp).coerceAtLeast(0L)
        val inferredStart = (startTimestamp ?: (end - durationMs)).coerceAtLeast(0L)
        return minOf(inferredStart, end)
    }

    private fun PlaybackEvent.endMillis(): Long {
        val end = (endTimestamp ?: timestamp).coerceAtLeast(0L)
        val start = startMillis()
        return maxOf(end, start)
    }

    private fun notifyStatsChanged() {
        _refreshVersion.update { current ->
            if (current == Long.MAX_VALUE) {
                1L
            } else {
                current + 1L
            }
        }
    }

    companion object {
        private const val DEFAULT_PLAYBACK_HISTORY_LIMIT = 500
        private const val MAX_PLAYBACK_HISTORY_LIMIT = 5_000
        private const val MAX_FILE_UPDATE_RETRIES = 3

        /**
         * Buckets the summaries use for songs without an artist, album or genre, and for plays of
         * songs no longer in the library. They are grouping keys, not display text.
         */
        internal const val UNKNOWN_ARTIST = "Unknown Artist"
        internal const val UNKNOWN_ALBUM = "Unknown Album"
        internal const val UNKNOWN_GENRE = "Unknown Genre"

        /** Entries in each top list of a summary. */
        private const val TOP_RANKING_LIMIT = 5

        /**
         * Entries in each top list of a recap: enough that its top five stay full once the
         * entries it hides are left out. Genres hide the most: the unknown bucket and every
         * cloud source placeholder.
         */
        private val RECAP_RANKING_LIMIT = TOP_RANKING_LIMIT + 1 + GenreParser.SOURCE_PLACEHOLDERS.size

        private val MAX_HISTORY_AGE_MS = TimeUnit.DAYS.toMillis(730)
        private const val DAY_DISTRIBUTION_BUCKET_MINUTES = 5
        private const val MAX_SONG_STATS_COUNT = 100
    }
}

enum class StatsTimeRange(val displayName: String) {
    DAY("Today"),
    WEEK("Week to Date"),
    MONTH("Month to Date"),
    YEAR("Year to Date"),
    ALL("All Time")
}
