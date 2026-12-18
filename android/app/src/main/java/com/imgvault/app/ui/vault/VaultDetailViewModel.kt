package com.imgvault.app.ui.vault

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultPreview
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** what the vault detail screen managed to load */
sealed interface VaultDetailState {
    data object Loading : VaultDetailState

    /** the row is gone — deleted, or never existed under this id */
    data object Missing : VaultDetailState

    data class Ready(val item: VaultItem, val preview: VaultPreview?) : VaultDetailState

    data class Failed(val message: String) : VaultDetailState
}

/** what the video of a vault item managed to load */
sealed interface VaultVideoState {
    /** the blob URL is being picked — the stream starts after this */
    data object Loading : VaultVideoState

    /** the blob URL and the key that decrypts it — the player streams it */
    data class Ready(val blobUrl: String, val key: SecretKey) : VaultVideoState

    data class Failed(val message: String) : VaultVideoState
}

/**
 * One vault item, full screen.
 *
 * The picture is the preview the app decrypted itself — the encrypted blob
 * lives on the vault host, and that host is not always reachable from a phone.
 *
 * A video is NOT its preview: the preview is only a still. The video itself
 * streams from its host through the decrypting player source — the blob is
 * never downloaded to a file first, so a 700 MB video starts in seconds.
 */
class VaultDetailViewModel : ViewModel() {

    private val repository = ServiceLocator.vaultRepository

    private val _state = MutableStateFlow<VaultDetailState>(VaultDetailState.Loading)
    val state: StateFlow<VaultDetailState> = _state.asStateFlow()

    private val _video = MutableStateFlow<VaultVideoState?>(null)
    val video: StateFlow<VaultVideoState?> = _video.asStateFlow()

    private var loadedItemId: String? = null

    private val _deleted = MutableStateFlow(false)
    val deleted: StateFlow<Boolean> = _deleted.asStateFlow()

    private val _deleteError = MutableStateFlow<String?>(null)
    val deleteError: StateFlow<String?> = _deleteError.asStateFlow()

    /** the item was moved back to the gallery — the detail screen pops back when this turns true */
    private val _restored = MutableStateFlow(false)
    val restored: StateFlow<Boolean> = _restored.asStateFlow()

    private val _restoreError = MutableStateFlow<String?>(null)
    val restoreError: StateFlow<String?> = _restoreError.asStateFlow()

    /** decrypted full image (parity #27); null = preview still showing */
    private val _fullImage = MutableStateFlow<ByteArray?>(null)
    val fullImage: StateFlow<ByteArray?> = _fullImage.asStateFlow()

    private val _fullImageError = MutableStateFlow<String?>(null)
    val fullImageError: StateFlow<String?> = _fullImageError.asStateFlow()

    /** download-to-device state (parity #28) */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val done: Long, val total: Long) : DownloadState
        data class Done(val fileName: String) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download: StateFlow<DownloadState> = _download.asStateFlow()

    /**
     * Download the decrypted original to Downloads/ImgVault
     * (parity #28). Link items save a .url file; media streams
     * decrypted straight into the MediaStore row.
     */
    fun downloadToDevice() {
        val item = (_state.value as? VaultDetailState.Ready)?.item ?: return
        if (_download.value is DownloadState.Downloading) return
        viewModelScope.launch {
            _download.value = DownloadState.Downloading(0, item.sizeBytes)
            try {
                val name = withContext(Dispatchers.IO) {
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
                                _download.value = DownloadState.Downloading(done, total)
                            },
                        ) { out ->
                            repository.downloadVaultPlaintext(item.raw) { out }
                        }
                    }
                }
                _download.value = DownloadState.Done(name)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _download.value = DownloadState.Failed(
                    error.message ?: "Download failed.",
                )
            }
        }
    }

    /**
     * Move the loaded vault item back to the gallery (decrypt + restore
     * plaintext columns + re-upload the plaintext). The vault must be
     * unlocked — a locked vault fails loudly naming the lock.
     */
    fun restoreFromVault() {
        val id = loadedItemId ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { ServiceLocator.vaultMoveRunner.restoreFromVault(id) }
                _restored.value = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _restoreError.value = error.message ?: "Restore failed."
            }
        }
    }

    /**
     * Move the loaded vault item to trash (un-vault first, so restore can
     * put it back). The detail screen pops back when [_deleted] turns true.
     */
    fun deleteItem() {
        val id = loadedItemId ?: return
        viewModelScope.launch {
            try {
                val moved = ServiceLocator.galleryRepository.deleteVaultItem(id)
                if (moved) {
                    _deleted.value = true
                } else {
                    _deleteError.value = "That vault item is gone already."
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _deleteError.value = error.message ?: "Delete failed."
            }
        }
    }

    fun load(itemId: String) {
        if (itemId.isBlank() || loadedItemId == itemId) return
        loadedItemId = itemId
        viewModelScope.launch {
            _state.value = VaultDetailState.Loading
            _video.value = null
            _fullImage.value = null
            _fullImageError.value = null
            _download.value = DownloadState.Idle
            try {
                val result = withContext(Dispatchers.IO) { repository.loadVaultItems() }
                val item = result.items.firstOrNull { it.id == itemId }
                if (item == null) {
                    _state.value = VaultDetailState.Missing
                    return@launch
                }
                val preview = withContext(Dispatchers.IO) {
                    repository.loadPreviews(listOf(itemId))[itemId]
                }
                // A vault video with no stored preview shows no thumbnail
                // until something derives one — derive it now, on demand.
                // A failed derivation keeps `Missing` (the deriver logs
                // loudly); images are not derived here.
                val shownPreview = if (preview is VaultPreview.Missing && item.isVideo) {
                    val jpeg = withContext(Dispatchers.IO) {
                        ServiceLocator.vaultPreviewDeriver.derive(item)
                    }
                    jpeg?.let { VaultPreview.Image(it) } ?: preview
                } else {
                    preview
                }
                _state.value = VaultDetailState.Ready(item, shownPreview)
                if (item.isVideo || item.isAudio) loadVideo(item)
                if (item.kind == "image") loadFullImage(item)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.value = VaultDetailState.Failed(
                    error.message ?: "The vault item could not be read: ${error::class.java.simpleName}",
                )
            }
        }
    }

    /**
     * Decrypt-on-open full image (parity #27): preview shows
     * instantly, full bytes swap in; failure keeps the preview
     * and names why. Bytes live in memory only.
     */
    private fun loadFullImage(item: VaultItem) {
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    repository.loadVaultBytes(item.raw)
                }
                if (loadedItemId == item.id) _fullImage.value = bytes
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (loadedItemId == item.id) {
                    _fullImageError.value =
                        "Full image could not be decrypted: " +
                            (error.message ?: error::class.java.simpleName) +
                            " — showing the preview."
                }
            }
        }
    }

    /** a video is not its preview: pick the blob URL and the key, the player streams it */
    private fun loadVideo(item: VaultItem) {
        _video.value = VaultVideoState.Loading
        viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) {
                    repository.resolveVaultVideoSource(item)
                }
                _video.value = VaultVideoState.Ready(source.blobUrl, source.key)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _video.value = VaultVideoState.Failed(
                    error.message ?: "The vault video could not be read: ${error::class.java.simpleName}",
                )
            }
        }
    }
}
