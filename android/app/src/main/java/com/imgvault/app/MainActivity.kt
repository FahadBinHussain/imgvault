package com.imgvault.app

import android.content.Intent
import android.os.Bundle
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
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.ui.gallery.DetailScreen
import com.imgvault.app.ui.gallery.GalleryScreen
import com.imgvault.app.ui.settings.SettingsScreen
import com.imgvault.app.ui.terabox.TeraBoxLoginScreen
import com.imgvault.app.ui.theme.ImgVaultTheme
import com.imgvault.app.ui.update.UpdateScreen
import com.imgvault.app.ui.upload.QueueScreen
import com.imgvault.app.ui.vault.VaultDetailScreen
import com.imgvault.app.ui.vault.VaultScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** a share just arrived — the NavHost opens the queue once it lands */
    private var pendingShare by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        setContent {
            ImgVaultTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AppRoot(pendingShare = pendingShare, onShareConsumed = { pendingShare = false })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop: a share while the app is already open arrives here,
        // not in a new activity — take it into the queue the same way
        setIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * A share from another app: copy the file(s) into the queue and open
     * the queue screen. The copy is the durable part — the content URI
     * permission dies with the share, so the queue holds its own file.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND && intent?.action != Intent.ACTION_SEND_MULTIPLE) return
        lifecycleScope.launch {
            val queued = ServiceLocator.uploadQueue.enqueueShare(intent)
            if (queued > 0) pendingShare = true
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
    const val QUEUE = "upload-queue"

    fun detail(itemId: String) = "detail/$itemId"
    fun vaultDetail(itemId: String) = "vault-detail/$itemId"
}

@Composable
fun AppRoot(
    pendingShare: Boolean = false,
    onShareConsumed: () -> Unit = {},
) {
    val navController = rememberNavController()

    LaunchedEffect(pendingShare) {
        if (pendingShare) {
            navController.navigate(Routes.QUEUE)
            onShareConsumed()
        }
    }

    NavHost(navController = navController, startDestination = Routes.GALLERY) {
        composable(Routes.GALLERY) {
            GalleryScreen(
                onOpenVault = { navController.navigate(Routes.VAULT) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenUpdate = { navController.navigate(Routes.UPDATE) },
                onOpenQueue = { navController.navigate(Routes.QUEUE) },
                onOpenItem = { item -> navController.navigate(Routes.detail(item.id)) },
            )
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
            )
        }
        composable(Routes.TERABOX_LOGIN) {
            TeraBoxLoginScreen(onBack = { navController.popBackStack() })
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
