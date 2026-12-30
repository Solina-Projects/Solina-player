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
import app.solina.player.data.jellyfin.model.JellyfinAlbum
import app.solina.player.data.jellyfin.model.JellyfinArtist
import app.solina.player.data.jellyfin.model.JellyfinLibrary
import app.solina.player.data.jellyfin.model.JellyfinPlaylist
import app.solina.player.data.jellyfin.model.JellyfinSong
import app.solina.player.data.navidrome.model.NavidromeAlbum
import app.solina.player.data.navidrome.model.NavidromeArtist
import app.solina.player.data.navidrome.model.NavidromeMusicFolder
import app.solina.player.data.navidrome.model.NavidromePlaylist
import app.solina.player.data.navidrome.model.NavidromeSong
import app.solina.player.data.playlist.nlp.OfflineMixRanker
import app.solina.player.data.playlist.nlp.PlaylistIntentEngine
import app.solina.player.data.playlist.nlp.SongVibe
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId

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

    /**
     * One metadata edit for [rewriteTagSegment]. Update tags are
     * 0 = keep, 1 = clear, 2 = set (with the value). A null/blank
     * [albumArtist] keeps the existing value; blank
     * composer/genre/lyrics/artist/album deletes the field; track 0 is
     * written as "0"; a null [disc] deletes. Custom field values of
     * null remove the field. Cover tag 2 carries [coverBytes] and
     * [coverMimeType].
     */
    class TagEdit(
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String?,
        val composer: String,
        val genre: String,
        val lyrics: String,
        val track: Int,
        val disc: Int?,
        val replayGainTrackTag: Int,
        val replayGainTrackValue: String?,
        val replayGainAlbumTag: Int,
        val replayGainAlbumValue: String?,
        val ratingTag: Int,
        val ratingValue: Int,
        val customFields: List<Pair<String, String?>>,
        val coverTag: Int,
        val coverBytes: ByteArray?,
        val coverMimeType: String,
    )

    /**
     * Rewrite only the tag segment of a file in Rust (see
     * `metadata_write.rs`): kind 1 = ID3v2 tag (empty segment creates a
     * fresh tag), 2 = FLAC metadata blocks, 3 = MP4 `moov` atom, with
     * [segmentOffset] the segment's byte offset in the file (needed for
     * MP4 chunk-offset shifting). Returns the new segment bytes, or
     * null when Rust refuses the structure — the caller then routes the
     * edit to the library writers, which remain the path for everything
     * Rust does not prove safe (WAV/OGG/AIFF/Opus, MP4 rating, unusual
     * structures). The caller streams the rest of the file unchanged
     * around the returned segment.
     */
    fun rewriteTagSegment(
        kind: Int,
        segment: ByteArray,
        segmentOffset: Long,
        edit: TagEdit,
    ): ByteArray? {
        val writer = CoreWriter()
            .u8(kind)
            .bytes(segment)
            .i64(segmentOffset)
            .string(edit.title)
            .string(edit.artist)
            .string(edit.album)
            .optString(edit.albumArtist)
            .string(edit.composer)
            .string(edit.genre)
            .string(edit.lyrics)
            .i32(edit.track)
            .i32(edit.disc ?: -1)
        fun writeUpdate(tag: Int, value: String?) {
            writer.u8(tag)
            if (tag == 2) writer.string(value ?: "")
        }
        writeUpdate(edit.replayGainTrackTag, edit.replayGainTrackValue)
        writeUpdate(edit.replayGainAlbumTag, edit.replayGainAlbumValue)
        writer.u8(edit.ratingTag)
        if (edit.ratingTag == 2) writer.u8(edit.ratingValue)
        writer.i32(edit.customFields.size)
        edit.customFields.forEach { (key, value) -> writer.string(key).optString(value) }
        writer.u8(edit.coverTag)
        if (edit.coverTag == 2) {
            writer.bytes(edit.coverBytes ?: ByteArray(0)).string(edit.coverMimeType)
        }
        val out = SolinaCore.call(SolinaCore.OP_METADATA_WRITE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (r.bool()) {
                r.bytes()
            } else {
                Timber.tag("CoreEngines").d("Rust metadata rewrite refused: %s", r.string())
                null
            }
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

    // -- Playback stats / recap ----------------------------------------------
    //
    // The Rust engine aggregates; Kotlin keeps bounds, timeline bucket
    // construction and labels, locale text, and per-song field resolution
    // (title/artist/album fallbacks, separated artists, split genres). Only
    // played songs are marshaled. Caps mirror stats.rs and sit far above
    // realistic history (730-day retention); exceeding one logs and returns
    // null so callers show empty stats instead of silently truncating.
    // Sanitizing is chunked, so unbounded backup imports still sanitize.

    const val STATS_MAX_EVENTS = 2_000_000
    const val STATS_MAX_SONGS = 500_000
    const val STATS_MAX_TRANSITIONS = 200_000
    const val STATS_MAX_BUCKETS = 10_000
    private const val STATS_SANITIZE_CHUNK = 20_000

    /** Zone offset transitions built from `ZoneId.rules` by the caller. */
    class ZoneOffsetTable(
        val initialOffsetSeconds: Int,
        /** `(epochMs, offsetSecondsAfter)` in chronological order. */
        val transitions: List<Pair<Long, Int>>,
    )

    /** [endOrTimestamp] is `endTimestamp ?: timestamp`, the only end value read. */
    class StatsEventIn(
        val songIndex: Int,
        val durationMs: Long,
        val endOrTimestamp: Long,
        val startTimestamp: Long?,
    )

    class StatsSongIn(
        val present: Boolean,
        val summaryTitle: String?,
        val summaryArtist: String,
        val recapTitle: String,
        val recapArtist: String,
        val albumKey: String,
        val albumId: Long,
        val albumNonBlank: Boolean,
        val year: Int,
        /** `(name, normalized key)`, never empty. */
        val artistNames: List<Pair<String, String>>,
        /** `(name, genre key)`, never empty. */
        val genres: List<Pair<String, String>>,
    )

    class StatsBucketIn(val startMs: Long, val endMs: Long, val inclusiveEnd: Boolean)

    class StatsSongEntry(val songIndex: Int, val totalDurationMs: Long, val playCount: Int)
    class StatsGenreEntry(
        val genre: String,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueArtists: Int,
    )

    class StatsArtistEntry(
        val artist: String,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueSongs: Int,
    )

    class StatsAlbumEntry(
        val album: String,
        val firstKnownSongIndex: Int,
        val totalDurationMs: Long,
        val playCount: Int,
        val uniqueSongs: Int,
    )

    class StatsDistributionBucket(
        val startMinute: Int,
        val endMinuteExclusive: Int,
        val totalDurationMs: Long,
    )

    class StatsDistributionDay(
        val epochDay: Long,
        val totalDurationMs: Long,
        val buckets: List<StatsDistributionBucket>,
    )

    class StatsDistribution(
        val maxBucketDurationMs: Long,
        val buckets: List<StatsDistributionBucket>,
        val days: List<StatsDistributionDay>,
    )

    class StatsSummaryOut(
        val totalDurationMs: Long,
        val totalPlayCount: Int,
        val uniqueSongs: Int,
        val averageDailyDurationMs: Long,
        val songs: List<StatsSongEntry>,
        val topGenres: List<StatsGenreEntry>,
        /** Per bucket index: `(totalDurationMs, playCount)`. */
        val timeline: List<Pair<Long, Int>>,
        val topArtists: List<StatsArtistEntry>,
        val topAlbums: List<StatsAlbumEntry>,
        val activeDays: Int,
        val longestStreakDays: Int,
        val totalSessions: Int,
        val averageSessionDurationMs: Long,
        val longestSessionDurationMs: Long,
        val averageSessionsPerDay: Double,
        val dayDistribution: StatsDistribution?,
        val peakTimelineIndex: Int,
        /** Java DayOfWeek value, 0 when there is no listening. */
        val peakDayOfWeek: Int,
        val peakDayDurationMs: Long,
    )

    class StatsRecapOut(
        val summary: StatsSummaryOut,
        val uniqueArtists: Int,
        val uniqueAlbums: Int,
        val hourlyDurationsMs: LongArray,
        val personalityOrdinal: Int,
        val favoriteDayOfWeek: Int,
        val biggestDayEpochDay: Long?,
        val biggestDayDurationMs: Long,
        val firstSongIndex: Int,
        val topDecade: Int?,
        val topDecadeShare: Float,
    )

    class StatsPrepareOut(
        val hasSpans: Boolean,
        val minSpanStartMs: Long,
        val maxSpanEndMs: Long,
        val effectiveStartMs: Long?,
    )

    private fun statsCapsOk(
        events: List<StatsEventIn>,
        songs: List<StatsSongIn> = emptyList(),
        table: ZoneOffsetTable? = null,
        buckets: List<StatsBucketIn> = emptyList(),
    ): Boolean {
        val ok = events.size <= STATS_MAX_EVENTS &&
            songs.size <= STATS_MAX_SONGS &&
            (table == null || table.transitions.size <= STATS_MAX_TRANSITIONS) &&
            buckets.size <= STATS_MAX_BUCKETS
        if (!ok) {
            Timber.tag("CoreEngines").w(
                "Stats input over cap (events=%d songs=%d transitions=%d buckets=%d); " +
                    "stats will show empty",
                events.size,
                songs.size,
                table?.transitions?.size ?: 0,
                buckets.size,
            )
        }
        return ok
    }

    private fun CoreWriter.statsOffsetTable(table: ZoneOffsetTable): CoreWriter = apply {
        i32(table.initialOffsetSeconds)
        i32(table.transitions.size)
        table.transitions.forEach { (epochMs, offsetSeconds) ->
            i64(epochMs)
            i32(offsetSeconds)
        }
    }

    private fun CoreWriter.statsEvents(events: List<StatsEventIn>): CoreWriter = apply {
        i32(events.size)
        events.forEach { event ->
            bool(event.startTimestamp != null)
            i32(event.songIndex)
            i64(event.durationMs)
            i64(event.endOrTimestamp)
            event.startTimestamp?.let { i64(it) }
        }
    }

    private fun CoreWriter.statsSongs(songs: List<StatsSongIn>): CoreWriter = apply {
        i32(songs.size)
        songs.forEach { song ->
            bool(song.present)
            optString(song.summaryTitle)
            string(song.summaryArtist)
            string(song.recapTitle)
            string(song.recapArtist)
            string(song.albumKey)
            i64(song.albumId)
            bool(song.albumNonBlank)
            i32(song.year)
            i32(song.artistNames.size)
            song.artistNames.forEach { (name, key) -> string(name); string(key) }
            i32(song.genres.size)
            song.genres.forEach { (name, key) -> string(name); string(key) }
        }
    }

    private fun CoreWriter.statsBuckets(buckets: List<StatsBucketIn>): CoreWriter = apply {
        i32(buckets.size)
        buckets.forEach { bucket ->
            i64(bucket.startMs)
            i64(bucket.endMs)
            bool(bucket.inclusiveEnd)
        }
    }

    private fun CoreReader.statsDistributionBuckets(): List<StatsDistributionBucket> =
        List(count(1_440)) {
            StatsDistributionBucket(
                startMinute = i32(),
                endMinuteExclusive = i32(),
                totalDurationMs = i64(),
            )
        }

    private fun CoreReader.statsSummary(
        songCount: Int,
        bucketCount: Int,
        distributionDayCount: Int,
        rankingLimit: Int,
        maxSongStats: Int,
    ): StatsSummaryOut {
        fun songIndex(): Int {
            val index = i32()
            require(index in 0 until songCount) { "stats song index out of range" }
            return index
        }
        val totalDurationMs = i64()
        val totalPlayCount = i32()
        val uniqueSongs = i32()
        val averageDailyDurationMs = i64()
        val songs = List(count(maxSongStats.coerceAtLeast(0))) {
            StatsSongEntry(songIndex(), i64(), i32())
        }
        val topGenres = List(count(rankingLimit.coerceAtLeast(0))) {
            StatsGenreEntry(string(), i64(), i32(), i32())
        }
        val timelineCount = count(bucketCount)
        require(timelineCount == bucketCount) { "stats timeline size mismatch" }
        val timeline = List(timelineCount) { i64() to i32() }
        val topArtists = List(count(rankingLimit.coerceAtLeast(0))) {
            StatsArtistEntry(string(), i64(), i32(), i32())
        }
        val topAlbums = List(count(rankingLimit.coerceAtLeast(0))) {
            val album = string()
            val firstKnown = i32()
            require(firstKnown == -1 || firstKnown in 0 until songCount) {
                "stats album song index out of range"
            }
            StatsAlbumEntry(album, firstKnown, i64(), i32(), i32())
        }
        val activeDays = i32()
        val longestStreakDays = i32()
        val totalSessions = i32()
        val averageSessionDurationMs = i64()
        val longestSessionDurationMs = i64()
        val averageSessionsPerDay = f64()
        val dayDistribution = if (bool()) {
            val maxBucketDurationMs = i64()
            val buckets = statsDistributionBuckets()
            val dayCount = count(distributionDayCount)
            require(dayCount == distributionDayCount) { "stats distribution days mismatch" }
            val days = List(dayCount) {
                StatsDistributionDay(i64(), i64(), statsDistributionBuckets())
            }
            StatsDistribution(maxBucketDurationMs, buckets, days)
        } else {
            null
        }
        return StatsSummaryOut(
            totalDurationMs = totalDurationMs,
            totalPlayCount = totalPlayCount,
            uniqueSongs = uniqueSongs,
            averageDailyDurationMs = averageDailyDurationMs,
            songs = songs,
            topGenres = topGenres,
            timeline = timeline,
            topArtists = topArtists,
            topAlbums = topAlbums,
            activeDays = activeDays,
            longestStreakDays = longestStreakDays,
            totalSessions = totalSessions,
            averageSessionDurationMs = averageSessionDurationMs,
            longestSessionDurationMs = longestSessionDurationMs,
            averageSessionsPerDay = averageSessionsPerDay,
            dayDistribution = dayDistribution,
            peakTimelineIndex = i32(),
            peakDayOfWeek = i32(),
            peakDayDurationMs = i64(),
        )
    }

    /** Merged-span bounds so Kotlin can build the ALL-time timeline buckets. */
    fun statsPrepareAllTime(
        startBound: Long?,
        endBound: Long,
        events: List<StatsEventIn>,
    ): StatsPrepareOut? {
        if (!statsCapsOk(events)) return null
        val writer = CoreWriter().u8(0)
        if (startBound == null) writer.bool(false) else writer.bool(true).i64(startBound)
        writer.i64(endBound).statsEvents(events)
        val out = SolinaCore.call(SolinaCore.OP_STATS_SUMMARY, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val hasSpans = r.bool()
            val minStart = r.i64()
            val maxEnd = r.i64()
            val effectiveStart = if (r.bool()) r.i64() else null
            StatsPrepareOut(hasSpans, minStart, maxEnd, effectiveStart)
        }.getOrNull()
    }

    fun statsSummary(
        startBound: Long?,
        endBound: Long,
        rankingLimit: Int,
        maxSongStats: Int,
        sessionGapMs: Long,
        buckets: List<StatsBucketIn>,
        distributionEpochDays: List<Long>,
        bucketSizeMinutes: Int,
        table: ZoneOffsetTable,
        songs: List<StatsSongIn>,
        events: List<StatsEventIn>,
    ): StatsSummaryOut? {
        if (!statsCapsOk(events, songs, table, buckets)) return null
        val writer = CoreWriter().u8(1)
        if (startBound == null) writer.bool(false) else writer.bool(true).i64(startBound)
        writer.i64(endBound)
            .i32(rankingLimit)
            .i32(maxSongStats)
            .i64(sessionGapMs)
            .statsBuckets(buckets)
            .i32(distributionEpochDays.size)
        distributionEpochDays.forEach { writer.i64(it) }
        writer.i32(bucketSizeMinutes)
            .statsOffsetTable(table)
            .statsSongs(songs)
            .statsEvents(events)
        val out = SolinaCore.call(SolinaCore.OP_STATS_SUMMARY, writer.build()) ?: return null
        return runCatching {
            CoreReader(out).statsSummary(
                songCount = songs.size,
                bucketCount = buckets.size,
                distributionDayCount = distributionEpochDays.size,
                rankingLimit = rankingLimit,
                maxSongStats = maxSongStats,
            )
        }.getOrNull()
    }

    fun statsRecap(
        startBound: Long,
        endBound: Long,
        rankingLimit: Int,
        maxSongStats: Int,
        sessionGapMs: Long,
        buckets: List<StatsBucketIn>,
        table: ZoneOffsetTable,
        songs: List<StatsSongIn>,
        events: List<StatsEventIn>,
        unknownArtist: String,
    ): StatsRecapOut? {
        if (!statsCapsOk(events, songs, table, buckets)) return null
        val writer = CoreWriter()
            .i64(startBound)
            .i64(endBound)
            .i32(rankingLimit)
            .i32(maxSongStats)
            .i64(sessionGapMs)
            .statsBuckets(buckets)
            .statsOffsetTable(table)
            .statsSongs(songs)
            .statsEvents(events)
            .string(unknownArtist)
        val out = SolinaCore.call(SolinaCore.OP_STATS_RECAP, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val summary = r.statsSummary(
                songCount = songs.size,
                bucketCount = buckets.size,
                distributionDayCount = 0,
                rankingLimit = rankingLimit,
                maxSongStats = maxSongStats,
            )
            val uniqueArtists = r.i32()
            val uniqueAlbums = r.i32()
            val hourly = LongArray(24) { r.i64() }
            val personalityOrdinal = r.u8()
            require(personalityOrdinal in 0..3) { "stats personality out of range" }
            val favoriteDayOfWeek = r.i32()
            val biggestDayEpochDay = if (r.bool()) r.i64() else null
            val biggestDayDurationMs = r.i64()
            val firstSongIndex = r.i32()
            require(firstSongIndex == -1 || firstSongIndex in songs.indices) {
                "stats first song index out of range"
            }
            val topDecade = if (r.bool()) r.i32() else null
            StatsRecapOut(
                summary = summary,
                uniqueArtists = uniqueArtists,
                uniqueAlbums = uniqueAlbums,
                hourlyDurationsMs = hourly,
                personalityOrdinal = personalityOrdinal,
                favoriteDayOfWeek = favoriteDayOfWeek,
                biggestDayEpochDay = biggestDayEpochDay,
                biggestDayDurationMs = biggestDayDurationMs,
                firstSongIndex = firstSongIndex,
                topDecade = topDecade,
                topDecadeShare = r.f64().toFloat(),
            )
        }.getOrNull()
    }

    fun statsYearTotals(
        table: ZoneOffsetTable,
        events: List<StatsEventIn>,
    ): List<Pair<Int, Long>>? {
        if (!statsCapsOk(events, table = table)) return null
        val writer = CoreWriter().statsOffsetTable(table).statsEvents(events)
        val out = SolinaCore.call(SolinaCore.OP_STATS_YEAR_TOTALS, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(100_000)) { r.i32() to r.i64() }
        }.getOrNull()
    }

    /**
     * Sanitized `(safeEnd, finalDuration, finalStart)` per event, in order.
     * Chunked so backup imports of any size sanitize fully.
     */
    fun statsSanitize(events: List<StatsEventIn>): List<Triple<Long, Long, Long>>? {
        val result = ArrayList<Triple<Long, Long, Long>>(events.size)
        for (chunk in events.chunked(STATS_SANITIZE_CHUNK)) {
            val writer = CoreWriter().statsEvents(chunk)
            val out = SolinaCore.call(SolinaCore.OP_STATS_SANITIZE, writer.build()) ?: return null
            val parsed = runCatching {
                val r = CoreReader(out)
                val count = r.count(chunk.size)
                require(count == chunk.size) { "stats sanitize size mismatch" }
                List(count) { Triple(r.i64(), r.i64(), r.i64()) }
            }.getOrNull() ?: return null
            result += parsed
        }
        return result
    }

    fun statsClassifyPersonality(hourly: LongArray): Int? {
        val writer = CoreWriter().u8(0)
        hourly.forEach { writer.i64(it) }
        val out = SolinaCore.call(SolinaCore.OP_STATS_MATH, writer.build()) ?: return null
        return runCatching { CoreReader(out).u8().takeIf { it in 0..3 } }.getOrNull()
    }

    /** `(decade, share)`, or null when no decade stands out / core unavailable. */
    fun statsDominantDecade(
        listenedMsByReleaseYear: List<Pair<Int, Long>>,
        totalMs: Long,
    ): Pair<Int, Float>? {
        val writer = CoreWriter().u8(1).i32(listenedMsByReleaseYear.size)
        listenedMsByReleaseYear.forEach { (year, ms) -> writer.i32(year).i64(ms) }
        writer.i64(totalMs)
        val out = SolinaCore.call(SolinaCore.OP_STATS_MATH, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (r.bool()) r.i32() to r.f64().toFloat() else null
        }.getOrNull()
    }

    fun statsPeakIndex(values: List<Long>): Int? {
        val writer = CoreWriter().u8(2).i32(values.size)
        values.forEach { writer.i64(it) }
        val out = SolinaCore.call(SolinaCore.OP_STATS_MATH, writer.build()) ?: return null
        return runCatching { CoreReader(out).i32().takeIf { it >= 0 } }.getOrNull()
    }

    fun statsHourlyDurations(
        table: ZoneOffsetTable,
        spans: List<Pair<Long, Long>>,
    ): LongArray? {
        if (spans.size > STATS_MAX_EVENTS || table.transitions.size > STATS_MAX_TRANSITIONS) {
            Timber.tag("CoreEngines").w("Stats hourly input over cap; showing empty")
            return null
        }
        val writer = CoreWriter().u8(3).statsOffsetTable(table).i32(spans.size)
        spans.forEach { (start, end) -> writer.i64(start).i64(end) }
        val out = SolinaCore.call(SolinaCore.OP_STATS_MATH, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            LongArray(24) { r.i64() }
        }.getOrNull()
    }

    // -- Cloud: Navidrome/Jellyfin response parsing -------------------------
    //
    // The Rust engine is the sole implementation of response parsing and
    // record mapping. Kotlin sends only the raw body of a data endpoint, a
    // kind byte and the system zone's offset table. Secrets never cross:
    // no passwords, tokens, user ids, auth parameters, request URLs or
    // headers, and never the Jellyfin authenticateByName body (parsed in
    // Kotlin only). Raw bodies are never logged.
    //
    // Failure semantics: a null/invalid Rust result maps to
    // NavidromeOutcome.Invalid / null here and to Result.failure in the
    // ApiServices — never to an empty-list success, because sync deletes
    // unified-library songs absent from a successful fetch.

    /** One parsed page: [rawCount] is the object-item count the old code
     *  paged and guarded on (after envelope extraction and, for Jellyfin
     *  playlists, the audio filter); [totalCount] is the server total. */
    class CloudPage<T>(
        val items: List<T>,
        val rawCount: Int,
        val totalCount: Int = 0,
    )

    sealed interface NavidromeOutcome<out T> {
        class Ok<T>(val value: T) : NavidromeOutcome<T>
        class ApiError(val code: Int, val message: String) : NavidromeOutcome<Nothing>
        data object Invalid : NavidromeOutcome<Nothing>
    }

    class NavidromePlaylistDetail(
        val playlist: NavidromePlaylist,
        val songs: CloudPage<NavidromeSong>,
    )

    class NavidromeArtistDetail(
        val artist: NavidromeArtist?,
        val albums: CloudPage<NavidromeAlbum>,
    )

    class NavidromeSearchResults(
        val artists: List<NavidromeArtist>,
        val albums: List<NavidromeAlbum>,
        val songs: List<NavidromeSong>,
    )

    @Volatile
    private var cachedZoneTable: Pair<String, ZoneOffsetTable>? = null

    /**
     * The system zone's offset transitions for 1800..2200, so the Rust
     * LocalDateTime fallback resolves DST gaps/overlaps exactly as
     * `atZone(ZoneId.systemDefault())` did. Cached per zone id; a zone
     * change rebuilds it. Null (over the engine cap or a rules failure)
     * fails the parse instead of guessing offsets.
     */
    private fun systemZoneOffsetTable(): ZoneOffsetTable? {
        val zoneId = ZoneId.systemDefault()
        cachedZoneTable?.let { (id, table) -> if (id == zoneId.id) return table }
        val table = runCatching {
            val rules = zoneId.rules
            var cursor = Instant.ofEpochSecond(-5_364_662_400L) // 1800-01-01Z
            val end = Instant.ofEpochSecond(7_258_118_400L) // 2200-01-01Z
            val initialOffsetSeconds = rules.getOffset(cursor).totalSeconds
            val transitions = mutableListOf<Pair<Long, Int>>()
            while (true) {
                val next = rules.nextTransition(cursor) ?: break
                if (next.instant >= end) break
                transitions += next.instant.toEpochMilli() to next.offsetAfter.totalSeconds
                if (transitions.size > CLOUD_MAX_ZONE_TRANSITIONS) return@runCatching null
                cursor = next.instant
            }
            ZoneOffsetTable(initialOffsetSeconds, transitions)
        }.getOrNull()
        if (table != null) cachedZoneTable = zoneId.id to table
        return table
    }

    private fun cloudInput(kind: Int, rawBody: String): ByteArray? {
        val table = systemZoneOffsetTable() ?: return null
        return CoreWriter().u8(kind).statsOffsetTable(table).string(rawBody).build()
    }

    private fun <T> navidromeParse(
        kind: Int,
        rawBody: String,
        decode: (CoreReader, rawCount: Int, totalCount: Int, count: Int) -> T,
    ): NavidromeOutcome<T> {
        val input = cloudInput(kind, rawBody) ?: return NavidromeOutcome.Invalid
        val out = SolinaCore.call(SolinaCore.OP_NAVIDROME_PARSE, input)
            ?: return NavidromeOutcome.Invalid
        return runCatching {
            val r = CoreReader(out)
            when (r.u8()) {
                0 -> {
                    val rawCount = r.i32()
                    val totalCount = r.i32()
                    val count = r.count(CLOUD_MAX_RECORDS)
                    NavidromeOutcome.Ok(decode(r, rawCount, totalCount, count))
                }
                1 -> NavidromeOutcome.ApiError(r.i32(), r.string())
                else -> NavidromeOutcome.Invalid
            }
        }.getOrElse { NavidromeOutcome.Invalid }
    }

    private fun <T> jellyfinParse(
        kind: Int,
        rawBody: String,
        decode: (CoreReader, rawCount: Int, totalCount: Int, count: Int) -> T,
    ): T? {
        val input = cloudInput(kind, rawBody) ?: return null
        val out = SolinaCore.call(SolinaCore.OP_JELLYFIN_PARSE, input) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val rawCount = r.i32()
            val totalCount = r.i32()
            val count = r.count(CLOUD_MAX_RECORDS)
            decode(r, rawCount, totalCount, count)
        }.getOrNull()
    }

    private fun CoreReader.cloudOptInt(): Int? = if (bool()) i32() else null
    private fun CoreReader.cloudOptLong(): Long? = if (bool()) i64() else null

    private fun CoreReader.navidromeFolder() = NavidromeMusicFolder(
        id = string(),
        name = string(),
    )

    private fun CoreReader.navidromeArtist() = NavidromeArtist(
        id = string(),
        name = string(),
        coverArt = optString(),
        albumCount = i32(),
        artistImageUrl = optString(),
    )

    private fun CoreReader.navidromeAlbum() = NavidromeAlbum(
        id = string(),
        name = string(),
        artist = string(),
        artistId = optString(),
        coverArt = optString(),
        songCount = i32(),
        duration = i64(),
        playCount = i32(),
        year = i32(),
        genre = optString(),
    )

    private fun CoreReader.navidromeSong() = NavidromeSong(
        id = string(),
        title = string(),
        artist = string(),
        artistId = optString(),
        albumArtist = optString(),
        album = string(),
        albumId = optString(),
        coverArt = optString(),
        duration = i64(),
        trackNumber = i32(),
        discNumber = i32(),
        year = i32(),
        genre = optString(),
        bitRate = cloudOptInt(),
        contentType = optString(),
        suffix = optString(),
        path = string(),
        size = cloudOptLong(),
        playCount = i32(),
        created = i64(),
    )

    private fun CoreReader.navidromePlaylist() = NavidromePlaylist(
        id = string(),
        name = string(),
        comment = optString(),
        owner = optString(),
        songCount = i32(),
        duration = i64(),
        coverArt = optString(),
        public = bool(),
        created = i64(),
        changed = i64(),
    )

    private fun CoreReader.jellyfinSong() = JellyfinSong(
        id = string(),
        title = string(),
        artist = string(),
        artistId = optString(),
        albumArtist = optString(),
        album = string(),
        albumId = optString(),
        duration = i64(),
        trackNumber = i32(),
        discNumber = i32(),
        year = i32(),
        genre = optString(),
        bitRate = cloudOptInt(),
        contentType = optString(),
        path = string(),
        size = cloudOptLong(),
        playCount = i32(),
    )

    private fun CoreReader.jellyfinAlbum() = JellyfinAlbum(
        id = string(),
        name = string(),
        artist = string(),
        artistId = optString(),
        songCount = i32(),
        duration = i64(),
        year = i32(),
        genre = optString(),
    )

    private fun CoreReader.jellyfinArtist() = JellyfinArtist(
        id = string(),
        name = string(),
        albumCount = i32(),
    )

    private fun CoreReader.jellyfinLibrary() = JellyfinLibrary(
        id = string(),
        name = string(),
        collectionType = optString(),
    )

    private fun CoreReader.jellyfinPlaylist() = JellyfinPlaylist(
        id = string(),
        name = string(),
        songCount = i32(),
        duration = i64(),
        created = i64(),
        changed = i64(),
    )

    // Navidrome kinds; must match cloud.rs NAVI_*.
    fun navidromeStatus(rawBody: String): NavidromeOutcome<Unit> =
        navidromeParse(0, rawBody) { _, _, _, _ -> Unit }

    fun navidromeFolders(rawBody: String): NavidromeOutcome<List<NavidromeMusicFolder>> =
        navidromeParse(1, rawBody) { r, _, _, count -> List(count) { r.navidromeFolder() } }

    fun navidromeArtists(rawBody: String): NavidromeOutcome<List<NavidromeArtist>> =
        navidromeParse(2, rawBody) { r, _, _, count -> List(count) { r.navidromeArtist() } }

    fun navidromeAlbums(rawBody: String): NavidromeOutcome<CloudPage<NavidromeAlbum>> =
        navidromeParse(3, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.navidromeAlbum() }, rawCount, totalCount)
        }

    fun navidromeAlbumSongs(rawBody: String): NavidromeOutcome<CloudPage<NavidromeSong>> =
        navidromeParse(4, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.navidromeSong() }, rawCount, totalCount)
        }

    fun navidromePlaylists(rawBody: String): NavidromeOutcome<CloudPage<NavidromePlaylist>> =
        navidromeParse(5, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.navidromePlaylist() }, rawCount, totalCount)
        }

    fun navidromePlaylistDetail(rawBody: String): NavidromeOutcome<NavidromePlaylistDetail> =
        navidromeParse(6, rawBody) { r, rawCount, totalCount, count ->
            val playlist = r.navidromePlaylist()
            NavidromePlaylistDetail(
                playlist,
                CloudPage(List(count) { r.navidromeSong() }, rawCount, totalCount),
            )
        }

    fun navidromeSearch(rawBody: String): NavidromeOutcome<NavidromeSearchResults> =
        navidromeParse(7, rawBody) { r, _, _, _ ->
            val artists = List(r.count(CLOUD_MAX_RECORDS)) { r.navidromeArtist() }
            val albums = List(r.count(CLOUD_MAX_RECORDS)) { r.navidromeAlbum() }
            val songs = List(r.count(CLOUD_MAX_RECORDS)) { r.navidromeSong() }
            NavidromeSearchResults(artists, albums, songs)
        }

    fun navidromeLyrics(rawBody: String): NavidromeOutcome<String> =
        navidromeParse(8, rawBody) { r, _, _, _ -> r.string() }

    fun navidromeStructuredLyrics(rawBody: String): NavidromeOutcome<String> =
        navidromeParse(9, rawBody) { r, _, _, _ -> r.string() }

    fun navidromeArtistDetail(rawBody: String): NavidromeOutcome<NavidromeArtistDetail> =
        navidromeParse(10, rawBody) { r, rawCount, totalCount, count ->
            val artist = if (r.bool()) r.navidromeArtist() else null
            NavidromeArtistDetail(
                artist,
                CloudPage(List(count) { r.navidromeAlbum() }, rawCount, totalCount),
            )
        }

    fun navidromeSong(rawBody: String): NavidromeOutcome<NavidromeSong?> =
        navidromeParse(11, rawBody) { r, _, _, _ ->
            if (r.bool()) r.navidromeSong() else null
        }

    // Jellyfin kinds; must match cloud.rs JELLY_*.
    fun jellyfinLibraries(rawBody: String): List<JellyfinLibrary>? =
        jellyfinParse(0, rawBody) { r, _, _, count -> List(count) { r.jellyfinLibrary() } }

    fun jellyfinSongs(rawBody: String): CloudPage<JellyfinSong>? =
        jellyfinParse(1, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.jellyfinSong() }, rawCount, totalCount)
        }

    fun jellyfinAlbums(rawBody: String): CloudPage<JellyfinAlbum>? =
        jellyfinParse(2, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.jellyfinAlbum() }, rawCount, totalCount)
        }

    fun jellyfinArtists(rawBody: String): List<JellyfinArtist>? =
        jellyfinParse(3, rawBody) { r, _, _, count -> List(count) { r.jellyfinArtist() } }

    fun jellyfinPlaylists(rawBody: String): CloudPage<JellyfinPlaylist>? =
        jellyfinParse(4, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.jellyfinPlaylist() }, rawCount, totalCount)
        }

    fun jellyfinPlaylistSongs(rawBody: String): CloudPage<JellyfinSong>? =
        jellyfinParse(5, rawBody) { r, rawCount, totalCount, count ->
            CloudPage(List(count) { r.jellyfinSong() }, rawCount, totalCount)
        }

    fun jellyfinLyrics(rawBody: String): String? =
        jellyfinParse(6, rawBody) { r, _, _, _ -> r.string() }

    // -- Queue / shuffle (op 38, sub-kind byte; see queue.rs) --------------
    //
    // Null means the native core is unavailable or rejected the input,
    // except where a sub-kind's own "no plan" answer is also null
    // (restore plan, reorder plan, lined-up tags): the wrappers'
    // failure semantics for those are the same as the no-plan path
    // (don't splice, rebuild, use the tag pool), so the two are not
    // distinguished.

    /** Anchored Fisher-Yates permutation; see `QueueUtils`. */
    fun shufflePermutation(
        size: Int,
        anchorIndex: Int,
        startAtZero: Boolean,
        seed: Long,
    ): IntArray? {
        val out = SolinaCore.call(
            SolinaCore.OP_QUEUE,
            CoreWriter().u8(0).i32(size).i32(anchorIndex).bool(startAtZero).i64(seed).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val order = IntArray(r.count(1_000_000)) { r.i32() }
            require(order.size == size)
            val seen = BooleanArray(size)
            for (index in order) {
                require(index in 0 until size && !seen[index])
                seen[index] = true
            }
            order
        }.getOrNull()
    }

    /** Neighbour artwork selection over a window slice; see `QueueUtils`. */
    fun neighborArtworkUris(
        queueSize: Int,
        index: Int,
        radius: Int,
        windowStart: Int,
        window: List<String?>,
    ): List<String>? {
        val writer = CoreWriter().u8(1).i32(queueSize).i32(index).i32(radius)
            .i32(windowStart).i32(window.size)
        window.forEach { writer.optString(it) }
        val out = SolinaCore.call(SolinaCore.OP_QUEUE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(1_000_000)) { r.string() }
        }.getOrNull()
    }

    /** Crossfade window bounds; see `QueueWindowPolicy`. */
    fun queueWindowBounds(targetIndex: Int, count: Int, maxItems: Int): Pair<Int, Int>? {
        val out = SolinaCore.call(
            SolinaCore.OP_QUEUE,
            CoreWriter().u8(2).i32(targetIndex).i32(count).i32(maxItems).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            r.i32() to r.i32()
        }.getOrNull()
    }

    class QueueRestorePlan(val tail: IntRange?, val head: IntRange?)

    /** Window restore splice plan, null for an invalid window; see `QueueWindowPolicy`. */
    fun queueRestorePlan(windowStart: Int, windowLength: Int, queueSize: Int): QueueRestorePlan? {
        val out = SolinaCore.call(
            SolinaCore.OP_QUEUE,
            CoreWriter().u8(3).i32(windowStart).i32(windowLength).i32(queueSize).build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (!r.bool()) {
                null
            } else {
                fun range(): IntRange? = if (r.bool()) r.i32()..r.i32() else null
                val tail = range()
                val head = range()
                QueueRestorePlan(tail = tail, head = head)
            }
        }.getOrNull()
    }

    /**
     * In-place reorder move plan (`from` to `to`, applied in order),
     * null when the desired order is not a pure reorder of the current
     * entries. [currentTags] is required exactly when [desiredTags] is
     * given.
     */
    fun reorderPlan(
        currentIds: List<String>,
        currentTags: List<String?>?,
        desiredIds: List<String>,
        desiredTags: List<String?>?,
    ): List<Pair<Int, Int>>? {
        if (desiredTags != null && currentTags == null) return null
        val writer = CoreWriter().u8(4).i32(currentIds.size)
        currentIds.forEach { writer.string(it) }
        writer.bool(desiredTags != null)
        if (desiredTags != null) {
            writer.i32(currentTags!!.size)
            currentTags.forEach { writer.optString(it) }
        }
        writer.i32(desiredIds.size)
        desiredIds.forEach { writer.string(it) }
        if (desiredTags != null) {
            writer.i32(desiredTags.size)
            desiredTags.forEach { writer.optString(it) }
        }
        val out = SolinaCore.call(SolinaCore.OP_QUEUE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (!r.bool()) {
                null
            } else {
                List(r.count(1_000_000)) {
                    val from = r.i32()
                    val to = r.i32()
                    require(to in desiredIds.indices && from in (to + 1) until desiredIds.size)
                    from to to
                }
            }
        }.getOrNull()
    }

    /** Playlist ids by position when [entries] lines up with [queueIds], else null. */
    fun playlistIdsLinedUpWith(
        queueIds: List<String>,
        entries: List<Pair<String, String?>>,
    ): List<String?>? {
        val writer = CoreWriter().u8(5).i32(queueIds.size)
        queueIds.forEach { writer.string(it) }
        writer.i32(entries.size)
        entries.forEach { (mediaId, tag) -> writer.string(mediaId).optString(tag) }
        val out = SolinaCore.call(SolinaCore.OP_QUEUE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            if (!r.bool()) {
                null
            } else {
                List(r.count(1_000_000)) { r.optString() }
                    .also { require(it.size == queueIds.size) }
            }
        }.getOrNull()
    }

    /**
     * Batch playlist-tag hand-out; see `PlaylistTagPool`. [skipIndex]
     * is the rebuilt position kept as it is (-1 for none) and receives
     * no hand-out.
     */
    fun assignPlaylistTags(
        entries: List<Pair<String, String?>>,
        consume: Pair<String, String?>?,
        requests: List<String>,
        skipIndex: Int,
    ): List<String?>? {
        val writer = CoreWriter().u8(6).i32(entries.size)
        entries.forEach { (mediaId, tag) -> writer.string(mediaId).optString(tag) }
        writer.bool(consume != null)
        if (consume != null) writer.string(consume.first).optString(consume.second)
        writer.i32(requests.size)
        requests.forEach { writer.string(it) }
        writer.i32(skipIndex)
        val out = SolinaCore.call(SolinaCore.OP_QUEUE, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(1_000_000)) { r.optString() }
                .also { require(it.size == requests.size) }
        }.getOrNull()
    }

    // -- Duplicate / scan classification (op 39; see scan.rs) --------------

    /**
     * Duplicate groups as index lists into [songs]
     * (title, artist, durationMs); see `DuplicateFinder`.
     */
    fun duplicateGroups(
        songs: List<Triple<String, String, Long>>,
        durationToleranceMs: Long,
    ): List<List<Int>>? {
        val writer = CoreWriter().u8(0).i64(durationToleranceMs).i32(songs.size)
        songs.forEach { (title, artist, duration) ->
            writer.string(title).string(artist).i64(duration)
        }
        val out = SolinaCore.call(SolinaCore.OP_SCAN, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            val seen = BooleanArray(songs.size)
            List(r.count(500_000)) {
                List(r.count(500_000)) { r.i32() }.also { group ->
                    require(group.size > 1)
                    for (index in group) {
                        require(index in songs.indices && !seen[index])
                        seen[index] = true
                    }
                }
            }
        }.getOrNull()
    }

    /** Batch directory-rule classification; see `DirectoryRuleResolver`. */
    fun classifyBlocked(
        allowed: Collection<String>,
        blocked: Collection<String>,
        paths: List<String>,
    ): List<Boolean>? {
        val writer = CoreWriter().u8(1).i32(allowed.size)
        allowed.forEach { writer.string(it) }
        writer.i32(blocked.size)
        blocked.forEach { writer.string(it) }
        writer.i32(paths.size)
        paths.forEach { writer.string(it) }
        val out = SolinaCore.call(SolinaCore.OP_SCAN, writer.build()) ?: return null
        return runCatching {
            val r = CoreReader(out)
            List(r.count(1_000_000)) { r.bool() }
                .also { require(it.size == paths.size) }
        }.getOrNull()
    }

    class SyncPlanResult(
        val localScanModeCode: Int,
        val runMaintenance: Boolean,
        val forceMetadata: Boolean,
        val forceProcessAll: Boolean,
        val resetExistingLocalData: Boolean,
    )

    /** Sync execution plan decision table; see `SyncExecutionPlan.kt`. */
    fun syncExecutionPlan(
        requestedModeCode: Int,
        requestedForceMetadata: Boolean,
        requestedRunMaintenance: Boolean,
        rescanRequired: Boolean,
        directoryRulesChanged: Boolean,
        isFreshInstall: Boolean,
        embeddedTagScanRequired: Boolean,
        albumGroupingChanged: Boolean,
    ): SyncPlanResult? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(2).u8(requestedModeCode)
                .bool(requestedForceMetadata)
                .bool(requestedRunMaintenance)
                .bool(rescanRequired)
                .bool(directoryRulesChanged)
                .bool(isFreshInstall)
                .bool(embeddedTagScanRequired)
                .bool(albumGroupingChanged)
                .build(),
        ) ?: return null
        return runCatching {
            val r = CoreReader(out)
            SyncPlanResult(
                localScanModeCode = r.u8(),
                runMaintenance = r.bool(),
                forceMetadata = r.bool(),
                forceProcessAll = r.bool(),
                resetExistingLocalData = r.bool(),
            )
        }.getOrNull()
    }

    fun localFetchTimestampSeconds(
        forceProcessAll: Boolean,
        hasUnindexedSongs: Boolean,
        metadataCharsetRepairPending: Boolean,
        lastSyncTimestampMs: Long,
        overlapSeconds: Long,
    ): Long? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(3)
                .bool(forceProcessAll)
                .bool(hasUnindexedSongs)
                .bool(metadataCharsetRepairPending)
                .i64(lastSyncTimestampMs)
                .i64(overlapSeconds)
                .build(),
        ) ?: return null
        return runCatching { CoreReader(out).i64() }.getOrNull()
    }

    fun incrementalFetchTimestampSeconds(lastSyncTimestampMs: Long, overlapSeconds: Long): Long? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(4).i64(lastSyncTimestampMs).i64(overlapSeconds).build(),
        ) ?: return null
        return runCatching { CoreReader(out).i64() }.getOrNull()
    }

    fun shouldDeferSyncForPlayback(
        modeCode: Int,
        bypass: Boolean,
        playbackActive: Boolean,
        runAttemptCount: Int,
        maxDeferrals: Int,
    ): Boolean? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(5).u8(modeCode).bool(bypass).bool(playbackActive)
                .i32(runAttemptCount).i32(maxDeferrals).build(),
        ) ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    /** Follow-up decision code (0 none, 1 now, 2 after backoff). */
    fun followUpSyncDecision(
        stateCodes: List<Int>,
        hasUnscannedChanges: Boolean,
        consecutiveFollowUps: Int,
        maxFollowUps: Int,
    ): Int? {
        val writer = CoreWriter().u8(6).i32(stateCodes.size)
        stateCodes.forEach { writer.u8(it) }
        writer.bool(hasUnscannedChanges).i32(consecutiveFollowUps).i32(maxFollowUps)
        val out = SolinaCore.call(SolinaCore.OP_SCAN, writer.build()) ?: return null
        return runCatching { CoreReader(out).u8() }.getOrNull()
    }

    fun shouldRunForegroundCatchUp(
        nowMs: Long,
        lastCatchUpMs: Long,
        cooldownMs: Long,
        mediaStoreChangedWhileAway: Boolean,
    ): Boolean? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(7).i64(nowMs).i64(lastCatchUpMs).i64(cooldownMs)
                .bool(mediaStoreChangedWhileAway).build(),
        ) ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    fun shouldReadEmbeddedMetadata(
        filePath: String,
        deepScan: Boolean,
        rawArtist: String,
        rawAlbum: String,
    ): Boolean? {
        val out = SolinaCore.call(
            SolinaCore.OP_SCAN,
            CoreWriter().u8(8).string(filePath).bool(deepScan)
                .string(rawArtist).string(rawAlbum).build(),
        ) ?: return null
        return runCatching { CoreReader(out).bool() }.getOrNull()
    }

    private const val CLOUD_MAX_RECORDS = 1_000_000
    private const val CLOUD_MAX_ZONE_TRANSITIONS = 4096
}
