package app.solina.player.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.solina.player.data.model.Song
import app.solina.player.data.repository.MusicRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Favorite heart in every song row (PS Music ideas). A light ViewModel
 * scoped to the hosting screen, so each row reads the same favorite-id
 * set and toggles through the repository — the same store the full
 * player's heart uses, so both stay in sync.
 */
@HiltViewModel
class SongFavoriteViewModel @Inject constructor(
    private val musicRepository: MusicRepository
) : ViewModel() {

    val favoriteSongIds: StateFlow<Set<String>> =
        musicRepository.getFavoriteSongIdsFlow().stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            emptySet()
        )

    fun toggleFavorite(song: Song) {
        viewModelScope.launch {
            val favoriteSongId = resolveFavoriteSongId(song) ?: return@launch
            val currentlyFavorite = favoriteSongIds.value.contains(favoriteSongId)
            musicRepository.setFavoriteStatus(favoriteSongId, !currentlyFavorite)
        }
    }

    private suspend fun resolveFavoriteSongId(song: Song): String? {
        if (song.id.toLongOrNull() != null) return song.id
        if (song.contentUriString.isBlank()) return null
        return musicRepository.getSongIdByContentUri(song.contentUriString)?.toString()
    }
}
