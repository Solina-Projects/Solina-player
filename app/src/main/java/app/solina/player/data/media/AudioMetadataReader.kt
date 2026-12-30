package app.solina.player.data.media

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.VisibleForTesting
import com.kyant.taglib.TagLib
import app.solina.player.data.diagnostics.PerformanceMetrics
import app.solina.player.data.rust.CoreEngines
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.id3.AbstractID3v2Tag
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import org.jaudiotagger.tag.wav.WavTag
import timber.log.Timber
import java.io.File

data class AudioMetadata(
    val title: String?,
    val artist: String?,
    /** Every physical ARTIST field, in tag order. [artist] remains the primary value. */
    val artists: List<String>,
    val albumArtist: String?,
    val album: String?,
    val genre: String?,
    val composer: String?,
    val lyrics: String?,
    val durationMs: Long?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val bitrate: Int?,
    val sampleRate: Int?,
    val artwork: AudioMetadataArtwork?,
    val replayGainTrackGainDb: Float? = null,
    val replayGainAlbumGainDb: Float? = null,
    val rating: Int? = null,
    val customFields: List<CustomMetadataField> = emptyList(),
    val mbRecordingId: String? = null,
    val mbReleaseId: String? = null,
    val mbArtistId: String? = null
)

private val MBID_REGEX =
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

/** Bare ID3v1 genre code (e.g. "(17)") as left unresolved by the Rust engine. */
private val ID3V1_GENRE_CODE_REGEX = Regex("""\(\d+\)""")

/**
 * Returns the first well-formed MusicBrainz identifier among tag values. Some taggers join
 * multiple artist IDs into one value ("id1; id2" or "id1/id2"), so each value is split first.
 * Malformed IDs are dropped because ListenBrainz rejects listens carrying an invalid MBID.
 */
internal fun firstMusicBrainzId(values: Iterable<String?>?): String? =
    values?.asSequence().orEmpty()
        .filterNotNull()
        .flatMap { it.split(';', '/', ',').asSequence() }
        .map { it.trim() }
        .firstOrNull { MBID_REGEX.matches(it) }
        ?.lowercase()

/**
 * Normalizes values read from repeated metadata fields without changing their source order.
 *
 * Vorbis comments and some ID3 writers can store ARTIST more than once. Keeping this helper
 * format-agnostic lets callers that collect artist values from several sources use the exact
 * same case-insensitive de-duplication policy.
 */
internal fun normalizeArtistMetadataValues(
    vararg sources: Iterable<String>?
): List<String> {
    val result = mutableListOf<String>()
    sources.forEach { source ->
        source?.forEach { value ->
            val normalized = value.trim()
            if (normalized.isNotEmpty() && result.none { it.equals(normalized, ignoreCase = true) }) {
                result += normalized
            }
        }
    }
    return result
}

data class AudioMetadataArtwork(
    val bytes: ByteArray,
    val mimeType: String?
)

object AudioMetadataReader {

    private const val TAG = "AudioMetadataReader"

    /**
     * Per-file diagnostic logging (TagLib property maps, parsed fields, kept-item hits) runs on
     * the library-scan hot path, and each line interpolates the file name and, in one case, the
     * whole TagLib property-key set. The templates are built before Timber checks whether the
     * line is loggable, so it is gated off entirely. Flip to true only when actively diagnosing
     * tag parsing.
     */
    private const val VERBOSE_LOGGING = false

    fun read(context: Context, uri: Uri): AudioMetadata? {
        val tempFile = createTempAudioFileFromUri(context, uri) ?: run {
            Timber.tag(TAG).w("Unable to create temp file for uri: $uri")
            return null
        }

        return try {
            read(tempFile)
        } finally {
            try {
                tempFile.delete()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed to delete temp file")
            }
        }
    }

    fun read(
        file: File,
        readArtwork: Boolean = true,
        readCustomMetadata: Boolean = false
    ): AudioMetadata? {
        val startNanos = System.nanoTime()
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val audioProperties = TagLib.getAudioProperties(fd.dup().detachFd())
                val durationMs = audioProperties?.length?.takeIf { it > 0 }?.let { it * 1000L }
                val bitrate = audioProperties?.bitrate?.takeIf { it > 0 }?.let { it * 1000 }
                val sampleRate = audioProperties?.sampleRate?.takeIf { it > 0 }

                val metadata = TagLib.getMetadata(fd.dup().detachFd(), readPictures = false)
                val propertyMap = metadata?.propertyMap ?: emptyMap()

                if (VERBOSE_LOGGING) {
                    Timber.tag(TAG).d("TagLib propertyMap keys for ${file.name}: ${propertyMap.keys}")
                }

                // TagLib's property map is kept only for fields the Rust TagFields
                // does not carry: ReplayGain, MusicBrainz IDs (ID3 UFID/TXXX, MP4
                // freeform atoms and Vorbis comments all map to these keys), rating
                // and editable custom fields (including MP4 freeform atoms).
                // Title/artist/album/albumArtist/genre/composer/lyrics/track/disc/
                // year come solely from the Rust engine below; there is no Kotlin
                // extraction of those fields for Rust-covered containers.
                val replayGainTrackGainDb = extractReplayGainDb(
                    propertyMap = propertyMap,
                    keys = listOf("REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_GAIN_DB", "R128_TRACK_GAIN")
                )
                val replayGainAlbumGainDb = extractReplayGainDb(
                    propertyMap = propertyMap,
                    keys = listOf("REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_GAIN_DB", "R128_ALBUM_GAIN")
                )
                val mbRecordingId = firstMusicBrainzId(propertyMap["MUSICBRAINZ_TRACKID"]?.asIterable())
                val mbReleaseId = firstMusicBrainzId(propertyMap["MUSICBRAINZ_ALBUMID"]?.asIterable())
                val mbArtistId = firstMusicBrainzId(propertyMap["MUSICBRAINZ_ARTISTID"]?.asIterable())
                val tagFamily = metadataTagFamily(file.extension)
                val propertyMapRating = if (readCustomMetadata) {
                    listOf("RATING", "POPULARIMETER")
                        .firstNotNullOfOrNull { key -> propertyMap[key]?.firstOrNull() }
                        ?.let { decodeRatingFromTag(it, tagFamily) }
                } else {
                    null
                }
                val customFields = if (readCustomMetadata) {
                    extractEditableCustomMetadataFields(propertyMap)
                } else {
                    emptyList()
                }

                val artwork = if (readArtwork) {
                    val pictures = TagLib.getPictures(fd.detachFd())
                    pictures.firstOrNull()?.let { picture ->
                        picture.data.takeIf { it.isNotEmpty() && isValidImageData(it) }?.let { data ->
                            AudioMetadataArtwork(
                                bytes = data,
                                mimeType = picture.mimeType.takeIf { it.isNotBlank() } ?: guessImageMimeType(data)
                            )
                        }
                    }
                } else {
                    null
                }

                // Rust is the sole source of the covered tag fields. On native
                // failure, an unrecognised container or a malformed tag header it
                // returns null and those fields stay empty/null (logged in
                // readWithRustCore); no Kotlin parser fills them in.
                val rust = readWithRustCore(file)
                if (VERBOSE_LOGGING) {
                    Timber.tag(TAG).d(
                        "Rust result for ${file.name}: title=${rust?.title}, " +
                            "artist=${rust?.artist}, album=${rust?.album}, genre=${rust?.genre}"
                    )
                }
                // Rust keeps a bare ID3v1/MP4-gnre genre code such as "(17)";
                // resolving it to a genre-table name is Kotlin-only (JAudioTagger).
                val genreNeedsTableName = rust?.genre?.let { ID3V1_GENRE_CODE_REGEX.matches(it) } == true
                // JAudioTagger is kept only for items Rust does not carry: cover
                // art TagLib missed, the ID3v1 genre-table name, and (for custom
                // metadata) rating/MusicBrainz IDs plus header duration/bitrate/
                // sample rate. It never supplies the covered tag fields.
                val needsJAudioTagger = (readArtwork && artwork == null) ||
                    genreNeedsTableName || readCustomMetadata
                val keptItems = if (needsJAudioTagger) {
                    if ((readArtwork && artwork == null) || genreNeedsTableName) {
                        PerformanceMetrics.increment(PerformanceMetrics.Counters.METADATA_FALLBACK_JAUDIOTAGGER)
                    }
                    readWithJAudioTagger(
                        file,
                        readArtwork = readArtwork,
                        readCustomMetadata = readCustomMetadata
                    )
                } else null
                val genre = if (genreNeedsTableName) {
                    keptItems?.genre?.takeIf { !ID3V1_GENRE_CODE_REGEX.matches(it) } ?: rust?.genre
                } else {
                    rust?.genre
                }

                AudioMetadata(
                    title = rust?.title,
                    artist = rust?.artist,
                    artists = rust?.artists.orEmpty(),
                    albumArtist = rust?.albumArtist,
                    album = rust?.album,
                    genre = genre,
                    composer = rust?.composer,
                    lyrics = rust?.lyrics,
                    durationMs = durationMs ?: keptItems?.durationMs,
                    trackNumber = rust?.trackNumber,
                    discNumber = rust?.discNumber,
                    year = rust?.year,
                    bitrate = bitrate ?: keptItems?.bitrate,
                    sampleRate = sampleRate ?: keptItems?.sampleRate,
                    artwork = artwork ?: keptItems?.artwork,
                    replayGainTrackGainDb = replayGainTrackGainDb,
                    replayGainAlbumGainDb = replayGainAlbumGainDb,
                    rating = keptItems?.rating ?: propertyMapRating,
                    customFields = customFields,
                    mbRecordingId = mbRecordingId ?: keptItems?.mbRecordingId,
                    mbReleaseId = mbReleaseId ?: keptItems?.mbReleaseId,
                    mbArtistId = mbArtistId ?: keptItems?.mbArtistId
                )
            }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Unable to read metadata from file: ${file.absolutePath}")
            null
        } finally {
            PerformanceMetrics.recordTiming(
                PerformanceMetrics.Timings.METADATA_READ,
                (System.nanoTime() - startNanos) / 1_000_000
            )
        }
    }

    /**
     * Rust metadata engine (ID3v2/FLAC/Ogg/MP4/WAV tag parsing), the sole
     * source of title/artist/album/albumArtist/genre/composer/lyrics/track/
     * disc/year. Reads the whole file up to 32 MB, otherwise the first 8 MB
     * where tags normally live. Returns null — leaving those fields empty,
     * with no Kotlin parser behind it — when the file cannot be read, the
     * native core is unavailable, the container is unrecognised, or the tag
     * header is malformed; the reason is logged.
     */
    internal fun readWithRustCore(file: File): AudioMetadata? {
        val bytes = runCatching {
            file.inputStream().use { input ->
                val cap = if (file.length() in 1..32L * 1024 * 1024) {
                    file.length().toInt()
                } else {
                    8 * 1024 * 1024
                }
                val buffer = ByteArray(cap)
                var total = 0
                while (total < cap) {
                    val read = input.read(buffer, total, cap - total)
                    if (read <= 0) break
                    total += read
                }
                buffer.copyOf(total)
            }
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Rust metadata: cannot read ${file.name}; covered fields stay empty")
        }.getOrNull() ?: return null
        val tags = CoreEngines.parseTags(bytes) ?: run {
            // Distinguish native failure from a container Rust does not cover
            // and from a recognised container with a malformed tag header.
            when (val container = CoreEngines.detectContainer(bytes)) {
                null -> Timber.tag(TAG).w(
                    "Rust metadata engine unavailable for ${file.name}; covered fields stay empty"
                )
                0 -> if (VERBOSE_LOGGING) {
                    Timber.tag(TAG).d("Rust metadata: unrecognised container in ${file.name}")
                }
                else -> Timber.tag(TAG).w(
                    "Rust metadata: no readable tags in ${file.name} (container $container); " +
                        "covered fields stay empty"
                )
            }
            return null
        }
        val artist = tags.artist?.takeIf { it.isNotBlank() }
        return AudioMetadata(
            title = tags.title?.takeIf { it.isNotBlank() },
            artist = artist,
            artists = listOfNotNull(artist),
            albumArtist = tags.albumArtist?.takeIf { it.isNotBlank() },
            album = tags.album?.takeIf { it.isNotBlank() },
            genre = tags.genre?.takeIf { it.isNotBlank() },
            composer = tags.composer?.takeIf { it.isNotBlank() },
            lyrics = tags.lyrics?.takeIf { it.isNotBlank() },
            durationMs = null,
            trackNumber = tags.track?.substringBefore('/')?.trim()?.toIntOrNull(),
            discNumber = tags.disc?.substringBefore('/')?.trim()?.toIntOrNull(),
            year = tags.year?.take(4)?.toIntOrNull(),
            bitrate = null,
            sampleRate = null,
            artwork = null,
        )
    }

    /**
     * JAudioTagger reader for the items the Rust engine does not carry: cover
     * art, the ID3v1 genre-table name behind a bare "(17)" genre code, rating
     * and MusicBrainz IDs (custom metadata), and header duration/bitrate/
     * sample rate. The covered tag fields (title/artist/album/albumArtist/
     * composer/lyrics/track/disc/year) are deliberately left empty here —
     * Rust is their sole source, with no Kotlin fallback behind it. Artwork is
     * decoded only when [readArtwork] is set, so library scans do not allocate
     * multi-megabyte covers for poorly tagged files.
     */
    @VisibleForTesting
    internal fun readWithJAudioTagger(
        file: File,
        readArtwork: Boolean,
        readCustomMetadata: Boolean = false
    ): AudioMetadata? {
        return try {
            java.util.logging.Logger.getLogger("org.jaudiotagger").level = java.util.logging.Level.OFF

            val audioFile = AudioFileIO.read(file)
            val tag = audioFile.tag
            val header = audioFile.audioHeader

            if (VERBOSE_LOGGING) {
                Timber.tag(TAG).d("JAudioTagger: tag class=${tag?.javaClass?.simpleName}, " +
                        "header=${header?.format}, sampleRate=${header?.sampleRateAsNumber}")
            }

            // getFirst resolves ID3v1 numeric genres such as "(17)" to the
            // genre-table name; the caller only uses this when Rust left a
            // bare numeric code, never as a genre source of its own.
            val genre = runCatching { tag?.getFirst(FieldKey.GENRE) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            val rating = if (readCustomMetadata) {
                val actualTagFamily = when (tag) {
                    is AbstractID3v2Tag, is WavTag -> MetadataTagFamily.ID3
                    is FlacTag, is VorbisCommentTag -> MetadataTagFamily.VORBIS
                    is Mp4Tag -> MetadataTagFamily.MP4
                    else -> metadataTagFamily(file.extension)
                }
                runCatching { tag?.getFirst(FieldKey.RATING) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { decodeRatingFromTag(it, actualTagFamily) }
            } else {
                null
            }

            fun mbid(key: FieldKey) = firstMusicBrainzId(runCatching { tag?.getAll(key) }.getOrNull())

            val durationMs = header?.trackLength?.takeIf { it > 0 }?.let { it * 1000L }
            val bitrate = header?.bitRateAsNumber?.takeIf { it > 0 }?.toInt()?.let { it * 1000 }
            val sampleRate = header?.sampleRateAsNumber?.takeIf { it > 0 }

            val artwork = if (readArtwork) {
                tag?.firstArtwork?.let { art ->
                    art.binaryData?.takeIf { it.isNotEmpty() && isValidImageData(it) }?.let { data ->
                        AudioMetadataArtwork(
                            bytes = data,
                            mimeType = art.mimeType?.takeIf { it.isNotBlank() } ?: guessImageMimeType(data)
                        )
                    }
                }
            } else {
                null
            }

            if (VERBOSE_LOGGING) {
                Timber.tag(TAG).d("JAudioTagger result for ${file.name}: genre=$genre, " +
                        "artwork=${artwork != null}")
            }

            AudioMetadata(
                title = null,
                artist = null,
                artists = emptyList(),
                albumArtist = null,
                album = null,
                genre = genre,
                composer = null,
                lyrics = null,
                durationMs = durationMs,
                trackNumber = null,
                discNumber = null,
                year = null,
                bitrate = bitrate,
                sampleRate = sampleRate,
                artwork = artwork,
                rating = rating,
                mbRecordingId = mbid(FieldKey.MUSICBRAINZ_TRACK_ID),
                mbReleaseId = mbid(FieldKey.MUSICBRAINZ_RELEASEID),
                mbArtistId = mbid(FieldKey.MUSICBRAINZ_ARTISTID)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "JAudioTagger kept-items read FAILED for: ${file.name}")
            null
        }
    }

    private fun extractReplayGainDb(
        propertyMap: Map<String, Array<String>>,
        keys: List<String>
    ): Float? {
        for (key in keys) {
            val rawValue = propertyMap[key]?.firstOrNull() ?: continue
            val parsedValue = parseReplayGainDb(rawValue)
            if (parsedValue != null) {
                return parsedValue
            }
        }
        return null
    }

    private fun parseReplayGainDb(rawValue: String?): Float? {
        val cleanedValue = rawValue
            ?.trim()
            ?.replace(',', '.')
            ?.replace(Regex("(?i)[dD][bB]"), "")
            ?.trim()
            ?: return null
        return cleanedValue.toFloatOrNull()
    }
}
