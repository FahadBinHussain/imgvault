package com.imgvault.app.ui.trash

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.bulk.BulkProgress
import com.imgvault.app.data.bulk.runBulk
import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** what the trash screen managed to load */
sealed interface TrashUiState {
    data object Loading : TrashUiState

    /** the trashed rows; [notice] is a one-shot line (warnings, or the reason a delete failed) */
    data class Ready(val items: List<MediaItem>, val notice: String? = null) : TrashUiState

    data class Failed(val message: String) : TrashUiState
}

/**
 * The trash screen.
 *
 * A restore or a permanent delete that fails keeps the list on screen
 * and puts the reason in [TrashUiState.Ready.notice] — the row stays in
 * trash, so the user can fix the host or credentials and retry instead
 * of losing the item. Only a failed LOAD blanks the screen.
 */
class TrashViewModel : ViewModel() {

    private val repository = ServiceLocator.galleryRepository
    private val hostDeleter = ServiceLocator.hostDeleter

    private val _state = MutableStateFlow<TrashUiState>(TrashUiState.Loading)
    val state: StateFlow<TrashUiState> = _state.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** a bulk restore/delete in flight (parity #29) */
    private val _bulkProgress = MutableStateFlow<BulkProgress?>(null)
    val bulkProgress: StateFlow<BulkProgress?> = _bulkProgress.asStateFlow()

    fun load() {
        viewModelScope.launch {
            _state.value = TrashUiState.Loading
            try {
                _state.value = TrashUiState.Ready(repository.loadTrash())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.value = TrashUiState.Failed(
                    error.message ?: "The trash could not be loaded: ${error::class.java.simpleName}",
                )
            }
        }
    }

    fun restore(id: String) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val restored = repository.restoreFromTrash(id)
                val items = repository.loadTrash()
                _state.value = TrashUiState.Ready(
                    items,
                    notice = if (restored) "Item restored to the gallery." else "That item is not in trash any more.",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val items = runCatching { repository.loadTrash() }.getOrNull()
                if (items != null) {
                    _state.value = TrashUiState.Ready(items, notice = "Restore failed: ${error.message}")
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Restore failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * Restore every trashed item (the mockup's pinned Restore all).
     * One failure does not stop the rest; the notice counts what
     * came back and names how many failed.
     */
    fun restoreAll() {
        viewModelScope.launch {
            _busy.value = true
            try {
                val trashed = repository.loadTrash()
                var restored = 0
                var failed = 0
                for (item in trashed) {
                    try {
                        if (repository.restoreFromTrash(item.id)) restored++ else failed++
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failed++
                    }
                }
                _state.value = TrashUiState.Ready(
                    repository.loadTrash(),
                    notice = when {
                        trashed.isEmpty() -> "Trash is already empty."
                        failed == 0 -> "$restored item${if (restored == 1) "" else "s"} restored to the gallery."
                        else -> "$restored restored, $failed could not be restored — they stay in trash."
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val items = runCatching { repository.loadTrash() }.getOrNull()
                if (items != null) {
                    _state.value = TrashUiState.Ready(items, notice = "Restore all failed: ${error.message}")
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Restore all failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun deleteForever(id: String) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val warnings = repository.permanentlyDelete(id, hostDeleter)
                val items = repository.loadTrash()
                val notice = buildString {
                    append("Item deleted forever.")
                    if (warnings.isNotEmpty()) {
                        append(" ")
                        append(warnings.joinToString(" "))
                    }
                }
                _state.value = TrashUiState.Ready(items, notice = notice)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val items = runCatching { repository.loadTrash() }.getOrNull()
                if (items != null) {
                    _state.value = TrashUiState.Ready(items, notice = "Delete failed: ${error.message}")
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Delete failed.")
                }
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * Bulk restore of the selected items (parity #29): every item
     * tried, failures counted + named, successes stay restored.
     */
    fun restoreSelected(items: List<MediaItem>, onDone: () -> Unit) {
        if (items.isEmpty() || _busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val result = runBulk(
                    items = items,
                    labelOf = { it.title.ifBlank { it.fileName.ifBlank { it.id } } },
                    onProgress = { _bulkProgress.value = it },
                ) { item ->
                    if (!repository.restoreFromTrash(item.id)) {
                        throw Exception("not in trash any more")
                    }
                    emptyList()
                }
                _state.value = TrashUiState.Ready(
                    repository.loadTrash(),
                    notice = result.summary("restored"),
                )
                onDone()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val current = runCatching { repository.loadTrash() }.getOrNull()
                if (current != null) {
                    _state.value = TrashUiState.Ready(
                        current,
                        notice = "Bulk restore failed: ${error.message}",
                    )
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Bulk restore failed.")
                }
            } finally {
                _bulkProgress.value = null
                _busy.value = false
            }
        }
    }

    /**
     * Bulk delete-forever of the selected items (parity #29): host
     * cleanup per item, fail-closed per item (a failed host delete
     * keeps THAT row in trash), every item tried, failures counted
     * + named, host warnings kept.
     */
    fun deleteSelectedForever(items: List<MediaItem>, onDone: () -> Unit) {
        if (items.isEmpty() || _busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val result = runBulk(
                    items = items,
                    labelOf = { it.title.ifBlank { it.fileName.ifBlank { it.id } } },
                    onProgress = { _bulkProgress.value = it },
                ) { item ->
                    repository.permanentlyDelete(item.id, hostDeleter)
                }
                _state.value = TrashUiState.Ready(
                    repository.loadTrash(),
                    notice = result.summary("deleted forever"),
                )
                onDone()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val current = runCatching { repository.loadTrash() }.getOrNull()
                if (current != null) {
                    _state.value = TrashUiState.Ready(
                        current,
                        notice = "Bulk delete failed: ${error.message}",
                    )
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Bulk delete failed.")
                }
            } finally {
                _bulkProgress.value = null
                _busy.value = false
            }
        }
    }

    /**
     * Trash detail creation-date edit (parity #30) — the one
     * trashed-row update the extension supports. Returns the saved
     * item through [onSaved]; a refusal lands in the notice.
     */
    fun saveCreationDate(
        item: MediaItem,
        creationDate: String,
        onSaved: (MediaItem) -> Unit,
    ) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            try {
                val saved = repository.updateTrashedCreationDate(item.id, creationDate)
                _state.value = TrashUiState.Ready(
                    repository.loadTrash(),
                    notice = "Creation date updated.",
                )
                onSaved(saved)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val current = runCatching { repository.loadTrash() }.getOrNull()
                if (current != null) {
                    _state.value = TrashUiState.Ready(
                        current,
                        notice = "Creation date did not save: ${error.message}",
                    )
                } else {
                    _state.value = TrashUiState.Failed(
                        error.message ?: "Creation date did not save.",
                    )
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            _busy.value = true
            try {
                val result = repository.emptyTrash(hostDeleter) { _bulkProgress.value = it }
                _state.value = TrashUiState.Ready(
                    repository.loadTrash(),
                    notice = when {
                        result.total == 0 -> "Trash is already empty."
                        result.allSucceeded -> result.summary("deleted forever")
                        else -> result.summary("deleted forever") +
                            " Blocked items stay in trash — fix the named reason, then Empty trash again."
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val items = runCatching { repository.loadTrash() }.getOrNull()
                if (items != null) {
                    _state.value = TrashUiState.Ready(items, notice = "Empty trash failed: ${error.message}")
                } else {
                    _state.value = TrashUiState.Failed(error.message ?: "Empty trash failed.")
                }
            } finally {
                _bulkProgress.value = null
                _busy.value = false
            }
        }
    }
}
