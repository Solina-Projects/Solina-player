package app.solina.player.presentation.utils

import app.solina.player.data.model.Song

internal object HomeLibrary {
    fun shelfIds(pins: List<String>, links: Map<String, String>): Map<String, Set<String>> {
        val result = mutableMapOf<String, MutableSet<String>>()
        fun include(kind: String, id: String) { result.getOrPut(kind) { mutableSetOf() }.add(id) }
        for (pin in pins) {
            if (':' in pin) include(pin.substringBefore(':'), pin.substringAfter(':'))
        }
        links.forEach { (id, uri) ->
            include("SONG", id)
            include("VIDEO", uri)
        }
        return result
    }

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

    fun rank(songs: List<Song>, history: List<String>, atHour: Map<String, Int> = emptyMap()): List<Song> {
        val recent = history.take(10).toHashSet()
        val played = history.take(150).toHashSet()
        val artists = mutableMapOf<String, Int>()
        val hourly = mutableMapOf<String, Int>()
        for (song in songs) {
            val artist = song.artist.trim().lowercase()
            if (artist.isBlank() || artist == "<unknown>") continue
            if (song.id in played) artists[artist] = ((artists[artist] ?: 0) + 1).coerceAtMost(4)
            val hits = atHour[song.id] ?: continue
            hourly[artist] = ((hourly[artist] ?: 0) + hits).coerceAtMost(3)
        }
        // Fixed buckets avoid sorting the entire library and repeatedly computing scores.
        val buckets = Array(14) { mutableListOf<Song>() }
        for (song in songs) {
            val artist = song.artist.trim().lowercase()
            val score = if (song.id in recent) 0 else 1 + (artists[artist] ?: 0) +
                2 * (hourly[artist] ?: 0) + (if (song.isFavorite) 2 else 0)
            buckets[score].add(song)
        }
        return buildList(songs.size) { for (index in buckets.indices.reversed()) addAll(buckets[index]) }
    }
}
