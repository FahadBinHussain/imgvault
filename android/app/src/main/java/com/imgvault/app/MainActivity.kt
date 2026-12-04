package com.imgvault.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.QueuedUpload
import com.imgvault.app.data.upload.LinkAlreadySavedException
import com.imgvault.app.data.upload.LinkMediaExtractor
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadStatus
import com.imgvault.app.data.upload.completeLinkExtraction
import com.imgvault.app.data.upload.imageMimeForFile
import com.imgvault.app.data.upload.isImageFileName
import com.imgvault.app.data.upload.videoMimeForFile
import com.imgvault.app.ui.collections.CollectionsScreen
import com.imgvault.app.ui.facebook.FacebookLoginScreen
import com.imgvault.app.ui.gallery.DetailScreen
import com.imgvault.app.ui.gallery.GalleryScreen
import com.imgvault.app.ui.gallery.openExternalUrl
import com.imgvault.app.ui.settings.SettingsScreen
import com.imgvault.app.ui.terabox.TeraBoxLoginScreen
import com.imgvault.app.ui.theme.ImgVaultTheme
import com.imgvault.app.ui.trash.TrashScreen
import com.imgvault.app.ui.update.UpdateScreen
import com.imgvault.app.ui.upload.QueueScreen
import com.imgvault.app.ui.vault.VaultDetailScreen
import com.imgvault.app.ui.vault.VaultScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** a share just arrived — the NavHost opens the queue once it lands */
    private var pendingShare by mutableStateOf(false)

    /** the launch update check found a newer (or below-floor) build — the NavHost opens the Update screen once it lands */
    private var pendingUpdate by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ImgVaultTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AppRoot(
                        pendingShare = pendingShare,
                        onShareConsumed = { pendingShare = false },
                        pendingUpdate = pendingUpdate,
                        onUpdateConsumed = { pendingUpdate = false },
                    )
                }
            }
        }
        // After setContent: the decor view exists, so the reel
        // extractor's invisible WebView can attach to it.
        handleShareIntent(intent)
        checkForUpdateOnLaunch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop: a share while the app is already open arrives here,
        // not in a new activity — take it into the queue the same way
        setIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * The update check on launch: the stored toggle gates it — when
     * it is off, no manifest is fetched at all. A newer build, or a
     * build below the server's floor, opens the Update screen once;
     * anything else (up to date, or the manifest unreachable) carries
     * on to the gallery. A failed fetch is loud in the log and
     * silent on screen — the app must never fail to start because
     * the manifest was unreachable.
     */
    private fun checkForUpdateOnLaunch() {
        lifecycleScope.launch {
            try {
                val enabled = ServiceLocator.settings.current().updateCheckEnabled
                if (!enabled) return@launch
                val manifest = com.imgvault.app.ui.update.UpdateService(ServiceLocator.http).fetch()
                val installed = installedVersionCode()
                when (com.imgvault.app.ui.update.decideUpdateOnLaunch(enabled, manifest, installed)) {
                    is com.imgvault.app.ui.update.LaunchUpdateDecision.Available,
                    is com.imgvault.app.ui.update.LaunchUpdateDecision.Blocked -> {
                        Log.i(
                            "ImgVault",
                            "launch update check: build $installed is behind ${manifest.versionName} " +
                                "(code ${manifest.versionCode}, floor ${manifest.minSupportedVersionCode}) — opening the Update screen",
                        )
                        pendingUpdate = true
                    }
                    else -> Unit
                }
            } catch (e: Exception) {
                Log.w("ImgVault", "launch update check failed, carrying on to the gallery: ${e.message}")
            }
        }
    }

    private fun installedVersionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            Log.w("ImgVault", "launch update check: installed package could not be read: ${e.message}")
            0L
        }
    }

    /**
     * A share from another app: copy the file(s) into the queue and open
     * the queue screen. The copy is the durable part — the content URI
     * permission dies with the share, so the queue holds its own file.
     *
     * A shared reel / page LINK is extracted into a file right here and
     * then WAITS in the queue like any other share (1.0.46): the user
     * taps it, picks the destination (and the vault) in the modal, and
     * only then does the upload start. The 1.0.41 direct-to-TeraBox
     * upload is gone — a share must never upload before the user picks.
     * Sequential on purpose: one invisible WebView at a time.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND && intent?.action != Intent.ACTION_SEND_MULTIPLE) return
        lifecycleScope.launch {
            val queued = try {
                ServiceLocator.uploadQueue.enqueueShare(intent)
            } catch (e: LinkAlreadySavedException) {
                // LINK-DUP AT INTAKE (1.0.50): the link is already saved —
                // fail fast with the loud message, no extraction, no
                // download, no queue row. An uncaught throw here would
                // crash the share (lifecycleScope), so catch it at the
                // one place a share enters.
                Log.w("ImgVault", "share: ${e.message}")
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (queued.isEmpty()) return@launch
            pendingShare = true
            for (item in queued) {
                if (!item.isLinkOnly) continue
                extractLinkShare(item)
            }
        }
    }

    /**
     * Extract one shared link into file(s) and leave them QUEUED — the
     * modal asks where each goes. Starts NO upload: the user picks the
     * destination (and the vault) by tapping the row. A photo post can
     * yield several images: the first fills the link row, the rest
     * become their own rows.
     */
    private suspend fun extractLinkShare(item: QueuedUpload) {
        val queue = ServiceLocator.uploadQueue
        queue.update(item.copy(status = UploadStatus.EXTRACTING, error = ""))
        try {
            val files = LinkMediaExtractor(this, ServiceLocator.http).extract(item)
            // The user may have deleted the row mid-extraction — then
            // there is nothing to upload and no row to resurrect.
            val ready = queue.get(item.id) ?: run { files.forEach { it.delete() }; return }
            val first = files.first()
            val firstIsImage = isImageFileName(first.name)
            queue.update(
                completeLinkExtraction(
                    ready,
                    first,
                    mimeType = if (firstIsImage) imageMimeForFile(first.name) else videoMimeForFile(first.name),
                    defaultDestination = if (firstIsImage) UploadDestination.IMGBB else UploadDestination.TERABOX,
                ),
            )
            for (extra in files.drop(1)) {
                queue.addDownloadedFile(
                    extra,
                    item.sourceApp,
                    item.sourceText,
                    imageMimeForFile(extra.name),
                    UploadDestination.IMGBB,
                )
            }
            Log.d("ImgVault", "link share: ${files.size} file(s) extracted, waiting in the queue for the user to pick a destination")
        } catch (e: Exception) {
            val message = e.message ?: e::class.java.simpleName
            Log.w("ImgVault", "link share: extraction failed: $message")
            val current = queue.get(item.id) ?: return
            queue.update(current.copy(status = UploadStatus.FAILED, error = message))
        }
    }
}

/** the app's routes */
object Routes {
    const val GALLERY = "gallery"
    const val VAULT = "vault"
    const val SETTINGS = "settings"
    const val UPDATE = "update"
    const val DETAIL = "detail/{itemId}"
    const val VAULT_DETAIL = "vault-detail/{itemId}"
    const val TERABOX_LOGIN = "terabox-login"
    const val FACEBOOK_LOGIN = "facebook-login"
    const val QUEUE = "upload-queue"
    const val TRASH = "trash"
    const val COLLECTIONS = "collections"
    const val GALLERY_COLLECTION = "gallery-collection/{collectionId}/{collectionName}"

    fun detail(itemId: String) = "detail/$itemId"
    fun vaultDetail(itemId: String) = "vault-detail/$itemId"

    /**
     * The gallery scoped to one collection. The name is URI-encoded —
     * a collection name may hold spaces or a slash, and an unencoded
     * slash would split the route.
     */
    fun galleryForCollection(collectionId: String, collectionName: String) =
        "gallery-collection/$collectionId/${Uri.encode(collectionName)}"
}

@Composable
fun AppRoot(
    pendingShare: Boolean = false,
    onShareConsumed: () -> Unit = {},
    pendingUpdate: Boolean = false,
    onUpdateConsumed: () -> Unit = {},
) {
    val navController = rememberNavController()
    val context = LocalContext.current

    // a link tile opens its URL in the browser, like the web gallery —
    // everything else opens the detail screen. When the URL cannot be
    // opened (no browser, odd scheme) the detail screen still shows the
    // link and says so loudly instead of doing nothing.
    val openItem: (MediaItem) -> Unit = { item ->
        if (item.isLink && item.linkTargetUrl.isNotEmpty()) {
            if (!openExternalUrl(context, item.linkTargetUrl)) {
                navController.navigate(Routes.detail(item.id))
            }
        } else {
            navController.navigate(Routes.detail(item.id))
        }
    }

    LaunchedEffect(pendingShare) {
        if (pendingShare) {
            navController.navigate(Routes.QUEUE)
            onShareConsumed()
        }
    }

    LaunchedEffect(pendingUpdate) {
        if (pendingUpdate) {
            navController.navigate(Routes.UPDATE)
            onUpdateConsumed()
        }
    }

    NavHost(navController = navController, startDestination = Routes.GALLERY) {
        composable(Routes.GALLERY) {
            GalleryScreen(
                onOpenVault = { navController.navigate(Routes.VAULT) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { navController.navigate(Routes.QUEUE) },
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenCollections = { navController.navigate(Routes.COLLECTIONS) },
                onOpenItem = openItem,
            )
        }
        composable(Routes.COLLECTIONS) {
            CollectionsScreen(
                onBack = { navController.popBackStack() },
                onOpenCollection = { collection ->
                    navController.navigate(
                        Routes.galleryForCollection(collection.id, collection.name),
                    )
                },
            )
        }
        composable(
            route = Routes.GALLERY_COLLECTION,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType },
                navArgument("collectionName") { type = NavType.StringType },
            ),
        ) { entry ->
            GalleryScreen(
                onOpenVault = { navController.navigate(Routes.VAULT) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { navController.navigate(Routes.QUEUE) },
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenCollections = { navController.navigate(Routes.COLLECTIONS) },
                onOpenItem = openItem,
                collectionId = entry.arguments?.getString("collectionId"),
                collectionName = entry.arguments?.getString("collectionName"),
            )
        }
        composable(Routes.TRASH) {
            TrashScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.QUEUE) {
            QueueScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.VAULT) {
            VaultScreen(
                onBack = { navController.popBackStack() },
                onOpenItem = { item -> navController.navigate(Routes.vaultDetail(item.id)) },
            )
        }
        composable(
            route = Routes.VAULT_DETAIL,
            arguments = listOf(navArgument("itemId") { type = NavType.StringType }),
        ) { entry ->
            VaultDetailScreen(
                itemId = entry.arguments?.getString("itemId").orEmpty(),
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenTeraBoxLogin = { navController.navigate(Routes.TERABOX_LOGIN) },
                onOpenFacebookLogin = { navController.navigate(Routes.FACEBOOK_LOGIN) },
            )
        }
        composable(Routes.TERABOX_LOGIN) {
            TeraBoxLoginScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.FACEBOOK_LOGIN) {
            FacebookLoginScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.UPDATE) {
            UpdateScreen(onBack = { navController.popBackStack() })
        }
        composable(
            route = Routes.DETAIL,
            arguments = listOf(navArgument("itemId") { type = NavType.StringType }),
        ) { entry ->
            val itemId = entry.arguments?.getString("itemId").orEmpty()
            DetailScreen(
                itemId = itemId,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
