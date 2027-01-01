package com.imgvault.app.ui.resolve

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.resolve.RESOLVE_HOST_ORDER
import com.imgvault.app.data.resolve.ResolveBucket
import com.imgvault.app.data.resolve.ResolveEntry
import com.imgvault.app.data.resolve.ResolveHostFile
import com.imgvault.app.data.resolve.ResolveHostResult
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.brokenHostRetryPlan
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.missingHostRetryConfigFromSettings
import com.imgvault.app.data.upload.missingHostRetryPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ResolveUiState(
    val selected: UploadDestination = UploadDestination.TERABOX,
    val results: Map<UploadDestination, ResolveHostResult> = emptyMap(),
    val allItems: List<MediaItem> = emptyList(),
    /** host whose live check is running, if any */
    val checking: UploadDestination? = null,
    val progress: String = "",
    /** entry key whose action is running (re-upload/delete/link/…) */
    val busyKey: String = "",
    val message: String = "",
    val error: String = "",
) {
    val selectedResult: ResolveHostResult? get() = results[selected]
    val busy: Boolean get() = checking != null || busyKey.isNotEmpty()
}

/**
 * Resolve screen state (parity #15). A failed check CLEARS that
 * host's previous result — stale counts next to a fresh error
 * would read as current truth. Actions re-check the host from
 * fresh rows after they land, never just filter the local list.
 */
class ResolveViewModel : ViewModel() {
    private val repository = ServiceLocator.resolveRepository

    private val _state = MutableStateFlow(ResolveUiState())
    val state: StateFlow<ResolveUiState> = _state.asStateFlow()

    init {
        check(UploadDestination.TERABOX)
    }

    fun select(destination: UploadDestination) {
        if (_state.value.busy) return
        _state.update { it.copy(selected = destination, message = "", error = "") }
        if (destination !in _state.value.results) check(destination)
    }

    fun check(destination: UploadDestination = _state.value.selected) {
        if (_state.value.busy) return
        viewModelScope.launch {
            runCheck(destination)
        }
    }

    fun checkAll() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val failures = mutableListOf<String>()
            for (destination in RESOLVE_HOST_ORDER) {
                _state.update { it.copy(selected = destination) }
                val failure = runCheck(destination, quiet = true)
                if (failure.isNotEmpty()) {
                    failures += "${hostLabel(destination.hostKey)}: $failure"
                }
            }
            _state.update {
                it.copy(
                    selected = UploadDestination.TERABOX,
                    message = if (failures.isEmpty()) {
                        "All six hosts checked live."
                    } else {
                        ""
                    },
                    error = if (failures.isEmpty()) {
                        ""
                    } else {
                        "Some hosts could not be checked — ${failures.joinToString(" · ")}"
                    },
                )
            }
        }
    }

    /** returns the failure message, or "" on success */
    private suspend fun runCheck(
        destination: UploadDestination,
        quiet: Boolean = false,
    ): String {
        _state.update {
            it.copy(
                checking = destination,
                progress = "Checking ${hostLabel(destination.hostKey)} live…",
                message = if (quiet) it.message else "",
                error = if (quiet) it.error else "",
            )
        }
        return try {
            val outcome = repository.check(destination) { progress ->
                _state.update { it.copy(progress = progress) }
            }
            _state.update {
                it.copy(
                    results = it.results + (destination to outcome.result),
                    allItems = outcome.allItems,
                    checking = null,
                    progress = "",
                )
            }
            ""
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = error.message
                ?: "${hostLabel(destination.hostKey)} check failed: ${error::class.java.simpleName}"
            _state.update {
                it.copy(
                    results = it.results - destination,
                    checking = null,
                    progress = "",
                    error = if (quiet) it.error else message,
                )
            }
            message
        }
    }

    fun reupload(context: Context, entry: ResolveEntry) {
        val item = entry.item ?: return
        runAction(entry.key, "Re-uploading to ${hostLabel(entry.destination.hostKey)}…") {
            repository.reupload(
                context = context,
                item = item,
                destination = entry.destination,
                replaceExisting = entry.bucket == ResolveBucket.BROKEN,
            ) { progress -> _state.update { it.copy(progress = progress) } }
            "Stored on ${hostLabel(entry.destination.hostKey)}: ${entry.title}"
        }
    }

    /**
     * Resolve every broken + missing row on the selected host,
     * sequentially, continuing past failures (the extension's
     * per-tab resolve-all). Ineligible rows are counted with the
     * first named reason; the host re-checks at the end.
     */
    fun resolveAll(context: Context) {
        val current = _state.value
        if (current.busy) return
        val destination = current.selected
        val targets = current.selectedResult?.entries.orEmpty().filter {
            (it.bucket == ResolveBucket.BROKEN || it.bucket == ResolveBucket.MISSING) &&
                it.item != null
        }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            _state.update {
                it.copy(
                    busyKey = "resolve-all",
                    message = "",
                    error = "",
                    progress = "Resolving ${targets.size} ${hostLabel(destination.hostKey)} rows…",
                )
            }
            val config = missingHostRetryConfigFromSettings()
            var done = 0
            var skipped = 0
            var failed = 0
            var firstReason = ""
            for ((index, entry) in targets.withIndex()) {
                val item = entry.item ?: continue
                val plan = if (entry.bucket == ResolveBucket.BROKEN) {
                    brokenHostRetryPlan(item, destination, config)
                } else {
                    missingHostRetryPlan(item, destination, config)
                }
                if (!plan.eligible) {
                    skipped++
                    if (firstReason.isEmpty()) firstReason = plan.reason
                    continue
                }
                _state.update {
                    it.copy(
                        progress = "Resolving ${index + 1} of ${targets.size}: ${entry.title}",
                    )
                }
                try {
                    repository.reupload(
                        context = context,
                        item = item,
                        destination = destination,
                        replaceExisting = entry.bucket == ResolveBucket.BROKEN,
                    ) { progress -> _state.update { state -> state.copy(progress = progress) } }
                    done++
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failed++
                    if (firstReason.isEmpty()) {
                        firstReason = error.message ?: error::class.java.simpleName
                    }
                }
            }
            _state.update { it.copy(busyKey = "", progress = "") }
            val summary = "Resolve all on ${hostLabel(destination.hostKey)}: " +
                "$done stored, $skipped skipped, $failed failed" +
                if (firstReason.isNotEmpty()) " — first reason: $firstReason" else ""
            val failure = runCheck(destination, quiet = true)
            _state.update {
                it.copy(
                    message = summary,
                    error = if (failure.isEmpty()) "" else "Re-check failed: $failure",
                )
            }
        }
    }

    fun removeDeadReference(entry: ResolveEntry) {
        val item = entry.item ?: return
        runAction(entry.key, "Removing the dead reference…") {
            repository.removeDeadReference(item.id, entry.destination)
            "Dead ${hostLabel(entry.destination.hostKey)} reference removed: ${entry.title}"
        }
    }

    fun setDismissed(entry: ResolveEntry, dismissed: Boolean) {
        val item = entry.item ?: return
        runAction(entry.key, if (dismissed) "Dismissing…" else "Undismissing…") {
            repository.setUnsupportedDismissed(item.id, entry.destination, dismissed)
            if (dismissed) {
                "Dismissed: ${entry.title} (the host rejection stays on record)"
            } else {
                "Back in the unsupported list: ${entry.title}"
            }
        }
    }

    fun deleteOrphan(entry: ResolveEntry) {
        val file = entry.file ?: return
        runAction(entry.key, "Deleting the orphan…") {
            repository.deleteOrphan(file)
            "Orphan deleted from ${hostLabel(entry.destination.hostKey)}: ${file.displayName}"
        }
    }

    fun addOrphanToGallery(entry: ResolveEntry) {
        val file = entry.file ?: return
        runAction(entry.key, "Adding the orphan to the gallery…") {
            val item = repository.addOrphanToGallery(file)
            "Added to gallery: " +
                item.title.ifBlank { item.fileName }.ifBlank { file.displayName }
        }
    }

    fun linkOrphan(entry: ResolveEntry, candidate: MediaItem) {
        val file = entry.file ?: return
        runAction(entry.key, "Linking the orphan…") {
            repository.linkOrphan(file, candidate.id)
            "Linked ${file.displayName} to " +
                candidate.title.ifBlank { candidate.fileName }.ifBlank { candidate.id }
        }
    }

    private fun runAction(
        key: String,
        progress: String,
        block: suspend () -> String,
    ) {
        if (_state.value.busy) return
        val destination = _state.value.selected
        viewModelScope.launch {
            _state.update {
                it.copy(busyKey = key, progress = progress, message = "", error = "")
            }
            try {
                val message = block()
                _state.update { it.copy(busyKey = "", progress = "") }
                val failure = runCheck(destination, quiet = true)
                _state.update {
                    it.copy(
                        message = message,
                        error = if (failure.isEmpty()) "" else "Re-check failed: $failure",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        busyKey = "",
                        progress = "",
                        error = error.message
                            ?: "The action failed: ${error::class.java.simpleName}",
                    )
                }
            }
        }
    }
}
