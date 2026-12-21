package app.solina.player.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.solina.player.data.model.Song
import app.solina.player.data.preferences.HomeCustomizationRepository
import app.solina.player.data.preferences.UserPreferencesRepository
import app.solina.player.data.repository.AudioBookmarkRepository
import app.solina.player.data.repository.MusicRepository
import app.solina.player.presentation.utils.HomeMediaFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import app.solina.player.data.database.AudioBookmarkEntity
import app.solina.player.data.model.VideoBookmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import javax.inject.Inject

@HiltViewModel
class HomeMediaViewModel @Inject constructor(
    musicRepository: MusicRepository,
    private val tempo: app.solina.player.data.media.TrackBpmRepository,
    private val playlistStore: app.solina.player.data.preferences.PlaylistPreferencesRepository,
    customization: HomeCustomizationRepository,
    private val bookmarks: AudioBookmarkRepository,
    private val preferences: UserPreferencesRepository
) : ViewModel() {
    suspend fun saveMoment(song: Song?, videoUri: String?, position: Long, note: String) {
        val time = position.coerceAtLeast(0L)
        if (song != null) {
            bookmarks.insertBookmark(AudioBookmarkEntity(
                songId = song.id, songTitle = song.title, artistName = song.artist,
                albumArtUri = song.albumArtUriString, title = note, timestampMs = time
            ))
        } else {
            preferences.addVideoBookmark(VideoBookmark(requireNotNull(videoUri), time, note))
        }
    }

    private val sharing = SharingStarted.WhileSubscribed(5_000)
    val recentMusic = combine(
        musicRepository.getAudioFiles(),
        customization.layoutPrefsFlow.map { it.filterShortAudioInMix }.distinctUntilChanged()
    ) { songs, filter ->
        HomeMediaFilter.newest(songs, filter, 40)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, sharing, emptyList())

    val playlists = playlistStore.userPlaylistsFlow.stateIn(viewModelScope, sharing, emptyList())
    suspend fun tempoMix(candidates: List<Song>, range: IntRange): List<Song> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val result = mutableListOf<Song>()
            for (song in candidates) {
                kotlinx.coroutines.yield()
                val bpm = tempo.bpmForPath(song.path) ?: continue
                if (bpm.toInt() in range) result.add(song)
                if (result.size == 50) break
            }
            result
        }

    suspend fun saveMix(name: String, songs: List<Song>) =
        playlistStore.createPlaylist(name, songs.map { it.id })

    val audioMarks = bookmarks.getAllBookmarksFlow()
        .stateIn(viewModelScope, sharing, emptyList())
    val videoMarks = preferences.videoBookmarksFlow
        .stateIn(viewModelScope, sharing, emptyList())

    // Only the order is needed here. Avoid rebuilding the queue on position updates.
    val savedOrder = preferences.playbackQueueSnapshotFlow.map { snapshot ->
        snapshot?.items?.map { it.mediaId }.orEmpty()
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, sharing, emptyList())
}
