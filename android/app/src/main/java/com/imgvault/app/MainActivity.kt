package com.imgvault.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.LinkAlreadySavedException
import com.imgvault.app.data.upload.UploadNotifier
import com.imgvault.app.ui.collections.CollectionsScreen
import com.imgvault.app.ui.facebook.FacebookLoginScreen
import com.imgvault.app.ui.gallery.DetailScreen
import com.imgvault.app.ui.gallery.GalleryScreen
import com.imgvault.app.ui.gallery.openExternalUrl
import com.imgvault.app.ui.logs.UploadLogsScreen
import com.imgvault.app.ui.resolve.ResolveScreen
import com.imgvault.app.ui.share.SharedLinksScreen
import com.imgvault.app.ui.settings.SettingsScreen
import com.imgvault.app.ui.terabox.TeraBoxLoginScreen
import com.imgvault.app.ui.theme.BrandColors
import com.imgvault.app.ui.theme.ImgVaultTheme
import com.imgvault.app.ui.theme.ThemeState
import com.imgvault.app.ui.trash.TrashScreen
import com.imgvault.app.ui.update.UpdateScreen
import com.imgvault.app.ui.upload.QueueScreen
import com.imgvault.app.ui.vault.VaultDetailScreen
import com.imgvault.app.ui.vault.VaultScreen
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** a share just arrived — the NavHost opens the queue once it lands */
    private var pendingShare by mutableStateOf(false)

    /**
     * The first item of that share — the queue auto-opens its modal on
     * it (1.0.59), so the destination is picked before any download.
     * Cleared by the queue screen once the modal has opened, never by
     * the navigation effect, or the screen would never see it.
     */
    private var pendingShareItemId by mutableStateOf<String?>(null)

    /** the launch update check found a newer (or below-floor) build — the NavHost opens the Update screen once it lands */
    private var pendingUpdate by mutableStateOf(false)

    /** a notification tap asked for a route (queue/detail, parity #42) */
    private var pendingRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // live theme (1.0.90): the stored picker choice applies on
            // launch and re-applies the moment Settings writes a new
            // one — ThemeState is snapshot state, so the whole tree
            // recolors without a restart
            val storedThemeId by ServiceLocator.settings.settings
                .map { it.themeId }
                .collectAsState(initial = ThemeState.themeId)
            LaunchedEffect(storedThemeId) { ThemeState.apply(storedThemeId) }
            ImgVaultTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AppRoot(
                        pendingShare = pendingShare,
                        onShareConsumed = { pendingShare = false },
                        pendingShareItemId = pendingShareItemId,
                        onShareItemConsumed = { pendingShareItemId = null },
                        pendingUpdate = pendingUpdate,
                        onUpdateConsumed = { pendingUpdate = false },
                        pendingRoute = pendingRoute,
                        onRouteConsumed = { pendingRoute = null },
                    )
                }
            }
        }
        // After setContent: the decor view exists, so the reel
        // extractor's invisible WebView can attach to it.
        reconcileUploadJournal()
        sweepDoneQueue()
        handleIncomingIntent(intent)
        checkForUpdateOnLaunch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTask: every entry point (launcher, share, view,
        // notification tap) routes into this one instance — a share
        // while the app is already open arrives here, not in a new
        // task — take it into the queue the same way, modal included
        setIntent(intent)
        handleIncomingIntent(intent)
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
     * A shared reel / page LINK is enqueued ONLY — nothing is extracted
     * or downloaded here (1.0.59). The queue auto-opens the modal on
     * the first new item, the user picks the destination (and the
     * vault), and only then does the extraction + upload start, from
     * the modal's Upload tap. The 1.0.46 behaviour — extract the link
     * the moment it arrived, before any pick — is gone: a 37 MB reel
     * downloaded before the user had chosen anything. The 1.0.41
     * direct-to-TeraBox upload is gone too — a share must never upload
     * before the user picks.
     */
    /** stuck-upload recovery sweep on app start (parity #41) */
    private fun reconcileUploadJournal() {
        lifecycleScope.launch {
            try {
                val notes = ServiceLocator.uploadJournalReconciler.reconcile(processStart = true)
                if (notes.isNotEmpty()) {
                    Toast.makeText(this@MainActivity, notes.first(), Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Log.w("ImgVault", "upload journal reconcile failed: ${e.message}")
            }
        }
    }

    /**
     * DONE-queue verification on launch (1.0.104): a DONE row the
     * gallery cannot show heals itself from the host listing, or
     * flips to needs-attention with a Repair action — the user
     * never has to retry/re-share a row that already says success.
     */
    private fun sweepDoneQueue() {
        lifecycleScope.launch {
            ServiceLocator.doneQueueHealSweep.sweep()
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        // notification tap (parity #42): open queue or the saved item
        val openRoute = intent?.getStringExtra(UploadNotifier.EXTRA_OPEN_ROUTE)
        if (incomingIntentKind(intent?.action, openRoute != null) == IncomingIntentKind.NOTIFICATION) {
            pendingRoute = when (openRoute) {
                UploadNotifier.ROUTE_DETAIL -> {
                    val itemId = intent.getStringExtra(UploadNotifier.EXTRA_ITEM_ID).orEmpty()
                    if (itemId.isEmpty()) Routes.QUEUE else Routes.detail(itemId)
                }
                else -> Routes.QUEUE
            }
            return
        }
        // ACTION_VIEW (parity #44): another app opened a media/scene
        // file with ImgVault — queue it exactly like a share, pick
        // before anything uploads. Web links are never claimed.
        if (incomingIntentKind(intent?.action, openRoute != null) == IncomingIntentKind.VIEW_FILE) {
            val uri = intent?.data
            if (uri == null) {
                Toast.makeText(this, "That file could not be opened — no file was attached.", Toast.LENGTH_LONG).show()
                return
            }
            lifecycleScope.launch {
                val queued = try {
                    ServiceLocator.uploadQueue.enqueueView(uri)
                } catch (e: Exception) {
                    Log.w("ImgVault", "view intake failed: ${e.message}")
                    null
                }
                if (queued == null) {
                    Toast.makeText(
                        this@MainActivity,
                        "That file could not be read — nothing was queued.",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                pendingShareItemId = queued.id
                pendingShare = true
            }
            return
        }
        handleShareIntent(intent)
    }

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
            // The first new item is the modal's auto-open target; the
            // rest wait in the queue as before (ACTION_SEND_MULTIPLE).
            pendingShareItemId = queued.firstOrNull()?.id
            pendingShare = true
        }
    }
}

/** what an incoming intent asks the one MainActivity instance to do */
enum class IncomingIntentKind {
    /** notification tap carrying an open-route extra */
    NOTIFICATION,

    /** ACTION_VIEW on a media/scene file — queued like a share */
    VIEW_FILE,

    /** ACTION_SEND / SEND_MULTIPLE share into the queue */
    SHARE,

    /** launcher / installer return / anything else — just come forward */
    PLAIN,
}

/**
 * Pure routing decision for every entry point into the singleTask
 * MainActivity. The notification extra wins over the action (the
 * PendingIntent is explicit, actionless); a share or view while the
 * app is already open arrives via onNewIntent and must still be
 * processed, never dropped as a plain relaunch.
 */
fun incomingIntentKind(action: String?, hasOpenRoute: Boolean): IncomingIntentKind = when {
    hasOpenRoute -> IncomingIntentKind.NOTIFICATION
    action == Intent.ACTION_VIEW -> IncomingIntentKind.VIEW_FILE
    action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE ->
        IncomingIntentKind.SHARE
    else -> IncomingIntentKind.PLAIN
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
    const val GALLERY_TAG = "gallery-tag/{tag}"
    const val SHARED_LINKS = "shared-links"
    const val UPLOAD_LOGS = "upload-logs"
    const val RESOLVE = "resolve"

    fun detail(itemId: String) = "detail/$itemId"
    fun vaultDetail(itemId: String) = "vault-detail/$itemId"

    /** the gallery scoped to one exact tag — encoded, a tag may hold a slash */
    fun galleryForTag(tag: String) = "gallery-tag/${Uri.encode(tag)}"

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
    pendingShareItemId: String? = null,
    onShareItemConsumed: () -> Unit = {},
    pendingUpdate: Boolean = false,
    onUpdateConsumed: () -> Unit = {},
    pendingRoute: String? = null,
    onRouteConsumed: () -> Unit = {},
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    // gallery Add files / Paste URL (#5/#6) queue a row, then land
    // on the queue with its sheet open — same auto-open as a share
    var localAutoOpenItemId by remember { mutableStateOf<String?>(null) }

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

    // the four bottom-navigation tabs; tapping one switches tab
    // instead of stacking another copy of the screen
    val openTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    LaunchedEffect(pendingShare) {
        if (pendingShare) {
            openTab(Routes.QUEUE)
            onShareConsumed()
        }
    }

    LaunchedEffect(pendingRoute) {
        val route = pendingRoute
        if (route != null) {
            if (route == Routes.QUEUE) openTab(Routes.QUEUE)
            else navController.navigate(route)
            onRouteConsumed()
        }
    }

    LaunchedEffect(pendingUpdate) {
        if (pendingUpdate) {
            navController.navigate(Routes.UPDATE)
            onUpdateConsumed()
        }
    }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val queueHasItems by remember {
        ServiceLocator.uploadQueue.items.map { it.isNotEmpty() }
    }.collectAsState(initial = false)
    val showBottomNav = currentRoute in BOTTOM_NAV_ROUTES ||
        currentRoute == Routes.GALLERY_COLLECTION ||
        currentRoute == Routes.GALLERY_TAG

    Box(modifier = Modifier.fillMaxSize()) {
    NavHost(navController = navController, startDestination = Routes.GALLERY) {
        composable(Routes.GALLERY) {
            GalleryScreen(
                onOpenVault = { openTab(Routes.VAULT) },
                onOpenSettings = { openTab(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { openTab(Routes.QUEUE) },
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenCollections = { navController.navigate(Routes.COLLECTIONS) },
                onOpenSharedLinks = { navController.navigate(Routes.SHARED_LINKS) },
                onOpenItem = openItem,
                onQueuedItem = { id ->
                    localAutoOpenItemId = id
                    openTab(Routes.QUEUE)
                },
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
                onOpenVault = { openTab(Routes.VAULT) },
                onOpenSettings = { openTab(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { openTab(Routes.QUEUE) },
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenCollections = { navController.navigate(Routes.COLLECTIONS) },
                onOpenSharedLinks = { navController.navigate(Routes.SHARED_LINKS) },
                onOpenItem = openItem,
                onQueuedItem = { id ->
                    localAutoOpenItemId = id
                    openTab(Routes.QUEUE)
                },
                collectionId = entry.arguments?.getString("collectionId"),
                collectionName = entry.arguments?.getString("collectionName"),
            )
        }
        composable(
            route = Routes.GALLERY_TAG,
            arguments = listOf(
                navArgument("tag") { type = NavType.StringType },
            ),
        ) { entry ->
            GalleryScreen(
                onOpenVault = { openTab(Routes.VAULT) },
                onOpenSettings = { openTab(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { openTab(Routes.QUEUE) },
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenCollections = { navController.navigate(Routes.COLLECTIONS) },
                onOpenSharedLinks = { navController.navigate(Routes.SHARED_LINKS) },
                onOpenItem = openItem,
                onQueuedItem = { id ->
                    localAutoOpenItemId = id
                    openTab(Routes.QUEUE)
                },
                tag = entry.arguments?.getString("tag"),
            )
        }
        composable(Routes.TRASH) {
            TrashScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.QUEUE) {
            QueueScreen(
                onBack = { navController.popBackStack() },
                onOpenLogs = { navController.navigate(Routes.UPLOAD_LOGS) },
                onOpenResolve = { navController.navigate(Routes.RESOLVE) },
                autoOpenItemId = localAutoOpenItemId ?: pendingShareItemId,
                onAutoOpenConsumed = {
                    localAutoOpenItemId = null
                    onShareItemConsumed()
                },
            )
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
                onOpenTrash = { navController.navigate(Routes.TRASH) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenSharedLinks = { navController.navigate(Routes.SHARED_LINKS) },
                onOpenLogs = { navController.navigate(Routes.UPLOAD_LOGS) },
                onOpenResolve = { navController.navigate(Routes.RESOLVE) },
            )
        }
        composable(Routes.SHARED_LINKS) {
            SharedLinksScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.UPLOAD_LOGS) {
            UploadLogsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.RESOLVE) {
            ResolveScreen(
                onBack = { navController.popBackStack() },
                onOpenItem = { id -> navController.navigate(Routes.detail(id)) },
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
                onOpenTag = { tag -> navController.navigate(Routes.galleryForTag(tag)) },
            )
        }
    }
    if (showBottomNav) {
        // the scrim the floating bar sits on, so tiles fade under it
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(118.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, BrandColors.BackgroundDeep.copy(alpha = 0.92f)),
                    ),
                ),
        )
        BottomNavBar(
            currentRoute = currentRoute,
            queueHasItems = queueHasItems,
            onOpenTab = openTab,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
    }
}

/** the routes that show the floating bottom navigation */
private val BOTTOM_NAV_ROUTES = setOf(
    Routes.GALLERY,
    Routes.VAULT,
    Routes.QUEUE,
    Routes.SETTINGS,
)

private data class BottomTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
)

/**
 * The approved floating pill navigation: Gallery / Vault / Queue /
 * Settings, the current tab lit, a pink dot on Queue while anything
 * waits in it.
 */
@Composable
private fun BottomNavBar(
    currentRoute: String?,
    queueHasItems: Boolean,
    onOpenTab: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs = listOf(
        BottomTab(Routes.GALLERY, "Gallery", Icons.Filled.GridView),
        BottomTab(Routes.VAULT, "Vault", Icons.Filled.Lock),
        BottomTab(Routes.QUEUE, "Queue", Icons.Filled.CloudUpload),
        BottomTab(Routes.SETTINGS, "Settings", Icons.Filled.Tune),
    )
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = BrandColors.Surface.copy(alpha = 0.97f),
        border = androidx.compose.foundation.BorderStroke(1.dp, BrandColors.OnBackground.copy(alpha = 0.10f)),
        shadowElevation = 16.dp,
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, bottom = 16.dp)
            .height(68.dp),
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                val selected = currentRoute == tab.route ||
                    (tab.route == Routes.GALLERY && currentRoute == Routes.GALLERY_COLLECTION)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(17.dp))
                        .background(
                            if (selected) {
                                BrandColors.Accent.copy(alpha = 0.22f)
                            } else {
                                Color.Transparent
                            },
                        )
                        .clickable { onOpenTab(tab.route) },
                ) {
                    Box {
                        Icon(
                            imageVector = tab.icon,
                            contentDescription = tab.label,
                            tint = if (selected) BrandColors.AccentSoft else BrandColors.Faint,
                            modifier = Modifier.size(22.dp),
                        )
                        if (tab.route == Routes.QUEUE && queueHasItems) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(7.dp)
                                    .background(BrandColors.Dot, CircleShape)
                                    .padding(0.dp),
                            )
                        }
                    }
                    Text(
                        text = tab.label,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) BrandColors.OnBackground else BrandColors.Faint,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
        }
    }
}

