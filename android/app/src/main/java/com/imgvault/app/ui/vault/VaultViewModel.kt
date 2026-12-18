package com.imgvault.app.ui.vault

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultLoadResult
import com.imgvault.app.data.VaultPreview
import com.imgvault.app.data.bulk.BulkProgress
import com.imgvault.app.data.bulk.runBulk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The vault.
 *
 * The vault stays locked until the passcode unwraps the master key, so the
 * decrypted metadata never sits in memory unlocked. Locking drops the items
 * again — a locked vault must not keep showing what it just decrypted.
 */
class VaultViewModel : ViewModel() {

    private val repository = ServiceLocator.vaultRepository

    private val _locked = MutableStateFlow(true)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    private val _items = MutableStateFlow<List<VaultItem>>(emptyList())
    val items: StateFlow<List<VaultItem>> = _items.asStateFlow()

    private val _unlocking = MutableStateFlow(false)
    val unlocking: StateFlow<Boolean> = _unlocking.asStateFlow()

    /** a pull-to-refresh reload is running — the indicator spins on this */
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** null = not checked yet; false = no vault exists, offer create (parity #24) */
    private val _configExists = MutableStateFlow<Boolean?>(null)
    val configExists: StateFlow<Boolean?> = _configExists.asStateFlow()

    /** a create/change/bulk action is running */
    private val _working = MutableStateFlow(false)
    val working: StateFlow<Boolean> = _working.asStateFlow()

    /** loud result of the last management action (change/bulk) */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun clearNotice() { _notice.value = null }

    /** a bulk download in flight (parity #16, vault side) */
    private val _bulkProgress = MutableStateFlow<BulkProgress?>(null)
    val bulkProgress: StateFlow<BulkProgress?> = _bulkProgress.asStateFlow()

    /**
     * The real vault row count for the locked screen (null = not
     * read yet, or the read failed — the screen then shows no count
     * rather than a made-up one).
     */
    private val _itemCount = MutableStateFlow<Int?>(null)
    val itemCount: StateFlow<Int?> = _itemCount.asStateFlow()

    /** the decrypted previews, by item id */
    private val _previews = MutableStateFlow<Map<String, VaultPreview>>(emptyMap())
    val previews: StateFlow<Map<String, VaultPreview>> = _previews.asStateFlow()

    private val pendingPreviews = mutableSetOf<String>()
    private var previewJob: Job? = null

    /** derivations run one at a time — TeraBox throttles the whole account, so parallel derives queue behind each other anyway */
    private val derivationMutex = Mutex()

    init {
        load()
        refreshCount()
        checkConfig()
    }

    fun checkConfig() {
        viewModelScope.launch {
            _configExists.value = try {
                repository.vaultConfigExists()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
        }
    }

    /** create the vault (parity #24), then it is unlocked */
    fun createVault(passcode: String, confirm: String) {
        com.imgvault.app.data.vault.validateNewVaultPasscode(passcode, confirm)?.let {
            _error.value = it
            return
        }
        viewModelScope.launch {
            _working.value = true
            _error.value = null
            try {
                withContext(Dispatchers.IO) { repository.createVault(passcode) }
                _configExists.value = true
                apply(repository.loadVaultItems())
                _notice.value = "Vault created. If you lose this password, " +
                    "the vault cannot be recovered — there is no reset."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _error.value = error.message ?: "The vault could not be created."
                checkConfig()
            } finally {
                _working.value = false
            }
        }
    }

    /** change the passcode (parity #24): re-wrap only, items untouched */
    fun changePasscode(current: String, newPasscode: String, confirm: String) {
        com.imgvault.app.data.vault.validateNewVaultPasscode(newPasscode, confirm)?.let {
            _notice.value = it
            return
        }
        viewModelScope.launch {
            _working.value = true
            try {
                withContext(Dispatchers.IO) { repository.changePasscode(current, newPasscode) }
                _notice.value = "Vault password changed. The same password now " +
                    "unlocks the extension and web vault too."
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _notice.value = error.message ?: "The password could not be changed."
            } finally {
                _working.value = false
            }
        }
    }

    /**
     * Bulk move-out / bulk trash (parity #26): every item tried,
     * failures named with count, successes stay done.
     */
    fun bulkAction(ids: Set<String>, moveOut: Boolean, onDone: () -> Unit) {
        if (ids.isEmpty() || _working.value) return
        viewModelScope.launch {
            _working.value = true
            val failures = mutableListOf<String>()
            for (id in ids) {
                try {
                    withContext(Dispatchers.IO) {
                        if (moveOut) {
                            ServiceLocator.vaultMoveRunner.restoreFromVault(id)
                        } else {
                            val moved = ServiceLocator.galleryRepository.deleteVaultItem(id)
                            if (!moved) throw Exception("item is gone already")
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failures += error.message ?: error::class.java.simpleName
                }
            }
            _working.value = false
            _notice.value = if (failures.isEmpty()) {
                if (moveOut) "${ids.size} items moved out of the vault."
                else "${ids.size} items moved to Trash."
            } else {
                "${ids.size - failures.size} of ${ids.size} done; " +
                    "${failures.size} failed: ${failures.first()}"
            }
            onDone()
            refresh()
        }
    }

    /**
     * Bulk download (parity #16): decrypted originals to
     * Downloads/ImgVault, sequential, the 1.0.74 single-download
     * path per item (link items as .url). Counted summary in the
     * notice, first failures named.
     */
    fun bulkDownload(ids: Set<String>, onDone: () -> Unit) {
        if (ids.isEmpty() || _working.value) return
        val selected = _items.value.filter { it.id in ids }
        viewModelScope.launch {
            _working.value = true
            val result = runBulk(
                items = selected,
                labelOf = { it.pageTitle.ifBlank { it.fileName.ifBlank { it.id } } },
                onProgress = { _bulkProgress.value = it },
            ) { item ->
                if (item.decryptError != null) {
                    throw Exception(
                        "metadata could not be decrypted with this vault key",
                    )
                }
                withContext(Dispatchers.IO) {
                    if (item.isLink) {
                        val url = item.linkUrl.ifBlank {
                            throw Exception("This link item has no URL stored.")
                        }
                        val fileName = item.pageTitle.ifBlank { item.title }
                            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
                            .trim().ifBlank { "link" } + ".url"
                        ServiceLocator.itemDownloader.saveStream(
                            fileName, "text/plain", url.length.toLong(),
                        ) { out ->
                            val bytes = "[InternetShortcut]\r\nURL=$url\r\n"
                                .toByteArray(Charsets.UTF_8)
                            out.write(bytes)
                            bytes.size.toLong()
                        }
                    } else {
                        val fileName = item.fileName.ifBlank { "vault-item" }
                        ServiceLocator.itemDownloader.saveStream(
                            fileName,
                            item.mimeType.ifBlank { "application/octet-stream" },
                            item.sizeBytes,
                            onProgress = { done, total ->
                                val current = _bulkProgress.value
                                if (current != null) {
                                    _bulkProgress.value = current.copy(
                                        bytesRead = done,
                                        bytesTotal = total,
                                    )
                                }
                            },
                        ) { out ->
                            repository.downloadVaultPlaintext(item.raw) { out }
                        }
                    }
                }
                emptyList()
            }
            _bulkProgress.value = null
            _working.value = false
            _notice.value = result.summary("saved to Downloads/ImgVault")
            onDone()
        }
    }

    /** read the locked screen's count; a failure leaves it unknown, never fake */
    fun refreshCount() {
        viewModelScope.launch {
            _itemCount.value = try {
                repository.countVaultItems()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
        }
    }

    /** read the vault rows when a master key is around (it survives a restart) */
    fun load() {
        viewModelScope.launch {
            val hasKey = try {
                withContext(Dispatchers.IO) { repository.masterKey() } != null
            } catch (error: Exception) {
                _error.value = error.message
                    ?: "The stored vault key could not be read: ${error::class.java.simpleName}"
                false
            }
            if (!hasKey) {
                _locked.value = true
                _items.value = emptyList()
                return@launch
            }
            _error.value = null
            try {
                apply(repository.loadVaultItems())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // the vault cannot be read - it goes back to locked so the
                // passcode can be entered again
                _locked.value = true
                _items.value = emptyList()
                _error.value = error.message
                    ?: "The vault could not be read: ${error::class.java.simpleName}"
            }
        }
    }

    /**
     * Pull-to-refresh (parity #20): re-read the vault rows from Neon
     * while staying unlocked. A failure is named in [error] and the
     * items already on screen stay — a refresh never re-locks the
     * vault or blanks the grid. Only meaningful unlocked; locked, the
     * count refresh is the whole job.
     */
    fun refresh() {
        if (_locked.value) {
            refreshCount()
            return
        }
        viewModelScope.launch {
            _refreshing.value = true
            try {
                apply(repository.loadVaultItems())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _error.value = "Refresh failed: " +
                    (error.message ?: error::class.java.simpleName) +
                    " — showing the last loaded items."
            } finally {
                _refreshing.value = false
            }
        }
    }

    /** unwrap the master key with the passcode, then read the rows */
    fun unlock(passcode: String) {
        if (passcode.isBlank()) {
            _error.value = "Enter the vault passcode."
            return
        }
        viewModelScope.launch {
            _unlocking.value = true
            _error.value = null
            try {
                // the key derivation is deliberately slow, so it must not run on
                // the main thread
                withContext(Dispatchers.IO) { repository.unlock(passcode) }
                apply(repository.loadVaultItems())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _locked.value = true
                _error.value = error.message
                    ?: "The vault could not be unlocked: ${error::class.java.simpleName}"
            } finally {
                _unlocking.value = false
            }
        }
    }

    /** drop the master key and everything that was decrypted with it */
    fun lock() {
        try {
            repository.lock()
        } catch (error: Exception) {
            _error.value = error.message
                ?: "The vault could not be locked: ${error::class.java.simpleName}"
        }
        _items.value = emptyList()
        _previews.value = emptyMap()
        _locked.value = true
        refreshCount()
    }

    /**
     * Ask for the preview of an item.
     *
     * The grid asks for every tile it draws, so the asks are collected into
     * one query per batch: a scroll reads a page of pictures instead of one
     * request per tile.
     */
    fun requestPreview(itemId: String) {
        if (_previews.value.containsKey(itemId)) return
        synchronized(pendingPreviews) { pendingPreviews += itemId }
        if (previewJob?.isActive == true) return
        previewJob = viewModelScope.launch {
            while (true) {
                // let the tiles that are on screen ask first
                delay(PREVIEW_BATCH_DELAY_MS)
                val batch = synchronized(pendingPreviews) {
                    pendingPreviews.toList().also { pendingPreviews.clear() }
                }
                if (batch.isEmpty()) break
                val loaded = try {
                    withContext(Dispatchers.IO) { repository.loadPreviews(batch) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // one batch that cannot be read must not kill the rest
                    batch.associateWith {
                        VaultPreview.Failed(
                            error.message ?: "The preview could not be read.",
                        )
                    }
                }
                _previews.value = _previews.value + loaded
                // A vault video with no stored preview shows no thumbnail
                // until something derives one — derive it NOW, for the tiles
                // on screen, one at a time. A failed derivation keeps
                // `Missing` (the deriver logs loudly) and never blocks the
                // list; images are not derived here (upload-time snapshot
                // only — see VaultPreviewDeriver).
                val missingVideos = batch.mapNotNull { id ->
                    if (loaded[id] !is VaultPreview.Missing) null
                    else _items.value.firstOrNull { it.id == id }?.takeIf { it.isVideo }
                }
                if (missingVideos.isNotEmpty()) {
                    viewModelScope.launch {
                        derivationMutex.withLock {
                            for (item in missingVideos) {
                                if (_previews.value[item.id] !is VaultPreview.Missing) continue
                                val jpeg = withContext(Dispatchers.IO) {
                                    ServiceLocator.vaultPreviewDeriver.derive(item)
                                }
                                if (jpeg != null) {
                                    _previews.value = _previews.value + (item.id to VaultPreview.Image(jpeg))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** show what was loaded and say how many items could not be read */
    private fun apply(result: VaultLoadResult) {
        _items.value = result.items
        _itemCount.value = result.total
        _locked.value = false
        _error.value = unreadableMessage(result.failed, result.total)
    }

    /**
     * What to say about the items that could not be read.
     *
     * Nothing is hidden here: an item that was encrypted with a different vault
     * key stays visible and says so.
     */
    private fun unreadableMessage(failed: Int, total: Int): String? {
        if (failed <= 0) return null
        return "$failed of $total vault items could not be decrypted with this vault key. " +
            "They were encrypted with a different key - open them in the extension."
    }

    private companion object {
        /** how long a tile waits before its batch is fetched */
        const val PREVIEW_BATCH_DELAY_MS = 80L
    }
}
