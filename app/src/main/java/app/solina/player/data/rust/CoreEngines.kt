package app.solina.player.data.rust

import app.solina.player.data.model.BackgroundVocals
import app.solina.player.data.model.Lyrics
import app.solina.player.data.model.SyncedLine
import app.solina.player.data.model.SyncedWord
import app.solina.player.data.DailyMixManager
import app.solina.player.data.model.Song
import app.solina.player.data.playlist.nlp.ConceptTable
import app.solina.player.data.playlist.nlp.ConceptWeights
import app.solina.player.data.playlist.nlp.ContentSimilarityWeights
import app.solina.player.data.playlist.nlp.GenreFamily
import app.solina.player.data.playlist.nlp.GenreTaxonomy
import app.solina.player.data.playlist.nlp.IndexedSong
import app.solina.player.data.playlist.nlp.MixContext
import app.solina.player.data.playlist.nlp.MixMoment
import app.solina.player.data.playlist.nlp.MixSuggestion
import app.solina.player.data.playlist.nlp.MixSuggestionPlays
import app.solina.player.data.playlist.nlp.MixWeights
import app.solina.player.data.playlist.nlp.MoodProfile
import app.solina.player.data.playlist.nlp.OfflineMixRanker
import app.solina.player.data.playlist.nlp.PlaylistIntentEngine
import app.solina.player.data.playlist.nlp.SongVibe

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

    // -- Mix: playlist intent / DailyMix / smart selection (ops 24-30) -------
    //
    // One batched stateless call per operation; the Rust engine rebuilds its
    // index from the serialized library each time (no stateful native index,
    // never per-candidate JNI). Libraries larger than [MIX_MAX_LIBRARY_SONGS]
    // are truncated to their first songs in library order before sending:
    // selection then covers that prefix only. That cap is the documented
    // behaviour for very large libraries, chosen so payload and native
    // memory stay bounded instead of growing without limit.

    /** Hard cap on songs sent to a mix op; see the section comment above. */
    const val MIX_MAX_LIBRARY_SONGS = 60_000

    private fun CoreWriter.mixSongs(songs: List<Song>): CoreWriter {
        val capped = if (songs.size > MIX_MAX_LIBRARY_SONGS) {
            songs.subList(0, MIX_MAX_LIBRARY_SONGS)
        } else {
            songs
        }
        i32(capped.size)
        for (song in capped) {
            string(song.id)
            string(song.title)
            string(song.artist)
            string(song.displayArtist)
            string(song.primaryArtist.name)
            optString(song.artists.firstOrNull { it.isPrimary }?.name)
            i32(song.artists.size)
            for (artist in song.artists) string(artist.name)
            string(song.album)
            optString(song.genre)
            i32(song.year)
            i64(song.duration)
            i64(song.dateAdded)
            bool(song.isFavorite)
            i64(song.artistId)
        }
        return this
    }

    private fun CoreWriter.mixStrings(values: Collection<String>): CoreWriter {
        i32(values.size)
        for (value in values) string(value)
        return this
    }

    private fun CoreWriter.mixEngagements(
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
    ): CoreWriter {
        i32(engagements.size)
        for ((id, stats) in engagements) {
            string(id)
            i32(stats.playCount)
            i64(stats.totalPlayDurationMs)
            i64(stats.lastPlayedTimestamp)
        }
        return this
    }

    private fun CoreWriter.mixStringMap(map: Map<String, String>): CoreWriter {
        i32(map.size)
        for ((key, value) in map) {
            string(key)
            string(value)
        }
        return this
    }

    private fun CoreWriter.mixConcepts(concepts: ConceptTable): CoreWriter {
        val entries = concepts.entriesSnapshot
        i32(entries.size)
        for ((stem, weights) in entries) {
            string(stem)
            i32(weights.families.size)
            for ((family, weight) in weights.families) {
                u8(family.ordinal)
                f64(weight)
            }
            i32(weights.moods.size)
            for ((mood, weight) in weights.moods) {
                u8(mood.ordinal)
                f64(weight)
            }
        }
        return this
    }

    private fun CoreWriter.mixContext(context: MixContext): CoreWriter {
        mixStrings(context.seedIds)
        i32(context.playlists.size)
        for (playlist in context.playlists) mixStrings(playlist)
        mixStrings(context.recentMixIds)
        i64(context.nowMs)
        return this
    }

    private fun CoreWriter.mixWeights(weights: MixWeights): CoreWriter {
        f64(weights.favorite); f64(weights.familiarity); f64(weights.listeningQuality)
        f64(weights.artistTaste); f64(weights.genreTaste); f64(weights.discovery)
        f64(weights.playlistAffinity); f64(weights.seedSimilarity)
        f64(weights.recentlyPlayed); f64(weights.recentlyGenerated); f64(weights.jitter)
        f64(weights.artistRepeat); f64(weights.albumRepeat); f64(weights.genreRepeat)
        f64(weights.transition)
        i32(weights.poolSize); i32(weights.maxTracks)
        f64(weights.recencyHalfLifeHours)
        i32(weights.maxSeeds); f64(weights.minimumSeedSimilarity)
        f64(weights.familiaritySaturationPlays); f64(weights.qualityPriorSessions)
        val similarity = weights.similarity
        f64(similarity.artist); f64(similarity.album); f64(similarity.genre)
        f64(similarity.genreFamily); f64(similarity.year); f64(similarity.tempo)
        f64(similarity.vibe); f64(similarity.yearScale); f64(similarity.bpmScale)
        return this
    }

    private fun CoreWriter.mixBpm(bpm: Map<String, Float>): CoreWriter {
        i32(bpm.size)
        for ((id, value) in bpm) {
            string(id)
            f64(value.toDouble())
        }
        return this
    }

    private fun CoreWriter.mixVibes(vibes: Map<String, SongVibe>): CoreWriter {
        i32(vibes.size)
        for ((id, vibe) in vibes) {
            string(id)
            f64(vibe.energy.toDouble()); f64(vibe.brightness.toDouble())
            f64(vibe.dynamics.toDouble()); f64(vibe.percussiveness.toDouble())
        }
        return this
    }

    private fun CoreReader.mixStrings(cap: Int = 500_000): List<String> =
        List(count(cap)) { string() }

    private fun CoreReader.mixGenreEntry(): GenreTaxonomy.Entry = GenreTaxonomy.Entry(
        family = GenreFamily.entries[u8()],
        energy = f64(),
        songAliases = mixStrings(1_000),
        queryAliases = mixStrings(1_000),
    )

    private fun CoreWriter.mixGenreEntry(entry: GenreTaxonomy.Entry): CoreWriter {
        u8(entry.family.ordinal)
        f64(entry.energy)
        mixStrings(entry.songAliases)
        mixStrings(entry.queryAliases)
        return this
    }

    private fun mixUtility(mode: Int, write: CoreWriter.() -> Unit): ByteArray? {
        val writer = CoreWriter().u8(mode)
        writer.write()
        return SolinaCore.call(SolinaCore.OP_MIX_UTILITY, writer.build())
    }

    fun mixNormalize(values: List<String>): List<String>? {
        val out = mixUtility(0) { mixStrings(values) } ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    fun mixTokenize(value: String): List<String>? {
        val out = mixUtility(1) { string(value) } ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    fun mixStemBatch(values: List<String>): List<String>? {
        val out = mixUtility(2) { mixStrings(values) } ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    fun mixStemTokens(value: String): List<String>? {
        val out = mixUtility(3) { string(value) } ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    /** Null means "no taxonomy entry" or native failure; both read as unknown genre. */
    fun mixGenreResolve(value: String): GenreTaxonomy.Entry? {
        val out = mixUtility(4) { string(value) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (r.bool()) r.mixGenreEntry() else null
        }.getOrNull()
    }

    fun mixQueryGenres(stems: Set<String>, query: String): List<GenreTaxonomy.Entry>? {
        val out = mixUtility(5) { mixStrings(stems); string(query) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(1_000)) { r.mixGenreEntry() }
        }.getOrNull()
    }

    fun mixMatchesGenre(genre: String, entry: GenreTaxonomy.Entry): Boolean? {
        val out = mixUtility(6) { string(genre); mixGenreEntry(entry) } ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    fun mixContainsPhrase(text: String, phrase: String): Boolean? {
        val out = mixUtility(7) { string(text); string(phrase) } ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    fun mixMaskPhrase(text: String, phrase: String): String? {
        val out = mixUtility(8) { string(text); string(phrase) } ?: return null
        return runCatching { CoreReader(out).string() }.getOrNull()
    }

    fun mixQueryFamilies(stems: Set<String>, query: String): List<GenreFamily>? {
        val out = mixUtility(9) { mixStrings(stems); string(query) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(100)) { GenreFamily.entries[r.u8()] }
        }.getOrNull()
    }

    fun mixMoodMatchStrength(mood: MoodProfile, stems: Set<String>, query: String): Double? {
        val out = mixUtility(10) { u8(mood.ordinal); mixStrings(stems); string(query) }
            ?: return null
        return runCatching { CoreReader(out).f64() }.getOrNull()
    }

    fun mixMoodMatchesGenre(mood: MoodProfile, genre: String): Boolean? {
        val out = mixUtility(11) { u8(mood.ordinal); string(genre) } ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    /** [which]: 0 stop words, 1 negation cues, 2 similarity phrases. */
    fun mixLexicon(which: Int): List<String>? {
        val out = mixUtility(12) { u8(which) } ?: return null
        return runCatching { CoreReader(out).mixStrings(10_000) }.getOrNull()
    }

    fun mixSpelledDecades(): Map<String, Int>? {
        val out = mixUtility(12) { u8(3) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(1_000)) { r.string() to r.i32() }.toMap()
        }.getOrNull()
    }

    fun mixParseConcepts(lines: List<String>): Map<String, ConceptWeights>? {
        val out = mixUtility(13) { mixStrings(lines) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(200_000)) {
                val stem = r.string()
                val families = List(r.count(100)) {
                    GenreFamily.entries[r.u8()] to r.f64()
                }.toMap()
                val moods = List(r.count(100)) {
                    MoodProfile.entries[r.u8()] to r.f64()
                }.toMap()
                stem to ConceptWeights(families, moods)
            }.toMap()
        }.getOrNull()
    }

    fun mixParseArtistGenres(
        lines: List<String>,
        wanted: Set<String>?,
    ): Map<String, String>? {
        val out = mixUtility(14) {
            mixStrings(lines)
            bool(wanted != null)
            if (wanted != null) mixStrings(wanted)
        } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(200_000)) { r.string() to r.string() }.toMap()
        }.getOrNull()
    }

    /** Null means "no representative" or native failure; both read as unknown. */
    fun mixArtistGenreRepresentative(genres: List<String>): String? {
        val out = mixUtility(15) { mixStrings(genres) } ?: return null
        return runCatching { CoreReader(out).optString() }.getOrNull()
    }

    fun mixMoments(hour: Int, dayOfWeek: Int): List<MixMoment>? {
        val out = mixUtility(16) { i32(hour); i32(dayOfWeek) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(100)) { MixMoment.entries[r.u8()] }
        }.getOrNull()
    }

    fun mixDistributeSizes(total: Int): List<Int>? {
        val out = mixUtility(17) { i32(total) } ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(100)) { r.i32() }
        }.getOrNull()
    }

    fun mixIdf(df: Int?, documentCount: Int, termWeight: Boolean): Double? {
        val out = mixUtility(18) {
            u8(if (termWeight) 1 else 0)
            bool(df != null)
            if (df != null) i32(df)
            i32(documentCount)
        } ?: return null
        return runCatching { CoreReader(out).f64() }.getOrNull()
    }

    fun mixArtistKeys(primaryNames: List<String>): List<String>? {
        val out = mixUtility(19) { mixStrings(primaryNames) } ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    fun mixSimilarity(
        a: IndexedSong,
        b: IndexedSong,
        bpm: Map<String, Float>,
        vibes: Map<String, SongVibe>,
        weights: ContentSimilarityWeights,
    ): Double? {
        fun CoreWriter.fields(song: IndexedSong) {
            string(song.song.id)
            string(song.artistKey)
            string(song.albumKey)
            mixStrings(song.genreStems)
            bool(song.genreFamily != null)
            song.genreFamily?.let { u8(it.ordinal) }
            i32(song.song.year)
        }
        val out = mixUtility(20) {
            fields(a)
            fields(b)
            mixBpm(bpm)
            mixVibes(vibes)
            f64(weights.artist); f64(weights.album); f64(weights.genre)
            f64(weights.genreFamily); f64(weights.year); f64(weights.tempo)
            f64(weights.vibe); f64(weights.yearScale); f64(weights.bpmScale)
        } ?: return null
        return runCatching { CoreReader(out).f64() }.getOrNull()
    }

    fun mixStemWord(value: String): String? {
        val out = mixUtility(21) { string(value) } ?: return null
        return runCatching { CoreReader(out).string() }.getOrNull()
    }

    // -- Mix: parse / generate / shortlist / rank -----------------------------

    fun mixParse(
        query: String,
        songs: List<Song>,
        artistGenres: Map<String, String>,
        concepts: ConceptTable,
    ): PlaylistIntentEngine.ParsedQuery? {
        val writer = CoreWriter().string(query)
        writer.mixSongs(songs)
        writer.mixStringMap(artistGenres)
        writer.mixConcepts(concepts)
        val out = SolinaCore.call(SolinaCore.OP_MIX_PARSE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val normalizedQuery = r.string()
            val contentStems = r.mixStrings().toSet()
            val termWeights = List(r.count(500_000)) { r.string() to r.f64() }.toMap()
            val yearRange = if (r.bool()) {
                val first = r.i32()
                first..r.i32()
            } else {
                null
            }
            val matchedGenreStems = r.mixStrings().toSet()
            val moods = List(r.count(100)) { MoodProfile.entries[r.u8()] }.toSet()
            val targetBpm = if (r.bool()) r.f64().toFloat() else null
            val moodStrengths = List(r.count(100)) {
                MoodProfile.entries[r.u8()] to r.f64()
            }.toMap()
            val negatedStems = r.mixStrings().toSet()
            val lexicalNegatedStems = r.mixStrings().toSet()
            val similarToArtist = r.optString()
            val similarSeedGenreStems = r.mixStrings().toSet()
            val queryGenreFamilies = List(r.count(100)) {
                GenreFamily.entries[r.u8()]
            }.toSet()
            val requiredArtists = r.mixStrings().toSet()
            val excludedArtists = r.mixStrings().toSet()
            val requiredGenres = List(r.count(1_000)) { r.mixGenreEntry() }.toSet()
            val excludedGenres = List(r.count(1_000)) { r.mixGenreEntry() }.toSet()
            val requiredGenreTags = r.mixStrings().toSet()
            val excludedYearRanges = List(r.count(1_000)) {
                val first = r.i32()
                first..r.i32()
            }
            val strictSelection = r.bool()
            val requiredTextStems = r.mixStrings().toSet()
            val requiredMoods = List(r.count(100)) { MoodProfile.entries[r.u8()] }.toSet()
            val requiresMeasuredBpm = r.bool()
            PlaylistIntentEngine.ParsedQuery(
                normalizedQuery = normalizedQuery,
                contentStems = contentStems,
                termWeights = termWeights,
                yearRange = yearRange,
                matchedGenreStems = matchedGenreStems,
                moods = moods,
                targetBpm = targetBpm,
                moodStrengths = moodStrengths,
                negatedStems = negatedStems,
                lexicalNegatedStems = lexicalNegatedStems,
                similarToArtist = similarToArtist,
                similarSeedGenreStems = similarSeedGenreStems,
                queryGenreFamilies = queryGenreFamilies,
                requiredArtists = requiredArtists,
                excludedArtists = excludedArtists,
                requiredGenres = requiredGenres,
                excludedGenres = excludedGenres,
                requiredGenreTags = requiredGenreTags,
                excludedYearRanges = excludedYearRanges,
                strictSelection = strictSelection,
                requiredTextStems = requiredTextStems,
                requiredMoods = requiredMoods,
                requiresMeasuredBpm = requiresMeasuredBpm,
            )
        }.getOrNull()
    }

    private fun mixGenerateWriter(
        mode: Int,
        query: String,
        minLength: Int,
        maxLength: Int,
        seed: Long,
        songs: List<Song>,
        artistGenres: Map<String, String>,
        concepts: ConceptTable,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        bpm: Map<String, Float>,
        vibes: Map<String, SongVibe>,
        context: MixContext,
        weights: MixWeights,
    ): CoreWriter {
        val writer = CoreWriter().u8(mode).string(query)
            .i32(minLength).i32(maxLength).i64(seed)
        writer.mixSongs(songs)
        writer.mixStringMap(artistGenres)
        writer.mixConcepts(concepts)
        writer.mixEngagements(engagements)
        writer.mixBpm(bpm)
        writer.mixVibes(vibes)
        writer.mixContext(context)
        writer.mixWeights(weights)
        return writer
    }

    fun mixGenerate(
        query: String,
        minLength: Int,
        maxLength: Int,
        seed: Long,
        songs: List<Song>,
        artistGenres: Map<String, String>,
        concepts: ConceptTable,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        bpm: Map<String, Float>,
        vibes: Map<String, SongVibe>,
        context: MixContext,
        weights: MixWeights,
    ): List<String>? {
        val writer = mixGenerateWriter(
            0, query, minLength, maxLength, seed, songs, artistGenres, concepts,
            engagements, bpm, vibes, context, weights,
        )
        val out = SolinaCore.call(SolinaCore.OP_MIX_GENERATE, writer.build()) ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }

    class MixShortlistData(
        val candidates: List<Pair<String, Double>>,
        val seedIds: List<String>,
        val targetSize: Int,
        /** XorWow state after shortlisting, so rank continues the same stream. */
        val rngState: IntArray,
    )

    /** Null means "no shortlist" (empty library) or native failure. */
    fun mixShortlist(
        query: String,
        minLength: Int,
        maxLength: Int,
        seed: Long,
        songs: List<Song>,
        artistGenres: Map<String, String>,
        concepts: ConceptTable,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        bpm: Map<String, Float>,
        vibes: Map<String, SongVibe>,
        context: MixContext,
        weights: MixWeights,
    ): MixShortlistData? {
        val writer = mixGenerateWriter(
            1, query, minLength, maxLength, seed, songs, artistGenres, concepts,
            engagements, bpm, vibes, context, weights,
        )
        val out = SolinaCore.call(SolinaCore.OP_MIX_GENERATE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (!r.bool()) {
                null
            } else {
                MixShortlistData(
                    candidates = List(r.count(500_000)) { r.string() to r.f64() },
                    seedIds = r.mixStrings(),
                    targetSize = r.i32(),
                    rngState = IntArray(6) { r.i32() },
                )
            }
        }.getOrNull()
    }

    class MixRankData(
        val ids: List<String>,
        val factors: List<Pair<String, OfflineMixRanker.Factors>>,
    )

    fun mixRank(
        songs: List<Song>,
        artistGenres: Map<String, String>,
        candidates: List<Pair<String, Double>>,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        count: Int,
        seed: Long,
        rngState: IntArray?,
        bpm: Map<String, Float>,
        vibes: Map<String, SongVibe>,
        context: MixContext,
        weights: MixWeights,
        explain: Boolean,
    ): MixRankData? {
        val writer = CoreWriter()
        writer.mixSongs(songs)
        writer.mixStringMap(artistGenres)
        writer.i32(candidates.size)
        for ((id, relevance) in candidates) {
            writer.string(id)
            writer.f64(relevance)
        }
        writer.mixEngagements(engagements)
        writer.i32(count)
        writer.i64(seed)
        writer.bool(rngState != null)
        rngState?.forEach { writer.i32(it) }
        writer.mixBpm(bpm)
        writer.mixVibes(vibes)
        writer.mixContext(context)
        writer.mixWeights(weights)
        writer.bool(explain)
        val out = SolinaCore.call(SolinaCore.OP_MIX_RANK, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val ids = r.mixStrings()
            val factors = List(r.count(500_000)) {
                val id = r.string()
                id to OfflineMixRanker.Factors(
                    relevance = r.f64(),
                    taste = r.f64(),
                    discovery = r.f64(),
                    playlist = r.f64(),
                    seed = r.f64(),
                    recency = r.f64(),
                    freshness = r.f64(),
                )
            }
            MixRankData(ids, factors)
        }.getOrNull()
    }

    // -- Mix: library index ----------------------------------------------------

    class MixIndexedFields(
        val id: String,
        val titleStems: Set<String>,
        val artistStems: Set<String>,
        val albumStems: Set<String>,
        val genreStems: Set<String>,
        val normalizedArtist: String,
        val normalizedGenre: String,
        val inferredGenre: String,
        val hasRecognizedGenre: Boolean,
        val evidenceGenre: String,
        val genreFamily: GenreFamily?,
        val genreEnergy: Double?,
        val genreMoods: Set<MoodProfile>,
        val normalizedTitle: String,
        val normalizedAlbum: String,
        val artistKey: String,
        val artistNames: Set<String>,
        val albumKey: String,
        val recordingKey: String,
    )

    class MixIndexData(
        val documentCount: Int,
        val knownGenres: List<String>,
        val knownGenreStems: Set<String>,
        val songs: List<MixIndexedFields>,
        val documentFrequency: Map<String, Int>,
    )

    fun mixIndexBuild(
        songs: List<Song>,
        artistGenres: Map<String, String>,
    ): MixIndexData? {
        val writer = CoreWriter()
        writer.mixSongs(songs)
        writer.mixStringMap(artistGenres)
        val out = SolinaCore.call(SolinaCore.OP_MIX_INDEX, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val documentCount = r.i32()
            val knownGenres = r.mixStrings()
            val knownGenreStems = r.mixStrings().toSet()
            val fields = List(r.count(MIX_MAX_LIBRARY_SONGS)) {
                MixIndexedFields(
                    id = r.string(),
                    titleStems = r.mixStrings(100_000).toSet(),
                    artistStems = r.mixStrings(100_000).toSet(),
                    albumStems = r.mixStrings(100_000).toSet(),
                    genreStems = r.mixStrings(100_000).toSet(),
                    normalizedArtist = r.string(),
                    normalizedGenre = r.string(),
                    inferredGenre = r.string(),
                    hasRecognizedGenre = r.bool(),
                    evidenceGenre = r.string(),
                    genreFamily = if (r.bool()) GenreFamily.entries[r.u8()] else null,
                    genreEnergy = if (r.bool()) r.f64() else null,
                    genreMoods = List(r.count(100)) {
                        MoodProfile.entries[r.u8()]
                    }.toSet(),
                    normalizedTitle = r.string(),
                    normalizedAlbum = r.string(),
                    artistKey = r.string(),
                    artistNames = r.mixStrings(1_000).toSet(),
                    albumKey = r.string(),
                    recordingKey = r.string(),
                )
            }
            val documentFrequency = List(r.count(2_000_000)) {
                r.string() to r.i32()
            }.toMap()
            MixIndexData(
                documentCount, knownGenres, knownGenreStems, fields, documentFrequency,
            )
        }.getOrNull()
    }

    // -- Mix: suggestions -------------------------------------------------------

    private fun CoreReader.mixSuggestion(): MixSuggestion = when (u8()) {
        0 -> MixSuggestion.Recent(string())
        1 -> MixSuggestion.Artist(string(), bool())
        2 -> MixSuggestion.Genre(string())
        3 -> MixSuggestion.DecadeGenre(i32(), string())
        else -> MixSuggestion.Moment(MixMoment.entries[u8()])
    }

    private fun CoreWriter.mixSuggestBase(
        songs: List<Song>,
        plays: Map<String, MixSuggestionPlays>,
        recentRequests: List<String>,
        nowMs: Long,
        year: Int,
        dayOfYear: Int,
        hour: Int,
        dayOfWeek: Int,
    ): CoreWriter {
        mixSongs(songs)
        i32(plays.size)
        for ((id, play) in plays) {
            string(id)
            i32(play.playCount)
            i64(play.lastPlayedMs)
        }
        mixStrings(recentRequests)
        i64(nowMs)
        i32(year); i32(dayOfYear); i32(hour); i32(dayOfWeek)
        return this
    }

    fun mixSuggestCandidates(
        songs: List<Song>,
        plays: Map<String, MixSuggestionPlays>,
        recentRequests: List<String>,
        nowMs: Long,
        year: Int,
        dayOfYear: Int,
        hour: Int,
        dayOfWeek: Int,
    ): Pair<List<MixSuggestion>, List<MixSuggestion>>? {
        val writer = CoreWriter().u8(0)
        writer.mixSuggestBase(songs, plays, recentRequests, nowMs, year, dayOfYear, hour, dayOfWeek)
        val out = SolinaCore.call(SolinaCore.OP_MIX_SUGGEST, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val primary = List(r.count(1_000)) { r.mixSuggestion() }
            val spare = List(r.count(1_000)) { r.mixSuggestion() }
            primary to spare
        }.getOrNull()
    }

    /**
     * Production suggestions: candidate generation and the canMix probes run
     * inside one native call. [momentTexts] are the localized request texts
     * in [MixMoment] order; [decadeLabels]/[decadeTemplate] render a
     * decade-genre request the way the UI does (`%1$s` decade, `%2$s` genre).
     */
    fun mixSuggestWithProbes(
        songs: List<Song>,
        plays: Map<String, MixSuggestionPlays>,
        recentRequests: List<String>,
        nowMs: Long,
        year: Int,
        dayOfYear: Int,
        hour: Int,
        dayOfWeek: Int,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        artistGenres: Map<String, String>,
        concepts: ConceptTable,
        momentTexts: List<String>,
        decadeLabels: List<String>,
        decadeTemplate: String,
    ): List<List<MixSuggestion>>? {
        val writer = CoreWriter().u8(1)
        writer.mixSuggestBase(songs, plays, recentRequests, nowMs, year, dayOfYear, hour, dayOfWeek)
        writer.mixEngagements(engagements)
        writer.mixStringMap(artistGenres)
        writer.mixConcepts(concepts)
        writer.mixStrings(momentTexts)
        writer.mixStrings(decadeLabels)
        writer.string(decadeTemplate)
        val out = SolinaCore.call(SolinaCore.OP_MIX_SUGGEST, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(100)) {
                List(r.count(100)) { r.mixSuggestion() }
            }
        }.getOrNull()
    }

    // -- Mix: DailyMix / YourMix / smart playlist ------------------------------

    /**
     * [mode]: 0 DailyMix, 1 YourMix. Returns indices into [songs] as sent
     * (the first [MIX_MAX_LIBRARY_SONGS] songs), in selection order.
     */
    fun mixDailyYour(
        mode: Int,
        songs: List<Song>,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        favoriteIds: Set<String>,
        limit: Int,
        seed: Long,
        now: Long,
    ): List<Int>? {
        val writer = CoreWriter().u8(mode)
        writer.mixSongs(songs)
        writer.mixEngagements(engagements)
        writer.mixStrings(favoriteIds)
        writer.i32(limit)
        writer.i64(seed)
        writer.i64(now)
        writer.u8(0)
        val out = SolinaCore.call(SolinaCore.OP_MIX_SELECT, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(MIX_MAX_LIBRARY_SONGS)) { r.i32() }
        }.getOrNull()
    }

    fun mixSmartPlaylist(
        ruleOrdinal: Int,
        songs: List<Song>,
        engagements: Map<String, DailyMixManager.SongEngagementStats>,
        favoriteIds: Set<String>,
        limit: Int,
        now: Long,
    ): List<String>? {
        val writer = CoreWriter().u8(2)
        writer.mixSongs(songs)
        writer.mixEngagements(engagements)
        writer.mixStrings(favoriteIds)
        writer.i32(limit)
        writer.i64(0)
        writer.i64(now)
        writer.u8(ruleOrdinal)
        val out = SolinaCore.call(SolinaCore.OP_MIX_SELECT, writer.build()) ?: return null
        return runCatching { CoreReader(out).mixStrings() }.getOrNull()
    }
}
