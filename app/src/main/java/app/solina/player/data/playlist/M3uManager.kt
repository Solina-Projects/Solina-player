package app.solina.player.data.playlist

import android.content.Context
import android.net.Uri
import app.solina.player.data.model.Playlist
import app.solina.player.data.model.Song
import app.solina.player.data.repository.MusicRepository
import app.solina.player.data.rust.CoreEngines
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.IOException
import java.io.Reader
import javax.inject.Inject
import javax.inject.Singleton

internal const val MAX_M3U_CHARACTERS = 8 * 1024 * 1024

internal fun readM3uTextBounded(
    reader: Reader,
    maxCharacters: Int = MAX_M3U_CHARACTERS,
): String {
    require(maxCharacters >= 0) { "maxCharacters must not be negative" }
    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    val result = StringBuilder(minOf(maxCharacters, DEFAULT_BUFFER_SIZE))
    while (true) {
        val count = reader.read(buffer)
        if (count < 0) break
        if (count > maxCharacters - result.length) {
            throw IOException("Playlist file is too large")
        }
        result.append(buffer, 0, count)
    }
    return result.toString()
}

data class M3uParseResult(
    val playlistId: String?,
    val songIds: List<String>,
    val unresolvedEntries: List<String>,
    val ambiguousEntries: List<String>,
)

@Singleton
class M3uManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository
) {

    suspend fun parseM3u(uri: Uri): Pair<String, List<String>> {
        var playlistName = "Imported Playlist"
        val allSongs = musicRepository.getAllSongsOnce()
        val content = context.contentResolver.openInputStream(uri)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use(::readM3uTextBounded)
            .orEmpty()
        val parsed = parseContent(content, allSongs)

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                playlistName = cursor.getString(nameIndex).removeSuffix(".m3u").removeSuffix(".m3u8")
            }
        }

        return Pair(playlistName, parsed.songIds)
    }

    fun generateM3u(playlist: Playlist, songs: List<Song>): String {
        return generateContent(playlist, songs)
    }

    companion object {

        /**
         * Parses M3U [content] against [songs] via the Rust text engine, the
         * sole parse path. Throws when the native engine is unavailable so
         * callers skip/abort instead of treating the playlist as empty.
         */
        fun parseContent(content: String, songs: List<Song>): M3uParseResult {
            val rust = CoreEngines.parseM3u(
                content,
                songs.map { it.path to it.contentUriString },
            )
            if (rust == null) {
                Timber.tag("M3uManager").w("Rust M3U parser unavailable")
                throw IllegalStateException("Rust M3U parser unavailable")
            }
            return M3uParseResult(
                playlistId = rust.playlistId,
                songIds = rust.resolvedIndices.mapNotNull { songs.getOrNull(it)?.id },
                unresolvedEntries = rust.unresolved,
                ambiguousEntries = rust.ambiguous,
            )
        }

        /**
         * Generates M3U text via the Rust text engine, the sole generate
         * path. Throws when the native engine is unavailable so callers
         * abort instead of writing an empty playlist file.
         */
        fun generateContent(playlist: Playlist, songs: List<Song>): String {
            val rust = CoreEngines.generateM3u(
                playlist.id,
                songs.map { song ->
                    Triple(
                        song.duration,
                        song.artist to song.title,
                        song.path.takeIf { it.isNotBlank() } ?: song.contentUriString,
                    )
                },
            )
            if (rust == null) {
                Timber.tag("M3uManager").w("Rust M3U generator unavailable")
                throw IllegalStateException("Rust M3U generator unavailable")
            }
            return rust
        }
    }
}
