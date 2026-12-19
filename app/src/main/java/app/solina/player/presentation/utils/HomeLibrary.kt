package app.solina.player.presentation.utils

import app.solina.player.data.model.Song

internal object HomeLibrary {
    fun pair(links: Map<String, String>, id: String, uri: String): Map<String, String> =
        links.filterValues { it != uri } + (id to uri)

    fun toggle(pins: List<String>, key: String) =
        if (key in pins) pins - key else listOf(key) + pins

    fun rediscover(songs: List<Song>, history: List<String>): List<Song> {
        val recent = history.take(64).toHashSet()
        val previous = history.drop(64).groupingBy { it }.eachCount()
        return songs.filterNot { it.id in recent }
            .sortedByDescending { (previous[it.id] ?: 0) * 2 + if (it.isFavorite) 1 else 0 }
            .take(12)
    }

    /** Newest partially played album, in disc and track order, starting with unheard tracks. */
    fun remainingAlbum(songs: List<Song>, history: List<String>): List<Song> {
        val byId = songs.associateBy { it.id }
        val albums = songs.filter { it.albumId > 0 && it.album.isNotBlank() }.groupBy { it.albumId }
        val heard = history.toHashSet()
        for (album in history.asSequence().mapNotNull { byId[it]?.albumId }.distinct()) {
            val tracks = albums[album] ?: continue
            val pending = tracks.filterNot { it.id in heard }
            if (pending.isNotEmpty()) return pending.sortedWith(
                compareBy<Song> { it.discNumber ?: 1 }.thenBy { it.trackNumber }.thenBy { it.title }
            )
        }
        return emptyList()
    }

    fun rank(songs: List<Song>, history: List<String>): List<Song> {
        if (history.isEmpty()) return songs
        val recent = history.take(10).toHashSet()
        val played = history.take(150).toHashSet()
        val artists = songs.asSequence().filter { it.id in played }.groupingBy { it.artist }.eachCount()
        return songs.sortedByDescending {
            (artists[it.artist] ?: 0).coerceAtMost(4) + (if (it.isFavorite) 2 else 0) -
                (if (it.id in recent) 8 else 0)
        }
    }
}
