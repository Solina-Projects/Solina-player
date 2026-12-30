package app.solina.player.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import app.solina.player.data.database.EngagementDao
import app.solina.player.data.database.SongEngagementEntity
import app.solina.player.data.model.Song
import app.solina.player.data.rust.CoreEngines
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DailyMixManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engagementDao: EngagementDao
) {

    private val gson = Gson()
    private val legacyScoresFile = File(context.filesDir, "song_scores.json")
    private val fileLock = Any()
    private val statsType = object : TypeToken<MutableMap<String, SongEngagementStats>>() {}.type

    private val migrationMutex = Mutex()

    @Volatile
    private var legacyMigrationComplete = false

    data class SongEngagementStats(
        val playCount: Int = 0,
        val totalPlayDurationMs: Long = 0L,
        val lastPlayedTimestamp: Long = 0L
    )

    private suspend fun ensureLegacyDataMigrated() {
        if (legacyMigrationComplete) return
        migrationMutex.withLock {
            if (!legacyMigrationComplete) {
                migrateLegacyDataIfNeeded()
            }
        }
    }

    /**
     * Migrates engagements from legacy JSON file to Room database.
     * Runs once, lazily, inside the first caller that needs engagement data.
     * Suspend fun running on the caller's coroutine, so no runBlocking needed.
     * The synchronized block only guards the file read (no suspension points inside).
     */
    private suspend fun migrateLegacyDataIfNeeded() {
        if (legacyMigrationComplete || !legacyScoresFile.exists()) {
            legacyMigrationComplete = true
            return
        }

        val entitiesToInsert: List<SongEngagementEntity>? = synchronized(fileLock) {
            if (legacyMigrationComplete) return@synchronized null

            try {
                val legacyData = readLegacyEngagementsLocked()
                if (legacyData.isNotEmpty()) {
                    legacyData.map { (songId, stats) ->
                        SongEngagementEntity(
                            songId = songId,
                            playCount = stats.playCount.coerceAtLeast(0),
                            totalPlayDurationMs = stats.totalPlayDurationMs.coerceAtLeast(0L),
                            lastPlayedTimestamp = stats.lastPlayedTimestamp.coerceAtLeast(0L)
                        )
                    }
                } else null
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to read legacy engagement data")
                null
            }
        }

        if (entitiesToInsert != null) {
            try {
                engagementDao.upsertEngagements(entitiesToInsert)
                Timber.tag(TAG).i("Migrated ${entitiesToInsert.size} engagement records from JSON to Room")

                val backupFile = File(context.filesDir, "song_scores.json.bak")
                legacyScoresFile.renameTo(backupFile)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to insert legacy engagement data into Room")
            }
        }

        legacyMigrationComplete = true
    }

    /**
     * Reads engagements from Room database.
     * Awaits migration completion before querying, ensuring data consistency
     * without blocking any thread at startup.
     */
    private suspend fun readEngagements(): Map<String, SongEngagementStats> {
        ensureLegacyDataMigrated()
        return engagementDao.getAllEngagements().associate { entity ->
            entity.songId to SongEngagementStats(
                playCount = entity.playCount,
                totalPlayDurationMs = entity.totalPlayDurationMs,
                lastPlayedTimestamp = entity.lastPlayedTimestamp
            )
        }
    }

    /**
     * Legacy method to read from JSON file during migration.
     */
    private fun readLegacyEngagementsLocked(): MutableMap<String, SongEngagementStats> {
        if (!legacyScoresFile.exists()) {
            return mutableMapOf()
        }

        val raw = runCatching { legacyScoresFile.readText() }
            .onFailure { Timber.tag(TAG).e(it, "Failed to read legacy song scores file") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return mutableMapOf()

        return runCatching {
            val element = gson.fromJson(raw, JsonElement::class.java)
            parseEngagementElement(element)
        }.getOrElse { throwable ->
            Timber.tag(TAG).e(throwable, "Failed to parse legacy song scores file")
            mutableMapOf()
        }
    }

    private fun parseEngagementElement(element: JsonElement?): MutableMap<String, SongEngagementStats> {
        if (element == null || element.isJsonNull) {
            return mutableMapOf()
        }

        if (element.isJsonObject) {
            return parseEngagementObject(element.asJsonObject)
        }

        return runCatching {
            val parsed: MutableMap<String, SongEngagementStats> = gson.fromJson(element, statsType)
            parsed.mapValuesTo(mutableMapOf()) { (_, stats) -> sanitizeStats(stats) }
        }.getOrElse {
            Timber.tag(TAG).w("Unsupported song engagement format, ignoring it")
            mutableMapOf()
        }
    }

    private fun parseEngagementObject(obj: JsonObject): MutableMap<String, SongEngagementStats> {
        val result = mutableMapOf<String, SongEngagementStats>()
        for ((key, value) in obj.entrySet()) {
            val stats = parseStatsValue(key, value)
            if (stats != null) {
                result[key] = stats
            } else {
                Timber.tag(TAG).w("Skipping song engagement entry for \"$key\" because it could not be parsed: $value")
            }
        }
        return result
    }

    private fun parseStatsValue(key: String, value: JsonElement): SongEngagementStats? {
        if (value.isJsonObject) {
            val parsedStats = runCatching {
                gson.fromJson(value, SongEngagementStats::class.java)
            }.getOrNull()

            if (parsedStats != null) {
                return sanitizeStats(parsedStats)
            }

            val extracted = extractScore(value)
            if (extracted != null) {
                return SongEngagementStats(playCount = extracted)
            }
        } else {
            val extracted = extractScore(value)
            if (extracted != null) {
                return SongEngagementStats(playCount = extracted)
            }
        }

        Timber.tag(TAG).w("Encountered unsupported engagement value for \"$key\": $value")
        return null
    }

    private fun extractScore(value: JsonElement): Int? {
        if (value.isJsonPrimitive) {
            val primitive = value.asJsonPrimitive
            return when {
                primitive.isNumber -> primitive.asNumber.toInt()
                primitive.isString -> primitive.asString.toIntOrNull()
                else -> null
            }
        }

        if (value.isJsonObject) {
            val obj = value.asJsonObject
            for (key in SCORE_KEY_CANDIDATES) {
                val candidate = obj.get(key)
                if (candidate != null && candidate.isJsonPrimitive) {
                    val primitive = candidate.asJsonPrimitive
                    val parsed = when {
                        primitive.isNumber -> primitive.asNumber.toInt()
                        primitive.isString -> primitive.asString.toIntOrNull()
                        else -> null
                    }
                    if (parsed != null) {
                        return parsed
                    }
                }
            }
        }

        return null
    }

    private fun sanitizeStats(stats: SongEngagementStats): SongEngagementStats {
        return stats.copy(
            playCount = stats.playCount.coerceAtLeast(0),
            totalPlayDurationMs = stats.totalPlayDurationMs.coerceAtLeast(0L),
            lastPlayedTimestamp = stats.lastPlayedTimestamp.coerceAtLeast(0L)
        )
    }

    /**
     * Records a song play using Room's atomic upsert operation.
     * More efficient than JSON read-modify-write.
     */
    suspend fun recordPlay(
        songId: String,
        songDurationMs: Long = 0L,
        timestamp: Long = System.currentTimeMillis()
    ) {
        engagementDao.recordPlay(
            songId = songId,
            durationMs = songDurationMs.coerceAtLeast(0L),
            timestamp = timestamp.coerceAtLeast(0L)
        )
    }

    suspend fun incrementScore(songId: String) {
        recordPlay(songId)
    }

    suspend fun getScore(songId: String): Int {
        return engagementDao.getPlayCount(songId) ?: 0
    }

    suspend fun getEngagementStats(songId: String): SongEngagementStats? {
        return engagementDao.getEngagement(songId)?.let { entity ->
            SongEngagementStats(
                playCount = entity.playCount,
                totalPlayDurationMs = entity.totalPlayDurationMs,
                lastPlayedTimestamp = entity.lastPlayedTimestamp
            )
        }
    }

    suspend fun getAllEngagementStats(): Map<String, SongEngagementStats> {
        return readEngagements()
    }

    /**
     * DailyMix selection runs in Rust (`mix.rs`) as one batched op with
     * java.util.Random seeded parity: the same calendar day over the same
     * library and engagements reproduces the same mix, and it rotates daily.
     * Libraries larger than [CoreEngines.MIX_MAX_LIBRARY_SONGS] are selected
     * from their first songs in library order (the documented cap). On
     * native failure the result is empty, never a crash.
     */
    suspend fun generateDailyMix(
        allSongs: List<Song>,
        favoriteSongIds: Set<String> = emptySet(),
        limit: Int = 30,
        calendar: Calendar = Calendar.getInstance()
    ): List<Song> {
        if (allSongs.isEmpty()) return emptyList()
        val seed = calendar.get(Calendar.YEAR) * 1000 + calendar.get(Calendar.DAY_OF_YEAR)
        return selectMix(
            mode = 0,
            allSongs = allSongs,
            favoriteSongIds = favoriteSongIds,
            limit = limit,
            seed = seed.toLong(),
        )
    }

    suspend fun generateYourMix(
        allSongs: List<Song>,
        favoriteSongIds: Set<String> = emptySet(),
        limit: Int = 60
    ): List<Song> {
        if (allSongs.isEmpty()) return emptyList()
        val calendar = Calendar.getInstance()
        val seed = calendar.get(Calendar.YEAR) * 1000 + calendar.get(Calendar.DAY_OF_YEAR) + 17
        return selectMix(
            mode = 1,
            allSongs = allSongs,
            favoriteSongIds = favoriteSongIds,
            limit = limit,
            seed = seed.toLong(),
        )
    }

    private suspend fun selectMix(
        mode: Int,
        allSongs: List<Song>,
        favoriteSongIds: Set<String>,
        limit: Int,
        seed: Long,
    ): List<Song> {
        val engagements = readEngagements()
        val indices = CoreEngines.mixDailyYour(
            mode = mode,
            songs = allSongs,
            engagements = engagements,
            favoriteIds = favoriteSongIds,
            limit = limit,
            seed = seed,
            now = System.currentTimeMillis(),
        ).orEmpty()
        // Indices address the capped prefix that was sent to Rust.
        val capped = if (allSongs.size > CoreEngines.MIX_MAX_LIBRARY_SONGS) {
            allSongs.subList(0, CoreEngines.MIX_MAX_LIBRARY_SONGS)
        } else {
            allSongs
        }
        return indices.mapNotNull { capped.getOrNull(it) }
    }

    companion object {
        private const val TAG = "DailyMixManager"
        private val SCORE_KEY_CANDIDATES = listOf("score", "count", "value")
    }
}
