package app.solina.player.data.rust

import app.solina.player.data.model.BackgroundVocals
import app.solina.player.data.model.Lyrics
import app.solina.player.data.model.SyncedLine
import app.solina.player.data.model.SyncedWord

/**
 * Typed wrappers over the Rust engines, the sole implementation of these
 * operations. Every function returns null when the native core is
 * unavailable or rejects the input; callers surface an empty/error result.
 */
object CoreEngines {

    // -- Text: lyrics -------------------------------------------------------

    fun parseLyrics(text: String): Lyrics? {
        val out = SolinaCore.call(
            SolinaCore.OP_LYRICS,
            CoreWriter().string(text).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            when (r.u8()) {
                0 -> Lyrics(plain = List(r.count()) { r.string() })
                1 -> {
                    val lines = List(r.count()) {
                        val time = r.i32()
                        val line = r.string()
                        val translation = r.optString()
                        val voice = r.i32().takeIf { it >= 0 }
                        val words = readWords(r)
                        val background = if (r.bool()) {
                            BackgroundVocals(text = r.string(), words = readWords(r))
                        } else {
                            null
                        }
                        SyncedLine(
                            time = time,
                            line = line,
                            words = words,
                            translation = translation,
                            voice = voice,
                            background = background,
                        )
                    }
                    Lyrics(synced = lines)
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun readWords(r: CoreReader): List<SyncedWord>? {
        val n = r.i32()
        if (n < 0) return null
        require(n <= 100_000)
        return List(n) {
            SyncedWord(
                time = r.i32(),
                word = r.string(),
                startsNewWord = r.bool(),
                endTime = r.i32().takeIf { it >= 0 },
            )
        }
    }

    // -- Text: subtitles ----------------------------------------------------

    class DecodedSubtitle(val text: String, val wasUtf8: Boolean)

    fun decodeSubtitle(
        bytes: ByteArray,
        persianLetters: Boolean,
        mimeType: String,
        delayMs: Long,
    ): DecodedSubtitle? {
        val out = SolinaCore.call(
            SolinaCore.OP_SUBTITLE,
            CoreWriter().bytes(bytes).bool(persianLetters).string(mimeType).i64(delayMs).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val wasUtf8 = r.bool()
            DecodedSubtitle(text = r.string(), wasUtf8 = wasUtf8)
        }.getOrNull()
    }

    // -- Text: M3U ----------------------------------------------------------

    class M3uResolution(
        val playlistId: String?,
        val resolvedIndices: List<Int>,
        val unresolved: List<String>,
        val ambiguous: List<String>,
    )

    fun parseM3u(content: String, songKeys: List<Pair<String, String>>): M3uResolution? {
        val writer = CoreWriter().string(content).i32(songKeys.size)
        songKeys.forEach { (path, uri) -> writer.string(path).string(uri) }
        val out = SolinaCore.call(SolinaCore.OP_M3U_PARSE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            M3uResolution(
                playlistId = r.optString(),
                resolvedIndices = List(r.count()) { r.i32() },
                unresolved = List(r.count()) { r.string() },
                ambiguous = List(r.count()) { r.string() },
            )
        }.getOrNull()
    }

    fun generateM3u(
        playlistId: String,
        entries: List<Triple<Long, Pair<String, String>, String>>,
    ): String? {
        val writer = CoreWriter().string(playlistId).i32(entries.size)
        entries.forEach { (durationMs, artistTitle, location) ->
            writer.i64(durationMs).string(artistTitle.first)
                .string(artistTitle.second).string(location)
        }
        val out = SolinaCore.call(SolinaCore.OP_M3U_GENERATE, writer.build()) ?: return null
        return runCatching { CoreReader(out).string() }.getOrNull()
    }

    // -- Metadata -----------------------------------------------------------

    class TagFields(
        val container: Int,
        val title: String?,
        val artist: String?,
        val album: String?,
        val albumArtist: String?,
        val genre: String?,
        val year: String?,
        val track: String?,
        val disc: String?,
        val composer: String?,
        val lyrics: String?,
    )

    /** Container code: 0 unknown, 1 mp3, 2 flac, 3 ogg-vorbis, 4 ogg-opus, 5 mp4, 6 wav. */
    fun detectContainer(bytes: ByteArray): Int? {
        val out = SolinaCore.call(
            SolinaCore.OP_METADATA,
            CoreWriter().bytes(bytes).build(),
        ) ?: return null
        return runCatching { CoreReader(out).u8() }.getOrNull()
    }

    fun parseTags(bytes: ByteArray): TagFields? {
        val out = SolinaCore.call(
            SolinaCore.OP_METADATA,
            CoreWriter().bytes(bytes).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val container = r.u8()
            if (!r.bool()) return@runCatching null
            TagFields(
                container = container,
                title = r.optString(),
                artist = r.optString(),
                album = r.optString(),
                albumArtist = r.optString(),
                genre = r.optString(),
                year = r.optString(),
                track = r.optString(),
                disc = r.optString(),
                composer = r.optString(),
                lyrics = r.optString(),
            )
        }.getOrNull()
    }

    // -- Sort / search ------------------------------------------------------

    /** kind: 0 sort key, 1 search text, 2 folder key, 3 file-name key. */
    fun sortBatch(kind: Int, values: List<String?>): List<String>? {
        val writer = CoreWriter().u8(kind).i32(values.size)
        values.forEach { writer.optString(it) }
        val out = SolinaCore.call(SolinaCore.OP_SORT_BATCH, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count()) { r.string() }
        }.getOrNull()?.takeIf { it.size == values.size }
    }

    fun sortKey(value: String?): String? = sortBatch(0, listOf(value))?.firstOrNull()

    fun searchRank(query: String, candidates: List<String>): List<Pair<Int, Int>>? {
        val writer = CoreWriter().string(query).i32(candidates.size)
        candidates.forEach { writer.string(it) }
        val out = SolinaCore.call(SolinaCore.OP_SEARCH_RANK, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(20_000)) { r.i32() to r.i32() }
        }.getOrNull()
    }

    // -- Backup -------------------------------------------------------------

    fun backupFormat(header: ByteArray): Int? {
        val out = SolinaCore.call(
            SolinaCore.OP_BACKUP_DETECT,
            CoreWriter().bytes(header).build(),
        ) ?: return null
        return runCatching { CoreReader(out).u8() }.getOrNull()
    }

    fun sha256Hex(data: ByteArray): String? {
        val out = SolinaCore.call(
            SolinaCore.OP_SHA256,
            CoreWriter().u8(0).bytes(data).build(),
        ) ?: return null
        return runCatching { CoreReader(out).string() }.getOrNull()
    }

    fun verifyChecksum(payload: ByteArray, expected: String): Boolean? {
        val out = SolinaCore.call(
            SolinaCore.OP_SHA256,
            CoreWriter().u8(1).bytes(payload).string(expected).build(),
        ) ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    class ManifestIssue(
        val code: String,
        val message: String,
        val module: String?,
        val warning: Boolean,
    )

    fun validateManifest(
        schemaVersion: Long,
        createdAtMs: Long,
        nowMs: Long,
        moduleKeys: List<String>,
        knownKeys: List<String>,
        minVersion: Long,
        currentVersion: Long,
    ): List<ManifestIssue>? {
        val writer = CoreWriter()
            .i64(schemaVersion).i64(createdAtMs).i64(nowMs)
            .i64(minVersion).i64(currentVersion)
            .i32(moduleKeys.size)
        moduleKeys.forEach { writer.string(it) }
        writer.i32(knownKeys.size)
        knownKeys.forEach { writer.string(it) }
        val out = SolinaCore.call(SolinaCore.OP_MANIFEST_VALIDATE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(10_000)) {
                ManifestIssue(r.string(), r.string(), r.optString(), r.bool())
            }
        }.getOrNull()
    }

    class ZipScan(
        val entries: List<Triple<String, Long, Long>>,
        val issues: List<String>,
    )

    fun scanZip(bytes: ByteArray): ZipScan? {
        val out = SolinaCore.call(
            SolinaCore.OP_ZIP_SCAN,
            CoreWriter().bytes(bytes).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (!r.bool()) return@runCatching null
            val entries = List(r.count(10_000)) { Triple(r.string(), r.i64(), r.i64()) }
            val issues = List(r.count(10_000)) { r.string() }
            ZipScan(entries, issues)
        }.getOrNull()
    }

    fun validateModulePayload(moduleKey: String, payload: String): List<String>? {
        val out = SolinaCore.call(
            SolinaCore.OP_MODULE_PAYLOAD_VALIDATE,
            CoreWriter().string(moduleKey).string(payload).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(10_000)) { r.string() }
        }.getOrNull()
    }

    // -- Audio helpers ------------------------------------------------------

    fun crossfadeGains(progress: Double, curve: Int = 0): Pair<Double, Double>? {
        val out = SolinaCore.call(
            SolinaCore.OP_CROSSFADE_GAINS,
            CoreWriter().f64(progress).u8(curve).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            r.f64() to r.f64()
        }.getOrNull()
    }

    fun waveformPeaks(samples: FloatArray, buckets: Int): FloatArray? {
        val writer = CoreWriter().i32(buckets).i32(samples.size)
        samples.forEach { writer.i32(it.toRawBits()) }
        val out = SolinaCore.call(SolinaCore.OP_WAVEFORM, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            FloatArray(r.count(4096)) { Float.fromBits(r.i32()) }
        }.getOrNull()
    }

    // -- Text wave 2: romanization / TTML / lyrics matching -----------------

    fun romanizeLine(text: String): String? {
        val out = SolinaCore.call(
            SolinaCore.OP_ROMANIZE,
            CoreWriter().string(text).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            r.u8() // script code, informational
            r.optString()
        }.getOrNull()
    }

    fun ttmlToLrc(ttml: String): String? {
        val out = SolinaCore.call(
            SolinaCore.OP_TTML,
            CoreWriter().string(ttml).build(),
        ) ?: return null
        return runCatching { CoreReader(out).optString() }.getOrNull()
    }

    fun lyricsMatchScore(
        queryTitle: String,
        queryArtist: String,
        candidateTitle: String,
        candidateArtist: String,
    ): Int? {
        val out = SolinaCore.call(
            SolinaCore.OP_LYRICS_MATCH,
            CoreWriter().string(queryTitle).string(queryArtist)
                .string(candidateTitle).string(candidateArtist).build(),
        ) ?: return null
        return runCatching { CoreReader(out).i32() }.getOrNull()
    }

    // -- Playlist intent / genre taxonomy -----------------------------------

    class PlaylistIntent(
        val genres: List<String>,
        val moods: List<String>,
        val keywords: List<String>,
        val decades: List<Int>,
        val minYear: Int?,
        val maxYear: Int?,
        val energy: Int?,
        val language: String?,
    )

    fun parseIntent(query: String): PlaylistIntent? {
        val out = SolinaCore.call(
            SolinaCore.OP_INTENT,
            CoreWriter().string(query).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            fun strings() = List(r.count(1_000)) { r.string() }
            val genres = strings()
            val moods = strings()
            val keywords = strings()
            val decades = List(r.count(100)) { r.i32() }
            fun optInt(): Int? {
                val present = r.bool()
                val value = r.i32()
                return if (present) value else null
            }
            PlaylistIntent(
                genres = genres,
                moods = moods,
                keywords = keywords,
                decades = decades,
                minYear = optInt(),
                maxYear = optInt(),
                energy = optInt(),
                language = r.optString(),
            )
        }.getOrNull()
    }

    fun normalizeGenre(value: String): String? {
        val out = SolinaCore.call(
            SolinaCore.OP_GENRE,
            CoreWriter().u8(0).string(value).build(),
        ) ?: return null
        return runCatching { CoreReader(out).optString() }.getOrNull()
    }

    /** Genre energy 0..100, or null when unrecognized / native unavailable. */
    fun genreEnergy(value: String): Int? {
        val out = SolinaCore.call(
            SolinaCore.OP_GENRE,
            CoreWriter().u8(3).string(value).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (r.bool()) r.i32() else null
        }.getOrNull()
    }

    // -- Backup wave 2 --------------------------------------------------------

    fun validateModuleDetailed(moduleKey: String, payload: String): List<String>? {
        val out = SolinaCore.call(
            SolinaCore.OP_MODULE_DETAILED,
            CoreWriter().string(moduleKey).string(payload).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(10_000)) { r.string() }
        }.getOrNull()
    }

    fun sanitizeContent(value: String, url: Boolean = false): String? {
        val out = SolinaCore.call(
            SolinaCore.OP_SANITIZE,
            CoreWriter().u8(if (url) 1 else 0).string(value).build(),
        ) ?: return null
        return runCatching { CoreReader(out).string() }.getOrNull()
    }

    fun restorePlan(moduleKeys: List<String>, selected: List<String>): List<String>? {
        val writer = CoreWriter().i32(moduleKeys.size)
        moduleKeys.forEach { writer.string(it) }
        writer.i32(selected.size)
        selected.forEach { writer.string(it) }
        val out = SolinaCore.call(SolinaCore.OP_RESTORE_PLAN, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(10_000)) { r.string() }
        }.getOrNull()
    }

    fun legacyModules(payload: String): List<Pair<String, String>>? {
        val out = SolinaCore.call(
            SolinaCore.OP_LEGACY_MODULES,
            CoreWriter().string(payload).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(10_000)) { r.string() to r.string() }
        }.getOrNull()
    }
}
