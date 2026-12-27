package app.solina.player.presentation.viewmodel

import android.content.ComponentCallbacks2
import android.os.Trace
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import app.solina.player.data.model.Album
import app.solina.player.data.model.Artist
import app.solina.player.data.model.Genre
import app.solina.player.data.model.LibraryTabId
import app.solina.player.data.model.MusicFolder
import app.solina.player.data.model.Song
import app.solina.player.data.model.SortOption
import app.solina.player.utils.NaturalSort
import app.solina.player.data.preferences.UserPreferencesRepository
import app.solina.player.data.repository.MusicRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val ENABLE_FOLDERS_STORAGE_FILTER = false
/** [app.solina.player.data.model.Genre.id] of the bucket for songs without a genre tag. */
internal const val UNKNOWN_GENRE_ID = "unknown"

/**
 * Orders genres for the Library's Genres tab. The Unknown bucket (songs without a genre tag)
 * always stays last, whatever the sort.
 */
internal fun sortGenresList(genres: List<Genre>, sortOption: SortOption): List<Genre> {
    val (unknown, known) = genres.partition { it.id == UNKNOWN_GENRE_ID }
    val byName = compareBy<Genre> { NaturalSort.key(it.name) }.thenBy { it.id }
    val sorted = when (sortOption) {
        SortOption.GenreNameZA -> known.sortedWith(
            compareByDescending<Genre> { NaturalSort.key(it.name) }.thenBy { it.id }
        )
        SortOption.GenreSongCountDesc -> known.sortedWith(
            compareByDescending<Genre> { it.songCount }.then(byName)
        )
        SortOption.GenreSongCountAsc -> known.sortedWith(
            compareBy<Genre> { it.songCount }.then(byName)
        )
        else -> known.sortedWith(byName)
    }
    return sorted + unknown
}

/** The Genres tab's list together with the sort it was ordered by. */
@Immutable
data class LibraryGenresState(
    val genres: ImmutableList<Genre>,
    val sortOption: SortOption
)

/**
 * Manages the data state of the music library: Songs, Albums, Artists, Folders.
 * Handles loading from Repository and applying SortOptions.
 */
@Singleton
class LibraryStateHolder @Inject constructor(
    private val musicRepository: MusicRepository,
    private val userPreferencesRepository: UserPreferencesRepository
) {

    private val _allSongs = MutableStateFlow<ImmutableList<Song>>(persistentListOf())
    val allSongs = _allSongs.asStateFlow()

    private val _allSongsById = MutableStateFlow<Map<String, Song>>(emptyMap())
    val allSongsById = _allSongsById.asStateFlow()

    private val _albums = MutableStateFlow<ImmutableList<Album>>(persistentListOf())
    val albums = _albums.asStateFlow()

    private val _artists = MutableStateFlow<ImmutableList<Artist>>(persistentListOf())
    val artists = _artists.asStateFlow()

    private val _musicFolders = MutableStateFlow<ImmutableList<MusicFolder>>(persistentListOf())
    val musicFolders = _musicFolders.asStateFlow()

    private val _isLoadingLibrary = MutableStateFlow(false)
    val isLoadingLibrary = _isLoadingLibrary.asStateFlow()

    private val _isLoadingCategories = MutableStateFlow(false)
    val isLoadingCategories = _isLoadingCategories.asStateFlow()

    private val _currentSongSortOption = MutableStateFlow<SortOption>(SortOption.SongTitleAZ)
    val currentSongSortOption = _currentSongSortOption.asStateFlow()

    private val _currentStorageFilter = MutableStateFlow(app.solina.player.data.model.StorageFilter.ALL)
    val currentStorageFilter = _currentStorageFilter.asStateFlow()

    /**
     * Effective storage filter that accounts for the "hide local media" preference.
     * When hideLocalMedia is true, forces ONLINE filter (excludes source_type = 0).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val effectiveStorageFilter: kotlinx.coroutines.flow.Flow<app.solina.player.data.model.StorageFilter> =
        kotlinx.coroutines.flow.combine(
            _currentStorageFilter,
            userPreferencesRepository.hideLocalMediaFlow
        ) { filter, hideLocal ->
            if (hideLocal) app.solina.player.data.model.StorageFilter.ONLINE else filter
        }

    private fun effectiveFoldersStorageFilter(
        selectedFilter: app.solina.player.data.model.StorageFilter
    ): app.solina.player.data.model.StorageFilter {
        return if (ENABLE_FOLDERS_STORAGE_FILTER) {
            selectedFilter
        } else {
            app.solina.player.data.model.StorageFilter.OFFLINE
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val songsPagingFlow: kotlinx.coroutines.flow.Flow<androidx.paging.PagingData<Song>> =
        kotlinx.coroutines.flow.combine(_currentSongSortOption, effectiveStorageFilter) { sort, filter ->
            sort to filter
        }.flatMapLatest { (sortOption, filter) ->
            musicRepository.getPaginatedSongs(sortOption, filter)
        }
        .flowOn(Dispatchers.IO)

    private val _currentAlbumSortOption = MutableStateFlow<SortOption>(SortOption.AlbumTitleAZ)
    val currentAlbumSortOption = _currentAlbumSortOption.asStateFlow()

    private val _currentArtistSortOption = MutableStateFlow<SortOption>(SortOption.ArtistNameAZ)
    val currentArtistSortOption = _currentArtistSortOption.asStateFlow()

    private val _currentFolderSortOption = MutableStateFlow<SortOption>(SortOption.FolderNameAZ)
    val currentFolderSortOption = _currentFolderSortOption.asStateFlow()

    private val _currentFolderSongSortOption = MutableStateFlow<SortOption>(SortOption.FolderSongTitleAZ)
    val currentFolderSongSortOption = _currentFolderSongSortOption.asStateFlow()

    private val _currentFavoriteSortOption = MutableStateFlow<SortOption>(SortOption.LikedSongDateLiked)
    val currentFavoriteSortOption = _currentFavoriteSortOption.asStateFlow()

    private val _currentGenreSortOption = MutableStateFlow<SortOption>(SortOption.GenreNameAZ)
    val currentGenreSortOption = _currentGenreSortOption.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val albumsPagingFlow: kotlinx.coroutines.flow.Flow<androidx.paging.PagingData<Album>> =
        kotlinx.coroutines.flow.combine(
            _currentAlbumSortOption,
            effectiveStorageFilter,
            userPreferencesRepository.minTracksPerAlbumFlow
        ) { sort, filter, minTracks ->
            Triple(sort, filter, minTracks)
        }.flatMapLatest { (sortOption, filter, minTracks) ->
            musicRepository.getPaginatedAlbums(sortOption, filter, minTracks)
        }
        .flowOn(Dispatchers.IO)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val artistsPagingFlow: kotlinx.coroutines.flow.Flow<androidx.paging.PagingData<Artist>> =
        kotlinx.coroutines.flow.combine(_currentArtistSortOption, effectiveStorageFilter) { sort, filter ->
            sort to filter
        }.flatMapLatest { (sortOption, filter) ->
            musicRepository.getPaginatedArtists(sortOption, filter)
        }
        .flowOn(Dispatchers.IO)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val favoritesPagingFlow: kotlinx.coroutines.flow.Flow<androidx.paging.PagingData<Song>> =
        kotlinx.coroutines.flow.combine(_currentFavoriteSortOption, effectiveStorageFilter) { sort, filter ->
            sort to filter
        }.flatMapLatest { (sortOption, storageFilter) ->
            musicRepository.getPaginatedFavoriteSongs(sortOption, storageFilter)
        }
        .flowOn(Dispatchers.IO)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val favoriteSongCountFlow: kotlinx.coroutines.flow.Flow<Int> = effectiveStorageFilter
        .flatMapLatest { filter -> musicRepository.getFavoriteSongCountFlow(filter) }
        .flowOn(Dispatchers.IO)

    // Genre already carries its colors and song count, so equal lists can be dropped here.
    val genres: kotlinx.coroutines.flow.Flow<ImmutableList<Genre>> =
        musicRepository.getGenres()
            .distinctUntilChanged()
            .map { genres -> genres.toImmutableList() }
            .flowOn(Dispatchers.Default)


    private var scope: CoroutineScope? = null
    private val owners = OwnerStack<CoroutineScope> { it }

    fun initialize(scope: CoroutineScope) {
        owners.push(scope)
        this.scope = scope
        scope.launch {
            val songSortKey = userPreferencesRepository.songsSortOptionFlow.first()
            _currentSongSortOption.value = SortOption.SONGS.find { it.storageKey == songSortKey } ?: SortOption.SongDefaultOrder

            val albumSortKey = userPreferencesRepository.albumsSortOptionFlow.first()
            _currentAlbumSortOption.value = SortOption.ALBUMS.find { it.storageKey == albumSortKey } ?: SortOption.AlbumTitleAZ

            val artistSortKey = userPreferencesRepository.artistsSortOptionFlow.first()
            _currentArtistSortOption.value = SortOption.ARTISTS.find { it.storageKey == artistSortKey } ?: SortOption.ArtistNameAZ

            val folderSortKey = userPreferencesRepository.foldersSortOptionFlow.first()
            _currentFolderSortOption.value = SortOption.FOLDERS.find { it.storageKey == folderSortKey } ?: SortOption.FolderNameAZ

            val folderSongSortKey = userPreferencesRepository.folderSongsSortOptionFlow.first()
            _currentFolderSongSortOption.value = SortOption.FOLDER_SONGS.find { it.storageKey == folderSongSortKey } ?: SortOption.FolderSongTitleAZ

            val likedSortKey = userPreferencesRepository.likedSongsSortOptionFlow.first()
            _currentFavoriteSortOption.value = SortOption.LIKED.find { it.storageKey == likedSortKey } ?: SortOption.LikedSongDateLiked

            val genreSortKey = userPreferencesRepository.genresSortOptionFlow.first()
            _currentGenreSortOption.value = SortOption.GENRES.find { it.storageKey == genreSortKey } ?: SortOption.GenreNameAZ

            _currentStorageFilter.value = userPreferencesRepository.lastStorageFilterFlow.first()
        }
    }

    fun onCleared(owner: CoroutineScope) {
        // A stale PlayerViewModel clearing leaves the newer binding alone; the current one
        // clearing hands the holder back to the previous live PlayerViewModel. Going scope-less
        // instead would make sorting and library loading silently no-op until process restart.
        owners.remove(owner) { next -> scope = next }
        // The library collectors die with the scope they were launched in, whichever binding
        // that was, so move them to the scope that is current now.
        if (observerScope === owner) {
            cancelLibraryObservers()
            if (scope != null) startObservingLibraryData()
        }
    }

    private var songsJob: Job? = null
    private var albumsJob: Job? = null
    private var artistsJob: Job? = null
    private var foldersJob: Job? = null
    /** The scope the library collectors were launched in, or null while they are stopped. */
    private var observerScope: CoroutineScope? = null
    @Volatile
    private var needsReloadAfterTrim: Boolean = false

    fun startObservingLibraryData() {
        if (
            songsJob?.isActive == true &&
            albumsJob?.isActive == true &&
            artistsJob?.isActive == true &&
            foldersJob?.isActive == true
        ) {
            return
        }

        Timber.tag("LibraryStateHolder").d("startObservingLibraryData called.")
        needsReloadAfterTrim = false
        observerScope = scope

        songsJob = scope?.launch {
            _isLoadingLibrary.value = true
            musicRepository.getAudioFiles().conflate().collect { songs ->
                val immutableSongs = withContext(Dispatchers.Default) { songs.toImmutableList() }
                val songsMap = withContext(Dispatchers.Default) { songs.associateBy { it.id } }

                _allSongs.value = immutableSongs
                _allSongsById.value = songsMap

                sortSongs(_currentSongSortOption.value, persist = false)
                _isLoadingLibrary.value = false
            }
        }

        albumsJob = scope?.launch {
            _isLoadingCategories.value = true
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            kotlinx.coroutines.flow.combine(
                effectiveStorageFilter,
                userPreferencesRepository.minTracksPerAlbumFlow
            ) { filter, minTracks ->
                filter to minTracks
            }.flatMapLatest { (filter, minTracks) ->
                musicRepository.getAlbums(filter, minTracks)
            }.conflate().collect { albums ->
                val sortedAlbums = withContext(Dispatchers.Default) {
                    sortAlbumsList(albums, _currentAlbumSortOption.value).toImmutableList()
                }
                _albums.value = sortedAlbums
                _isLoadingCategories.value = false
            }
        }

        artistsJob = scope?.launch {
            _isLoadingCategories.value = true
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            effectiveStorageFilter.flatMapLatest { filter ->
                musicRepository.getArtists(filter)
            }.conflate().collect { artists ->
                val sortedArtists = withContext(Dispatchers.Default) {
                    sortArtistsList(artists, _currentArtistSortOption.value).toImmutableList()
                }
                _artists.value = sortedArtists
                _isLoadingCategories.value = false
            }
        }

        foldersJob = scope?.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            effectiveStorageFilter.flatMapLatest { filter ->
                musicRepository.getMusicFolders(effectiveFoldersStorageFilter(filter))
            }.conflate().collect { folders ->
                val sortedFolders = withContext(Dispatchers.Default) {
                    sortFoldersList(folders, _currentFolderSortOption.value).toImmutableList()
                }
                _musicFolders.value = sortedFolders
            }
        }
    }

    fun loadSongsFromRepository() {
        startObservingLibraryData()
    }

    fun loadAlbumsFromRepository() {
        startObservingLibraryData()
    }

    fun loadArtistsFromRepository() {
        startObservingLibraryData()
    }

    fun loadFoldersFromRepository() {
        startObservingLibraryData()
    }

    fun loadSongsIfNeeded() {
        startObservingLibraryData()
    }

    fun loadAlbumsIfNeeded() {
        startObservingLibraryData()
    }

    fun loadArtistsIfNeeded() {
        startObservingLibraryData()
    }

    fun sortSongs(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentSongSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setSongsSortOption(sortOption.storageKey)
            }
            _currentSongSortOption.value = sortOption
        }
    }

    fun sortAlbums(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentAlbumSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setAlbumsSortOption(sortOption.storageKey)
            }
            _currentAlbumSortOption.value = sortOption

            val sorted = withContext(Dispatchers.Default) {
                sortAlbumsList(_albums.value, sortOption).toImmutableList()
            }
            _albums.value = sorted
        }
    }

    fun sortArtists(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentArtistSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setArtistsSortOption(sortOption.storageKey)
            }
            _currentArtistSortOption.value = sortOption

            val sorted = withContext(Dispatchers.Default) {
                sortArtistsList(_artists.value, sortOption).toImmutableList()
            }
            _artists.value = sorted
        }
    }

    fun sortFolders(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentFolderSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setFoldersSortOption(sortOption.storageKey)
            }
            _currentFolderSortOption.value = sortOption

            val sorted = withContext(Dispatchers.Default) {
                sortFoldersList(_musicFolders.value, sortOption).toImmutableList()
            }
            _musicFolders.value = sorted
        }
    }

    /** The Folders tab orders the open folder's songs itself; this only stores the choice. */
    fun sortFolderSongs(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentFolderSongSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setFolderSongsSortOption(sortOption.storageKey)
            }
            _currentFolderSongSortOption.value = sortOption
        }
    }

    /** The Genres tab sorts the in-memory genre list itself, so only the option changes here. */
    fun sortGenres(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentGenreSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setGenresSortOption(sortOption.storageKey)
            }
            _currentGenreSortOption.value = sortOption
        }
    }

    private fun sortAlbumsList(albums: Iterable<Album>, sortOption: SortOption): List<Album> {
        val titleTieBreak = compareBy<Album> { NaturalSort.key(it.title) }
            .thenBy { NaturalSort.key(it.artist) }
            .thenBy { it.id }
        fun unknownBucket(value: String): Int =
            if (NaturalSort.isUnknown(value)) 1 else 0
        return when (sortOption) {
            SortOption.AlbumTitleAZ -> albums.sortedWith(
                compareBy<Album> { unknownBucket(it.title) }.then(titleTieBreak)
            )
            SortOption.AlbumTitleZA -> albums.sortedWith(
                compareBy<Album> { unknownBucket(it.title) }
                    .thenByDescending { NaturalSort.key(it.title) }
                    .thenBy { NaturalSort.key(it.artist) }
                    .thenBy { it.id }
            )
            SortOption.AlbumArtist -> albums.sortedWith(
                compareBy<Album> {
                    unknownBucket(it.albumArtist?.takeIf { name -> name.isNotBlank() } ?: it.artist)
                }.thenBy {
                    NaturalSort.albumArtistKey(it.albumArtist, it.artist)
                }.then(titleTieBreak)
            )
            SortOption.AlbumArtistDesc -> albums.sortedWith(
                compareBy<Album> {
                    unknownBucket(it.albumArtist?.takeIf { name -> name.isNotBlank() } ?: it.artist)
                }.thenByDescending {
                    NaturalSort.albumArtistKey(it.albumArtist, it.artist)
                }.then(titleTieBreak)
            )
            SortOption.AlbumReleaseYear -> albums.sortedWith(
                compareBy<Album> { if (it.year <= 0) 1 else 0 }
                    .thenByDescending { it.year }
                    .then(titleTieBreak)
            )
            SortOption.AlbumReleaseYearAsc -> albums.sortedWith(
                compareBy<Album> { if (it.year <= 0) 1 else 0 }
                    .thenBy { it.year }
                    .then(titleTieBreak)
            )
            SortOption.AlbumDateAdded -> albums.sortedWith(
                compareByDescending<Album> { it.dateAdded }.then(titleTieBreak)
            )
            SortOption.AlbumDateAddedAsc -> albums.sortedWith(
                compareBy<Album> { it.dateAdded }.then(titleTieBreak)
            )
            SortOption.AlbumSizeAsc -> albums.sortedWith(
                compareBy<Album> { it.songCount }.then(titleTieBreak)
            )
            SortOption.AlbumSizeDesc -> albums.sortedWith(
                compareByDescending<Album> { it.songCount }.then(titleTieBreak)
            )
            else -> albums.toList()
        }
    }

    private fun sortArtistsList(artists: Iterable<Artist>, sortOption: SortOption): List<Artist> {
        val nameTieBreak = compareBy<Artist> { NaturalSort.key(it.name) }.thenBy { it.id }
        fun unknownBucket(artist: Artist): Int =
            if (NaturalSort.isUnknown(artist.name)) 1 else 0
        return when (sortOption) {
            SortOption.ArtistNameAZ -> artists.sortedWith(
                compareBy<Artist> { unknownBucket(it) }.then(nameTieBreak)
            )
            SortOption.ArtistNameZA -> artists.sortedWith(
                compareBy<Artist> { unknownBucket(it) }
                    .thenByDescending { NaturalSort.key(it.name) }
                    .thenBy { it.id }
            )
            SortOption.ArtistNumSongsDesc -> artists.sortedWith(
                compareByDescending<Artist> { it.songCount }.then(nameTieBreak)
            )
            SortOption.ArtistNumSongsAsc -> artists.sortedWith(
                compareBy<Artist> { it.songCount }.then(nameTieBreak)
            )
            else -> artists.toList()
        }
    }

    private fun sortFoldersList(folders: Iterable<MusicFolder>, sortOption: SortOption): List<MusicFolder> {
        val nameTieBreak = compareBy<MusicFolder> { NaturalSort.key(it.name) }
            .thenBy { NaturalSort.key(it.path) }
            .thenBy { it.path }
        return when (sortOption) {
            SortOption.FolderNameAZ -> folders.sortedWith(nameTieBreak)
            SortOption.FolderNameZA -> folders.sortedWith(
                compareByDescending<MusicFolder> { NaturalSort.key(it.name) }
                    .thenBy { NaturalSort.key(it.path) }
                    .thenBy { it.path }
            )
            SortOption.FolderSongCountAsc -> folders.sortedWith(
                compareBy<MusicFolder> { it.totalSongCount }.then(nameTieBreak)
            )
            SortOption.FolderSongCountDesc -> folders.sortedWith(
                compareByDescending<MusicFolder> { it.totalSongCount }.then(nameTieBreak)
            )
            SortOption.FolderSubdirCountAsc -> folders.sortedWith(
                compareBy<MusicFolder> { it.totalSubFolderCount }.then(nameTieBreak)
            )
            SortOption.FolderSubdirCountDesc -> folders.sortedWith(
                compareByDescending<MusicFolder> { it.totalSubFolderCount }.then(nameTieBreak)
            )
            else -> folders.toList()
        }
    }

    fun sortFavoriteSongs(sortOption: SortOption, persist: Boolean = true) {
        scope?.launch {
            if (persist && _currentFavoriteSortOption.value.storageKey == sortOption.storageKey) {
                return@launch
            }
            if (persist) {
                userPreferencesRepository.setLikedSongsSortOption(sortOption.storageKey)
            }
            _currentFavoriteSortOption.value = sortOption
        }
    }

    /**
     * Updates a single song in the in-memory list.
     * Used effectively after metadata edits to reflect changes immediately.
     */
    fun updateSong(updatedSong: Song) {
        _allSongs.update { currentList ->
            currentList.map { if (it.id == updatedSong.id) updatedSong else it }.toImmutableList()
        }
    }

    fun removeSong(songId: String) {
        _allSongs.update { currentList ->
            currentList.filter { it.id != songId }.toImmutableList()
        }
    }

    fun setStorageFilter(filter: app.solina.player.data.model.StorageFilter) {
        _currentStorageFilter.value = filter
        scope?.launch {
            userPreferencesRepository.saveLastStorageFilter(filter)
        }
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        val shouldReleaseLibraryState =
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        if (!shouldReleaseLibraryState) return

        val hasLoadedData =
            _allSongs.value.isNotEmpty() ||
                _albums.value.isNotEmpty() ||
                _artists.value.isNotEmpty() ||
                _musicFolders.value.isNotEmpty()
        val hasActiveCollectors =
            songsJob?.isActive == true ||
                albumsJob?.isActive == true ||
                artistsJob?.isActive == true ||
                foldersJob?.isActive == true
        if (!hasLoadedData && !hasActiveCollectors) return

        cancelLibraryObservers()

        _allSongs.value = persistentListOf()
        _allSongsById.value = emptyMap()
        _albums.value = persistentListOf()
        _artists.value = persistentListOf()
        _musicFolders.value = persistentListOf()
        _isLoadingLibrary.value = false
        _isLoadingCategories.value = false
        needsReloadAfterTrim = true
    }

    fun restoreAfterTrimIfNeeded() {
        if (!needsReloadAfterTrim || scope == null) return
        startObservingLibraryData()
    }

    private fun cancelLibraryObservers() {
        songsJob?.cancel()
        albumsJob?.cancel()
        artistsJob?.cancel()
        foldersJob?.cancel()
        songsJob = null
        albumsJob = null
        artistsJob = null
        foldersJob = null
        observerScope = null
    }
}
