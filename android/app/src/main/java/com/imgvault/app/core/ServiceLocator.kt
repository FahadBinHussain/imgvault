package com.imgvault.app.core

import android.content.Context
import com.imgvault.app.core.security.SecureStore
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.core.terabox.TeraBoxSessionRefresher
import com.imgvault.app.core.terabox.TeraBoxUploader
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.VaultRepository
import com.imgvault.app.data.cache.GalleryCache
import com.imgvault.app.data.cache.VideoThumbStore
import com.imgvault.app.data.collections.CollectionsRepository
import com.imgvault.app.data.backup.BackupExportRepository
import com.imgvault.app.data.download.ItemDownloader
import com.imgvault.app.data.link.LinkPreviewRefresher
import com.imgvault.app.data.resolve.ResolveRepository
import com.imgvault.app.data.trash.HostDeleter
import com.imgvault.app.data.upload.CookieSync
import com.imgvault.app.data.upload.ImgbbUploader
import com.imgvault.app.data.upload.TelegramUploader
import com.imgvault.app.data.share.ShareLinksRepository
import com.imgvault.app.data.upload.UploadJournalReconciler
import com.imgvault.app.data.upload.UploadLogStore
import com.imgvault.app.data.upload.UploadNotifier
import com.imgvault.app.data.upload.UploadQueue
import com.imgvault.app.data.upload.VaultUploadRunner
import com.imgvault.app.data.vault.VaultMoveRunner
import com.imgvault.app.data.vault.VaultPreviewDeriver
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * The app's dependency graph — a hand-rolled service locator.
 *
 * No DI framework on purpose: the graph is small, the wiring is readable in
 * one file, and the build stays free of annotation processors (the release
 * pipeline has to stay reproducible on CI).
 */
object ServiceLocator {
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** the application context, for WorkManager and other app-wide work */
    fun appContextForWork(): Context = appContext

    /** where the app keeps decrypted files that can be rebuilt (vault videos) */
    val cacheDir: File get() = appContext.cacheDir

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    val secureStore: SecureStore by lazy { SecureStore(appContext) }

    val settings: SettingsRepository by lazy { SettingsRepository(appContext, secureStore) }

    /** settings cloud sync — the `public.settings` row in the user's own Neon database */
    val settingsSync: com.imgvault.app.core.settings.SettingsSync by lazy {
        com.imgvault.app.core.settings.SettingsSync.fromSettings(settings, http)
    }

    val galleryRepository: GalleryRepository by lazy { GalleryRepository(settings, http) }

    /** the collections table — list / create / rename / delete / assign */
    val collectionsRepository: CollectionsRepository by lazy { CollectionsRepository(settings, http) }

    /** public share links — same Neon table/shape as web (parity #36) */
    val shareLinksRepository: ShareLinksRepository by lazy {
        ShareLinksRepository(settings, http, galleryRepository, collectionsRepository)
    }

    /** library metadata backup export, secrets excluded (parity #39) */
    val backupExportRepository: BackupExportRepository by lazy {
        BackupExportRepository(settings, http)
    }

    /** durable upload history (parity #40) */
    val uploadLogStore: UploadLogStore by lazy { UploadLogStore(appContext) }

    /** terminal upload notifications (parity #42) */
    val uploadNotifier: UploadNotifier by lazy { UploadNotifier(appContext) }

    /** stuck-upload recovery sweep (parity #41) */
    val uploadJournalReconciler: UploadJournalReconciler by lazy {
        UploadJournalReconciler(appContext, uploadQueue, uploadLogStore, uploadNotifier)
    }

    /** removes an item's host copies before its Neon row is dropped (trash) */
    val hostDeleter: HostDeleter by lazy {
        HostDeleter(settings, http, teraBoxClient, pullMissingSettings = { settingsSync.pullMissing() })
    }

    /** DONE-queue verification + heal sweep (1.0.104) */
    val doneQueueHealSweep: com.imgvault.app.data.upload.DoneQueueHealSweep by lazy {
        com.imgvault.app.data.upload.DoneQueueHealSweep(
            uploadQueue, galleryRepository, resolveRepository, uploadLogStore,
        )
    }

    /** host-integrity Resolve checks + orphan actions (parity #15) */
    val resolveRepository: ResolveRepository by lazy {
        ResolveRepository(settings, http, galleryRepository, teraBoxClient)
    }

    val vaultRepository: VaultRepository by lazy { VaultRepository(settings, http) }

    /** uploads a plaintext file to the TeraBox account (the PCS chunked protocol) */
    val teraBoxUploader: TeraBoxUploader by lazy {
        TeraBoxUploader(teraBoxClient, http) {
            teraBoxSessionRefresher.refreshForce(appContextForWork())
        }
    }

    /** uploads a file as a Telegram channel document (Bot API) */
    val telegramUploader: TelegramUploader by lazy { TelegramUploader(http) }

    /** uploads an image to ImgBB (base64 POST) */
    val imgbbUploader: ImgbbUploader by lazy { ImgbbUploader(http) }

    /** the vault half of a queue upload — encrypt + upload + save a vault row */
    val vaultUploadRunner: VaultUploadRunner by lazy {
        VaultUploadRunner(
            appContext, galleryRepository, teraBoxUploader, telegramUploader, settings,
            com.imgvault.app.data.upload.UDropUploader(
                http, settings.udropKey1.orEmpty(), settings.udropKey2.orEmpty(),
            ),
        )
    }

    /** derives a vault video's preview on demand (moov mid-frame) */
    val vaultPreviewDeriver: VaultPreviewDeriver by lazy {
        VaultPreviewDeriver.fromRepositories(vaultRepository, galleryRepository, http, appContext.cacheDir)
    }

    /** moves gallery items into the vault and vault items back out */
    val vaultMoveRunner: VaultMoveRunner by lazy {
        VaultMoveRunner(
            appContext,
            galleryRepository,
            vaultRepository,
            vaultUploadRunner,
            teraBoxUploader,
            teraBoxClient,
            imgbbUploader,
            settings,
            http,
            shareLinksRepository,
        )
    }

    /** the share-intent queue: shared files wait here until the user uploads them */
    val uploadQueue: UploadQueue by lazy {
        UploadQueue(
            appContext,
            savedLinkChecker = { url -> galleryRepository.hasSavedLinkByUrl(url) },
            logStore = uploadLogStore,
        )
    }

    /**
     * The extension's synced browser cookies (1.0.49) — the mailbox row in
     * Neon, decrypted with the sync key. One instance, so the in-memory
     * cache in [CookieSync] survives across shares.
     */
    val cookieSync: CookieSync by lazy { CookieSync.fromSettings(settings, http) }

    /** resolves fresh TeraBox thumbnails + dlinks in-app (no extension needed) */
    val teraBoxClient: TeraBoxClient by lazy { TeraBoxClient(settings, http) }

    /**
     * Keeps the TeraBox session alive the way TeraBox itself does: a
     * headless WebView refreshes the perishable jsToken from the durable
     * session cookie, so the user never has to paste a token or log in
     * again. The gallery triggers it when the stored token is stale.
     */
    val teraBoxSessionRefresher: TeraBoxSessionRefresher by lazy {
        TeraBoxSessionRefresher(settings)
    }

    /**
     * The gallery's local cache (1.0.48) — the grid's source of truth, so
     * the feed shows instantly from the phone and a background sync only
     * applies the delta.
     */
    val galleryCache: GalleryCache by lazy { GalleryCache(appContext) }

    /** video thumbnails on disk (1.0.48) — a fetched frame is kept, not re-decoded */
    val videoThumbStore: VideoThumbStore by lazy {
        VideoThumbStore(java.io.File(appContext.filesDir, "thumbs"), http, teraBoxClient)
    }

    /**
     * Self-healing link previews — the refresh runs at most once per item
     * per process, so one instance holds the claim set for the whole app.
     * The Neon writes go through the gallery repository.
     */
    val linkPreviewRefresher: LinkPreviewRefresher by lazy {
        LinkPreviewRefresher(
            http,
            onUpdate = { id, url -> galleryRepository.saveLinkPreview(id, url) },
            onGate = { id, retryAt -> galleryRepository.setLinkPreviewRetryGate(id, retryAt) },
        )
    }

    /** download-to-device: the original file into Downloads/ImgVault (MediaStore) */
    val itemDownloader: ItemDownloader by lazy { ItemDownloader(appContext, http) }
}
