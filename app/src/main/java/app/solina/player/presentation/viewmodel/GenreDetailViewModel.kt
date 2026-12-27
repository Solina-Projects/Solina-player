package app.solina.player.presentation.viewmodel

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.solina.player.data.DailyMixManager
import app.solina.player.data.model.Genre
import app.solina.player.data.model.SortOption
import app.solina.player.data.model.Song
import app.solina.player.data.preferences.UserPreferencesRepository
import app.solina.player.data.repository.MusicRepository
import app.solina.player.presentation.library.SongSortStats
import app.solina.player.presentation.library.sortSongsByOption
import app.solina.player.utils.GenreParser
import app.solina.player.utils.NaturalSort
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.solina.player.di.DispatcherProvider
import javax.inject.Inject

/** Matches the name MusicRepository gives its Unknown bucket. */
private const val UNKNOWN_GENRE_NAME = "Unknown"

data class AlbumData(
    val name: String,
    val artUri: String?,
    val songs: List<Song>
)

sealed class SectionData {
    abstract val id: String

    data class ArtistSection(
        override val id: String,
        val artistName: String,
        val albums: List<AlbumData>
    ) : SectionData()

    data class AlbumSection(
        override val id: String,
        val album: AlbumData
    ) : SectionData()

    data class FlatList(
        val songs: List<Song>
    ) : SectionData() {
        override val id = "flat_list"
    }
}

/**
 * Represents a visual element in the flattened list to improve LazyColumn performance.
 */
sealed class GenreDetailListItem {
    abstract val key: String

    data class ArtistHeader(
        override val key: String,
        val artistName: String,
        val artistImageUrl: String? = null
    ) : GenreDetailListItem()

    data class AlbumHeader(
        override val key: String,
        val album: AlbumData,
        val useArtistStyle: Boolean
    ) : GenreDetailListItem()

    data class SongItem(
        override val key: String,
        val song: Song,
        val isFirstInAlbum: Boolean,
        val isLastInAlbum: Boolean,
        val isLastAlbumInSection: Boolean,
        val useArtistStyle: Boolean
    ) : GenreDetailListItem()

    data class Spacer(
        override val key: String,
        val heightDp: Int,
        val useSurfaceBackground: Boolean = false
    ) : GenreDetailListItem()

    data class Divider(
        override val key: String
    ) : GenreDetailListItem()
}

data class GenreDetailUiState(
    val genre: Genre? = null,
    val songs: List<Song> = emptyList(),
    val sortedSongs: List<Song> = emptyList(),
    val displaySections: List<SectionData> = emptyList(),
    val flattenedItems: List<GenreDetailListItem> = emptyList(),
    val sortOption: SortOption = SortOption.GenreSongArtist,
    val isLoadingGenreName: Boolean = false,
    val isLoadingSongs: Boolean = false,
    val error: String? = null
)

@HiltViewModel
class GenreDetailViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val savedStateHandle: SavedStateHandle,
    private val dispatchers: DispatcherProvider,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val dailyMixManager: DailyMixManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(GenreDetailUiState())
    val uiState: StateFlow<GenreDetailUiState> = _uiState.asStateFlow()

    private var artistMap: Map<String, String?> = emptyMap()

    init {
        savedStateHandle.get<String>("genreId")?.let { genreId ->
            val decodedGenreId = java.net.URLDecoder.decode(genreId, "UTF-8")
            loadGenreDetails(decodedGenreId)
        } ?: run {
            _uiState.update { it.copy(error = "Genre ID not found", isLoadingGenreName = false, isLoadingSongs = false) }
        }
    }

    private data class ProcessingResult(
        val genre: Genre,
        val songs: List<Song>,
        val sortedSongs: List<Song>,
        val sections: List<SectionData>,
        val flattened: List<GenreDetailListItem>
    )

    private fun loadGenreDetails(genreId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingGenreName = true, isLoadingSongs = true, error = null) }

            try {
                val initialGenre = withContext(dispatchers.default) {
                    findGenre(musicRepository.getGenres().first(), genreId)
                }
                
                if (initialGenre != null) {
                    _uiState.update { it.copy(genre = initialGenre, isLoadingGenreName = false) }
                }

                val persistedSort = SortOption.fromStorageKey(
                    userPreferencesRepository.genreSongsSortOptionFlow.first(),
                    SortOption.GENRE_SONGS,
                    SortOption.GenreSongArtist
                )
                val result = withContext(dispatchers.default) {
                    val genre = initialGenre ?: findGenre(musicRepository.getGenres().first(), genreId)
                        ?: fallbackGenre(genreId)

                    val songs = musicRepository.getMusicByGenre(genre.name).first()
                    val artists = musicRepository.getArtists().first()
                    artistMap = artists.associate { it.name.trim().lowercase() to it.imageUrl }

                    val sorted = sortSongs(songs, persistedSort)
                    val sections = buildDisplaySections(sorted, persistedSort)
                    val flattened = flattenSections(sections, artistMap)

                    ProcessingResult(genre, songs, sorted, sections, flattened)
                }

                _uiState.update {
                    it.copy(
                        genre = result.genre,
                        songs = result.songs,
                        sortedSongs = result.sortedSongs,
                        displaySections = result.sections,
                        flattenedItems = result.flattened,
                        sortOption = persistedSort,
                        isLoadingGenreName = false,
                        isLoadingSongs = false
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(
                        error = "Failed to load genre details: ${e.message}",
                        isLoadingGenreName = false,
                        isLoadingSongs = false
                    )
                }
            }
        }
    }

    /**
     * Resolves the navigation argument to a library genre. Genre tiles pass an id, while song info
     * and stats pass a genre name or a song's whole genre value, such as "Alternative; Indie Rock",
     * which opens its first genre. A placeholder such as "<unknown>" holds no genre, so it opens
     * the Unknown bucket its songs are counted in.
     */
    private fun findGenre(genres: List<Genre>, genreId: String): Genre? {
        val requestedName = GenreParser.split(genreId).firstOrNull()
            ?: return genres.find { it.id == UNKNOWN_GENRE_ID }
        val requestedKey = GenreParser.key(requestedName)
        return genres.find { it.id.equals(genreId, ignoreCase = true) }
            ?: genres.find { it.id == requestedKey }
    }

    private fun fallbackGenre(genreId: String): Genre {
        val requestedName = GenreParser.split(genreId).firstOrNull()
        val name = when {
            // getMusicByGenre lists the untagged songs for the Unknown id.
            requestedName == null -> UNKNOWN_GENRE_NAME
            // A bare id such as "hip_hop" reads better with its spaces back.
            requestedName.none(Char::isWhitespace) && '_' in requestedName ->
                requestedName.replace("_", " ").replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            else -> requestedName
        }
        return Genre(
            id = if (requestedName == null) UNKNOWN_GENRE_ID else GenreParser.key(requestedName),
            name = name,
            lightColorHex = "#9E9E9E", onLightColorHex = "#000000",
            darkColorHex = "#616161", onDarkColorHex = "#FFFFFF"
        )
    }

    /**
     * Updates the sort option and re-groups the songs.
     */
    fun updateSortOption(newSort: SortOption) {
        val currentState = _uiState.value
        if (currentState.sortOption == newSort) return

        viewModelScope.launch {
            userPreferencesRepository.setGenreSongsSortOption(newSort.storageKey)
            _uiState.update { it.copy(sortOption = newSort, isLoadingSongs = true) }
            val (updatedSections, updatedFlattened, updatedSorted) =
                withContext(dispatchers.default) {
                    val sorted = sortSongs(currentState.songs, newSort)
                    val sections = buildDisplaySections(sorted, newSort)
                    val flattened = flattenSections(sections, artistMap)
                    Triple(sections, flattened, sorted)
                }
            _uiState.update {
                it.copy(
                    sortOption = newSort,
                    displaySections = updatedSections,
                    flattenedItems = updatedFlattened,
                    sortedSongs = updatedSorted,
                    isLoadingSongs = false
                )
            }
        }
    }

    private suspend fun sortSongs(songs: List<Song>, sort: SortOption): List<Song> {
        val needsStats = sort == SortOption.GenreSongMostPlayed ||
            sort == SortOption.GenreSongMostPlayedAsc ||
            sort == SortOption.GenreSongRecentlyPlayed ||
            sort == SortOption.GenreSongRecentlyPlayedAsc
        val stats = if (needsStats) {
            dailyMixManager.getAllEngagementStats().mapValues { (_, value) ->
                SongSortStats(
                    playCount = value.playCount,
                    totalPlayDurationMs = value.totalPlayDurationMs,
                    lastPlayedTimestamp = value.lastPlayedTimestamp
                )
            }
        } else {
            emptyMap()
        }
        return sortSongsByOption(songs, sort, stats)
    }

    private fun flattenSections(sections: List<SectionData>, artistMap: Map<String, String?> = emptyMap()): List<GenreDetailListItem> {
        val items = mutableListOf<GenreDetailListItem>()
        sections.forEach { section ->
            when (section) {
                is SectionData.ArtistSection -> {
                    items.add(GenreDetailListItem.ArtistHeader(
                        key = "header_${section.id}", 
                        artistName = section.artistName,
                        artistImageUrl = artistMap[section.artistName.trim().lowercase()]
                    ))
                    section.albums.forEachIndexed { albumIndex, album ->
                        if (albumIndex > 0) {
                            items.add(GenreDetailListItem.Divider("divider_${section.id}_$albumIndex"))
                        }
                        
                        items.add(GenreDetailListItem.AlbumHeader("${section.id}_album_header_${album.name}", album, true))
                        items.add(GenreDetailListItem.Spacer("${section.id}_album_spacer_${album.name}", 10, true))
                        
                        album.songs.forEachIndexed { songIndex, song ->
                            items.add(GenreDetailListItem.SongItem(
                                key = "${section.id}_${album.name}_${song.id}",
                                song = song,
                                isFirstInAlbum = songIndex == 0,
                                isLastInAlbum = songIndex == album.songs.lastIndex,
                                isLastAlbumInSection = albumIndex == section.albums.lastIndex,
                                useArtistStyle = true
                            ))
                        }
                    }
                }
                is SectionData.AlbumSection -> {
                    val album = section.album
                    items.add(GenreDetailListItem.AlbumHeader("${section.id}_album_header_${album.name}", album, false))
                    items.add(GenreDetailListItem.Spacer("${section.id}_album_spacer_${album.name}", 10, true))
                    
                    album.songs.forEachIndexed { songIndex, song ->
                        items.add(GenreDetailListItem.SongItem(
                            key = "${section.id}_${song.id}",
                            song = song,
                            isFirstInAlbum = songIndex == 0,
                            isLastInAlbum = songIndex == album.songs.lastIndex,
                            isLastAlbumInSection = true,
                            useArtistStyle = false
                        ))
                    }
                }
                is SectionData.FlatList -> {
                    section.songs.forEach { song ->
                        items.add(GenreDetailListItem.SongItem(
                            key = "flat_${song.id}",
                            song = song,
                            isFirstInAlbum = false,
                            isLastInAlbum = false,
                            isLastAlbumInSection = false,
                            useArtistStyle = false
                        ))
                    }
                }
            }
            items.add(GenreDetailListItem.Spacer("section_spacer_${section.id}", 16))
        }
        return items
    }

    private fun buildDisplaySections(sortedSongs: List<Song>, sort: SortOption): List<SectionData> {
        fun albumData(albumSongs: List<Song>): AlbumData {
            val ordered = albumSongs.sortedWith(
                compareBy<Song> { it.discNumber?.takeIf { disc -> disc > 0 } ?: 1 }
                    .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                    .thenBy { NaturalSort.key(it.title) }
                    .thenBy { it.id }
            )
            return AlbumData(
                name = ordered.firstOrNull()?.album.orEmpty(),
                artUri = ordered.firstOrNull()?.albumArtUriString,
                songs = ordered
            )
        }
        fun albumsOf(songs: List<Song>): List<AlbumData> =
            songs.groupBy { it.albumId to it.album }
                .values
                .map(::albumData)
                .sortedWith(
                    compareBy<AlbumData> { if (NaturalSort.isUnknown(it.name)) 1 else 0 }
                        .thenBy { NaturalSort.key(it.name) }
                )

        return when (sort) {
            SortOption.GenreSongArtist, SortOption.GenreSongArtistDesc -> {
                // sortedSongs already carries group order (unknown last, direction applied);
                // groupBy preserves that first-appearance order.
                sortedSongs.groupBy { it.artist }.map { (artist, artistSongs) ->
                    SectionData.ArtistSection("artist_$artist", artist, albumsOf(artistSongs))
                }
            }
            SortOption.GenreSongAlbumArtist, SortOption.GenreSongAlbumArtistDesc -> {
                sortedSongs.groupBy { song ->
                    song.albumArtist?.takeIf { it.isNotBlank() && !NaturalSort.isUnknown(it) }
                        ?: song.artist
                }.map { (artist, artistSongs) ->
                    SectionData.ArtistSection("album_artist_$artist", artist, albumsOf(artistSongs))
                }
            }
            SortOption.GenreSongAlbum, SortOption.GenreSongAlbumDesc -> {
                sortedSongs.groupBy { it.albumId to it.album }.values.map { albumSongs ->
                    val album = albumData(albumSongs)
                    SectionData.AlbumSection(
                        "album_${albumSongs.firstOrNull()?.albumId}_${album.name}",
                        album
                    )
                }
            }
            else -> listOf(SectionData.FlatList(sortedSongs))
        }
    }

}

