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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import javax.inject.Inject

@HiltViewModel
class HomeMediaViewModel @Inject constructor(
    musicRepository: MusicRepository,
    customization: HomeCustomizationRepository,
    bookmarks: AudioBookmarkRepository,
    preferences: UserPreferencesRepository
) : ViewModel() {
    private val sharing = SharingStarted.WhileSubscribed(5_000)
    val recentMusic = combine(
        musicRepository.getAudioFiles(),
        customization.layoutPrefsFlow.map { it.filterShortAudioInMix }.distinctUntilChanged()
    ) { songs, filter ->
        HomeMediaFilter.newest(songs, filter, 40)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, sharing, emptyList())

    val audioMarks = bookmarks.getAllBookmarksFlow().map { it.take(3) }
        .stateIn(viewModelScope, sharing, emptyList())
    val videoMarks = preferences.videoBookmarksFlow.map { it.take(3) }
        .stateIn(viewModelScope, sharing, emptyList())

    // Only the order is needed here. Avoid rebuilding the queue on position updates.
    val savedOrder = preferences.playbackQueueSnapshotFlow.map { snapshot ->
        snapshot?.items?.map { it.mediaId }.orEmpty()
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, sharing, emptyList())
}
