package app.solina.player.presentation.utils

import app.solina.player.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream

/** No device-specific paths, playback URLs or credentials are transferred. */
internal object PortableQueue {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_TRACKS = 10000
    @Serializable
    private data class Entry(val title: String, val artist: String, val album: String, val duration: Long)
    private fun entry(song: Song) = Entry(song.title, song.artist, song.album, song.duration)

    fun encode(queue: List<Song>): ByteArray {
        require(queue.size in 1..MAX_TRACKS)
        return Json.encodeToString(queue.map(::entry)).encodeToByteArray().also { require(it.size <= MAX_BYTES) }
    }

    fun match(input: InputStream, library: List<Song>): Pair<List<Song>, Int> {
        val bytes = ByteArray(MAX_BYTES + 1)
        var count = 0
        while (count < bytes.size) {
            val n = input.read(bytes, count, bytes.size - count)
            if (n <= 0) break
            count += n
        }
        require(count in 1..MAX_BYTES)
        val entries = Json.decodeFromString<List<Entry>>(bytes.decodeToString(0, count))
        require(entries.size in 1..MAX_TRACKS)
        val available = library.associateBy(::entry)
        val songs = entries.mapNotNull { available[it] }
        return songs to (entries.size - songs.size)
    }
}
