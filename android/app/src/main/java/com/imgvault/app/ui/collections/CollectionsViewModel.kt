package com.imgvault.app.ui.collections

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.collections.Collection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** what the collections screen managed to load */
sealed interface CollectionsUiState {
    data object Loading : CollectionsUiState

    /** the collections, A–Z; [notice] is a one-shot line (the result of the last action) */
    data class Ready(
        val collections: List<Collection>,
        val notice: String? = null,
        /** cover thumbs per collection id (real item thumbs, up to 3) */
        val covers: Map<String, List<String>> = emptyMap(),
    ) : CollectionsUiState

    data class Failed(val message: String) : CollectionsUiState
}

/**
 * The collections screen.
 *
 * A failed create / rename / delete keeps the list on screen and puts
 * the reason in [CollectionsUiState.Ready.notice] — the user can fix the
 * name and retry instead of losing the list. Only a failed LOAD blanks
 * the screen. Deleting a collection never deletes its images: the
 * members just lose the assignment.
 */
class CollectionsViewModel : ViewModel() {

    private val repository = ServiceLocator.collectionsRepository

    private val _state = MutableStateFlow<CollectionsUiState>(CollectionsUiState.Loading)
    val state: StateFlow<CollectionsUiState> = _state.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** the list + its cover thumbs; a cover failure never blanks the list */
    private suspend fun ready(notice: String? = null): CollectionsUiState.Ready {
        val collections = repository.listCollections()
        val covers = runCatching { repository.coverThumbs() }.getOrDefault(emptyMap())
        return CollectionsUiState.Ready(collections, notice = notice, covers = covers)
    }

    fun load() {
        viewModelScope.launch {
            _state.value = CollectionsUiState.Loading
            try {
                _state.value = ready()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.value = CollectionsUiState.Failed(
                    error.message ?: "The collections could not be loaded: ${error::class.java.simpleName}",
                )
            }
        }
    }

    fun create(name: String, description: String) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val created = repository.createCollection(name, description)
                _state.value = ready(notice = "Collection \"${created.name}\" created.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val collections = runCatching { repository.listCollections() }.getOrNull()
                if (collections != null) {
                    _state.value = CollectionsUiState.Ready(collections, notice = "Create failed: ${error.message}")
                } else {
                    _state.value = CollectionsUiState.Failed(error.message ?: "Create failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun rename(id: String, name: String) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val renamed = repository.renameCollection(id, name)
                _state.value = ready(notice = "Renamed to \"${renamed.name}\".")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val collections = runCatching { repository.listCollections() }.getOrNull()
                if (collections != null) {
                    _state.value = CollectionsUiState.Ready(collections, notice = "Rename failed: ${error.message}")
                } else {
                    _state.value = CollectionsUiState.Failed(error.message ?: "Rename failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun delete(id: String, name: String) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val unassigned = repository.deleteCollection(id)
                _state.value = ready(
                    notice = "Collection \"$name\" deleted — $unassigned item${if (unassigned == 1) "" else "s"} kept in the gallery, unassigned.",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val collections = runCatching { repository.listCollections() }.getOrNull()
                if (collections != null) {
                    _state.value = CollectionsUiState.Ready(collections, notice = "Delete failed: ${error.message}")
                } else {
                    _state.value = CollectionsUiState.Failed(error.message ?: "Delete failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }
}
