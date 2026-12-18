package com.imgvault.app.ui.gallery

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.data.bulk.BulkProgress
import com.imgvault.app.data.bulk.BulkResult
import com.imgvault.app.data.bulk.runBulk
import com.imgvault.app.data.download.bulkDownloadTarget
import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The gallery feed.
 *
 * The feed lives ON the phone now (1.0.48): the grid observes the local
 * Room cache, so opening the app, switching back from recents, or
 * returning from Settings or any other view shows the rows that are
 * already there — instantly, with no network round trip. A background
 * sync only applies the delta (new rows in, changed rows updated, gone
 * rows out), so the grid never blanks and never re-resolves the tiles it
 * already drew. Search and sort run on the phone so typing is instant
 * and no query ever leaves the device again. A failed FIRST sync always
 * names what failed — a silent empty grid would look like "no media
 * exists" and hide a broken database link. A failed background sync is
 * different: the cached feed stays on screen and the failure is only
 * logged, because blanking a grid the user is looking at is worse than
 * showing yesterday's rows for one more resume.
 */
class GalleryViewModel : ViewModel() {

    private val galleryRepository = ServiceLocator.galleryRepository
    private val galleryCache = ServiceLocator.galleryCache
    private val settingsRepository = ServiceLocator.settings

    /** everything the cache holds, unfiltered and unsorted */
    private val _loaded = MutableStateFlow<List<MediaItem>>(emptyList())

    /** what the grid shows: the loaded items after search and sort */
    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items.asStateFlow()

    /** everything the cache holds, before search/filter — the header count */
    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** a pull-to-refresh sync is running — the indicator spins on this */
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /**
     * A MANUAL refresh failure (parity #20). A background sync failure
     * stays log-only (the cached feed is still true), but the user
     * just pulled and asked — that failure is named on screen, with
     * the cached items still under it, until dismissed or retried.
     */
    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    /** pinch density, persisted (parity #21) — one value, gallery + vault */
    private val _gridDensity = MutableStateFlow(AppSettings.GRID_DENSITY_DEFAULT)
    val gridDensity: StateFlow<Float> = _gridDensity.asStateFlow()

    /** the host the grid asks first — the user's own default from Settings */
    private val _provider = MutableStateFlow(AppSettings.DEFAULT_GALLERY_SOURCE)
    val provider: StateFlow<String> = _provider.asStateFlow()

    private val _videoProvider = MutableStateFlow(AppSettings.DEFAULT_VIDEO_SOURCE)
    val videoProvider: StateFlow<String> = _videoProvider.asStateFlow()

    /** grid vs list (parity #19), persisted, shared with the vault */
    private val _feedLayout = MutableStateFlow(AppSettings.FEED_LAYOUT_GRID)
    val feedLayout: StateFlow<String> = _feedLayout.asStateFlow()

    /** a bulk download / vault move in flight (parity #16/#17) */
    private val _bulkProgress = MutableStateFlow<BulkProgress?>(null)
    val bulkProgress: StateFlow<BulkProgress?> = _bulkProgress.asStateFlow()

    /** the loud counted summary of the last bulk run, until dismissed */
    private val _bulkSummary = MutableStateFlow<String?>(null)
    val bulkSummary: StateFlow<String?> = _bulkSummary.asStateFlow()

    private val _sortOrder = MutableStateFlow(AppSettings.SORT_NEWEST)
    val sortOrder: StateFlow<String> = _sortOrder.asStateFlow()

    /** the kind chip the grid is filtered to — "all" means no kind filter */
    private val _mediaFilter = MutableStateFlow(GalleryFilter.MEDIA_FILTER_ALL)
    val mediaFilter: StateFlow<String> = _mediaFilter.asStateFlow()

    /**
     * Per-kind counts over the searched set, BEFORE the kind filter —
     * every chip shows how many items it would show. Keys are
     * [GalleryFilter.MEDIA_FILTERS]; "all" is the searched total.
     */
    private val _kindCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val kindCounts: StateFlow<Map<String, Int>> = _kindCounts.asStateFlow()

    /**
     * The collection the grid is scoped to, or null for all items.
     * The id scopes the feed; the name is only the banner text.
     */
    private val _collectionId = MutableStateFlow<String?>(null)
    val collectionId: StateFlow<String?> = _collectionId.asStateFlow()

    private val _collectionName = MutableStateFlow<String?>(null)
    val collectionName: StateFlow<String?> = _collectionName.asStateFlow()

    /**
     * The exact tag the grid is scoped to (parity #22), or null for
     * no tag scope. Set from the tag chips row or a detail tag tap;
     * the banner names it with a loud clear, like the collection.
     */
    private val _tagFilter = MutableStateFlow<String?>(null)
    val tagFilter: StateFlow<String?> = _tagFilter.asStateFlow()

    /**
     * Every real tag in the current collection scope, with counts —
     * derived from the loaded items, never an invented catalogue.
     * Empty when nothing is tagged; the chips row then does not draw.
     */
    private val _tagCounts = MutableStateFlow<List<GalleryFilter.TagCount>>(emptyList())
    val tagCounts: StateFlow<List<GalleryFilter.TagCount>> = _tagCounts.asStateFlow()

    init {
        viewModelScope.launch {
            // the stored preference decides the order AND the host the grid asks
            // first, so a change in Settings re-sorts the open screen without a
            // second network round trip
            val stored = settingsRepository.settings.first()
            applySettings(stored)
            settingsRepository.settings.drop(1).collect { applySettings(it) }
        }
        // the cache is the feed: cached rows show the moment they arrive
        // (first launch: the first sync fills them; later launches: they
        // are already there), and every sync only moves the rows that
        // actually changed — the grid never re-resolves the rest.
        viewModelScope.launch {
            galleryCache.observeAll().collect { cached ->
                _loaded.value = cached
                _totalCount.value = cached.size
                if (cached.isNotEmpty()) _loading.value = false
                recompute()
            }
        }
        refresh()
    }

    /**
     * Whether the gallery has resumed once already. Lives in the ViewModel,
     * not in a `remember` in the screen: Navigation Compose disposes the
     * gallery from composition when another destination is on top, so a
     * remembered flag is re-created `true` on every return and the reload
     * is skipped forever (1.0.44 bug — the feed only refreshed on relaunch).
     * The ViewModel survives the back stack, so this flag does too.
     */
    private var hasResumed = false

    /**
     * Called on every ON_RESUME. The first resume is the launch itself —
     * `init` already synced — every later resume syncs again in the
     * background, so a delete in the detail screen, a restore in the
     * trash, an upload in the queue, or an upload from the extension/web
     * shows up without a relaunch. The sync never blanks the grid: the
     * cache keeps showing the rows it holds until the delta lands.
     */
    fun onResumed() {
        if (hasResumed) refresh() else hasResumed = true
    }

    /**
     * Sync the feed in the background. Google Photos rule: the feed that
     * is already on screen stays on screen while a sync runs — only a
     * first sync (an empty cache) shows the spinner, and only a first-sync
     * failure shows the error screen. A resume after an app switch used
     * to blank the whole grid and re-resolve every tile even though the
     * items were already in memory (1.0.47 bug); a background sync that
     * fails just keeps the cached items and logs, and the next resume
     * retries.
     */
    fun refresh() = sync(manual = false)

    /**
     * Pull-to-refresh (parity #20): the same real delta sync, but the
     * user asked for it — the indicator spins while it runs and a
     * failure is named on screen instead of only logged.
     */
    fun refreshManually() = sync(manual = true)

    fun dismissRefreshError() {
        _refreshError.value = null
    }

    private fun sync(manual: Boolean) {
        viewModelScope.launch {
            val firstLoad = _loaded.value.isEmpty()
            if (firstLoad) {
                _loading.value = true
                _error.value = null
            }
            if (manual) {
                _refreshing.value = true
                _refreshError.value = null
            }
            try {
                galleryRepository.syncGallery(galleryCache)
                _error.value = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = error.message
                    ?: "The gallery could not be loaded: ${error::class.java.simpleName}"
                when {
                    firstLoad -> _error.value = message
                    manual -> {
                        Log.w("ImgVault", "gallery pull-refresh failed: $message")
                        _refreshError.value =
                            "Refresh failed: $message — showing the last synced items."
                    }
                    else -> Log.w(
                        "ImgVault",
                        "gallery background sync failed, keeping ${_loaded.value.size} cached items: ${error.message}",
                    )
                }
            } finally {
                if (firstLoad) _loading.value = false
                if (manual) _refreshing.value = false
            }
        }
    }

    /**
     * Pinch density changed: update the grid at once, persist when
     * the photos-per-row actually changes (a pinch emits many small
     * steps; DataStore writes only on a real density step).
     */
    fun setGridDensity(density: Float) {
        val normalized = AppSettings.normalizeGridDensity(density)
        val columnsChanged = AppSettings.gridColumnsFor(normalized) !=
            AppSettings.gridColumnsFor(_gridDensity.value)
        _gridDensity.value = normalized
        if (columnsChanged) {
            viewModelScope.launch { settingsRepository.setGridDensity(normalized) }
        }
    }

    /** search the items already in memory — no extra database round trip */
    fun setQuery(text: String) {
        _query.value = text
        recompute()
    }

    /** change the order and remember it, so the next launch starts the same way */
    fun setSortOrder(order: String) {
        require(order in AppSettings.SORT_ORDERS) { "unknown sort order: $order" }
        viewModelScope.launch {
            settingsRepository.setSortOrder(order)
            _sortOrder.value = order
            recompute()
        }
    }

    /** change the kind filter — the counts already on screen are unaffected */
    fun setMediaFilter(filter: String) {
        require(filter in GalleryFilter.MEDIA_FILTERS) { "unknown media filter: $filter" }
        _mediaFilter.value = filter
        recompute()
    }

    /** scope the feed to one collection; the banner names it */
    fun setCollectionFilter(id: String, name: String) {
        require(id.isNotBlank()) { "a collection filter needs a collection id" }
        _collectionId.value = id
        _collectionName.value = name.ifBlank { id }
        recompute()
    }

    /** back to all items — the banner goes away with the scope */
    fun clearCollectionFilter() {
        _collectionId.value = null
        _collectionName.value = null
        recompute()
    }

    /** scope the feed to one exact tag; the banner names it */
    fun setTagFilter(tag: String) {
        require(tag.isNotBlank()) { "a tag filter needs a tag" }
        _tagFilter.value = tag.trim()
        recompute()
    }

    /** back to every tag — the banner goes away with the scope */
    fun clearTagFilter() {
        _tagFilter.value = null
        recompute()
    }

    /** grid/list toggle (parity #19): apply at once, persist behind it */
    fun setFeedLayout(layout: String) {
        require(layout in AppSettings.FEED_LAYOUTS) { "unknown feed layout: $layout" }
        _feedLayout.value = layout
        viewModelScope.launch { settingsRepository.setFeedLayout(layout) }
    }

    fun dismissBulkSummary() {
        _bulkSummary.value = null
    }

    /**
     * Bulk download (parity #16): sequential, preferred host first
     * per kind, TeraBox links minted fresh (a stored dlink is dead
     * in 8h), link items saved as .url files. Progress + a counted
     * summary naming the first failures — partial success is the
     * normal outcome, never a silent stop.
     */
    fun bulkDownload(items: List<MediaItem>) {
        if (items.isEmpty() || _bulkProgress.value != null) return
        viewModelScope.launch {
            _bulkSummary.value = null
            val result = runBulk(
                items = items,
                labelOf = { it.title.ifBlank { it.fileName.ifBlank { it.id } } },
                onProgress = { _bulkProgress.value = it },
            ) { item ->
                downloadOne(item) { read, total ->
                    val current = _bulkProgress.value
                    if (current != null) {
                        _bulkProgress.value = current.copy(
                            bytesRead = read,
                            bytesTotal = total,
                        )
                    }
                }
                emptyList()
            }
            _bulkProgress.value = null
            _bulkSummary.value = result.summary("saved to Downloads/ImgVault")
        }
    }

    private suspend fun downloadOne(
        item: MediaItem,
        onBytes: (Long, Long) -> Unit,
    ) {
        if (item.isLink) {
            val url = item.linkTargetUrl.ifBlank {
                throw Exception("This link item has no URL stored.")
            }
            val fileName = item.title.ifBlank { "link" }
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
            return
        }
        val target = bulkDownloadTarget(item, _provider.value, _videoProvider.value)
            ?: throw Exception("No downloadable host copy is stored for this item.")
        var url = target.url
        if (target.sourceKey == "terabox" &&
            (item.teraboxFsId.isNotEmpty() || item.teraboxPath.isNotEmpty())
        ) {
            // a stored dlink expires in 8h — mint fresh or fail named,
            // never download the dead link and call it a file
            when (val outcome = ServiceLocator.teraBoxClient.resolveDlinkDetailed(
                item.teraboxFsId,
                item.title,
                knownPath = item.teraboxPath,
            )) {
                is TeraBoxMintOutcome.Success -> url = outcome.url
                is TeraBoxMintOutcome.Failed -> throw Exception(outcome.message)
            }
        }
        ServiceLocator.itemDownloader.download(item, url, target.sourceKey, onBytes)
    }

    /**
     * Bulk move to vault (parity #17): the picked blob hosts apply
     * to every media item; link items vault as metadata only.
     * Per-item partial success counted + named, leg warnings kept.
     */
    fun bulkMoveToVault(items: List<MediaItem>, hosts: List<String>) {
        if (items.isEmpty() || _bulkProgress.value != null) return
        viewModelScope.launch {
            _bulkSummary.value = null
            val result: BulkResult = runBulk(
                items = items,
                labelOf = { it.title.ifBlank { it.fileName.ifBlank { it.id } } },
                onProgress = { _bulkProgress.value = it },
            ) { item ->
                if (item.isScene) {
                    throw Exception(
                        "3D scenes cannot move to the vault yet — " +
                            "the scene bundle has no vault shape.",
                    )
                }
                ServiceLocator.vaultMoveRunner.moveToVault(item.id, hosts)
            }
            _bulkProgress.value = null
            _bulkSummary.value = result.summary("moved to vault")
            refresh()
        }
    }

    private fun applySettings(settings: AppSettings) {
        _sortOrder.value = AppSettings.normalizeSortOrder(settings.sortOrder)
        _provider.value = settings.defaultGallerySource
        _videoProvider.value = settings.defaultVideoSource
        _gridDensity.value = AppSettings.normalizeGridDensity(settings.gridDensity)
        _feedLayout.value = AppSettings.normalizeFeedLayout(settings.feedLayout)
        recompute()
    }

    private fun recompute() {
        val collectionScoped = if (_collectionId.value == null) {
            _loaded.value
        } else {
            _loaded.value.filter { it.collectionId == _collectionId.value }
        }
        // the tag picker lists the tags that exist in this scope
        _tagCounts.value = GalleryFilter.tagCounts(collectionScoped)
        val scoped = if (_tagFilter.value == null) {
            collectionScoped
        } else {
            with(GalleryFilter) {
                collectionScoped.filter { it.hasTag(_tagFilter.value.orEmpty()) }
            }
        }
        val searched = with(GalleryFilter) { scoped.filter { it.matchesQuery(_query.value) } }
        _kindCounts.value = GalleryFilter.kindCounts(searched)
        _items.value = GalleryFilter.applyFilters(
            items = _loaded.value,
            query = _query.value,
            sortOrder = _sortOrder.value,
            mediaFilter = _mediaFilter.value,
            collectionId = _collectionId.value,
            tag = _tagFilter.value,
        )
    }
}
