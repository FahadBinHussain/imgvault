package com.imgvault.app.ui.gallery

import android.annotation.SuppressLint
import android.app.Activity
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.imgvault.app.data.cache.AppCache
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.scene.SceneFileStore
import com.imgvault.app.data.scene.sceneConfigJson
import com.imgvault.app.data.scene.sceneConfigUnreadable
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.theme.BrandColors
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.CancellationException

/**
 * The in-app 3D scene viewer (parity #2) — a full-screen overlay on
 * the detail screen. Rendering is the shared `packages/scene-viewer`
 * core (Spark Gaussian splats, OrbitControls touch orbit/pinch/pan)
 * bundled into assets; this composable owns the native half:
 * downloading the .spz with named progress ([SceneFileStore]),
 * serving page/bundle/scene/config same-origin through the WebView
 * interceptor, and turning every failure — download, mint, parse —
 * into a loud named error with Retry. Never a black pane.
 */
private sealed interface SceneViewerState {
    data class Loading(val step: String, val read: Long, val total: Long) :
        SceneViewerState

    data class Ready(val file: File) : SceneViewerState
    data class Failed(val reason: String) : SceneViewerState
}

@Composable
fun SceneViewerOverlay(item: MediaItem, onClose: () -> Unit) {
    val context = LocalContext.current
    var attempt by remember(item.id) { mutableStateOf(0) }
    var state by remember(item.id) {
        mutableStateOf<SceneViewerState>(
            SceneViewerState.Loading("Preparing scene…", 0, -1),
        )
    }
    // a page-side failure (splat parse, renderer init) reported over
    // the bridge — shown over the WebView with the core's own words
    var pageError by remember(item.id) { mutableStateOf<String?>(null) }
    var immersive by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(item.id, attempt) {
        pageError = null
        state = SceneViewerState.Loading("Preparing scene…", 0, -1)
        state = try {
            val file = SceneFileStore.ensureSceneFile(context, item) { step, read, total ->
                state = SceneViewerState.Loading(step, read, total)
            }
            SceneViewerState.Ready(file)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("ImgVault", "scene viewer failed for ${item.id}", error)
            SceneViewerState.Failed(
                error.message ?: "The scene could not be loaded " +
                    "(${error.javaClass.simpleName}).",
            )
        }
    }

    // immersive toggle from the page's fullscreen button; always
    // restored when the overlay leaves, however it leaves
    DisposableEffect(immersive) {
        val activity = context as? Activity
        if (activity != null) {
            val controller = WindowCompat.getInsetsController(
                activity.window,
                activity.window.decorView,
            )
            if (immersive) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (activity != null && immersive) {
                WindowCompat.getInsetsController(
                    activity.window,
                    activity.window.decorView,
                ).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    BackHandler { onClose() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BrandColors.BackgroundDeep),
    ) {
        when (val current = state) {
            is SceneViewerState.Loading -> SceneViewerLoading(current)
            is SceneViewerState.Failed -> SceneViewerFailure(
                reason = current.reason,
                onRetry = { attempt++ },
                onClose = onClose,
            )
            is SceneViewerState.Ready -> {
                SceneWebView(
                    item = item,
                    sceneFile = current.file,
                    reloadKey = attempt,
                    onPageError = { pageError = it },
                    onToggleFullscreen = { immersive = !immersive },
                )
                pageError?.let { reason ->
                    SceneViewerFailure(
                        reason = "The scene renderer failed: $reason",
                        onRetry = { attempt++ },
                        onClose = onClose,
                    )
                }
            }
        }

        // native close — always reachable, even if the page dies
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(14.dp),
        ) {
            CircleIconButton(
                icon = Icons.Filled.Close,
                description = "Close 3D viewer",
                onClick = onClose,
            )
        }

        if (sceneConfigUnreadable(item) && state is SceneViewerState.Ready &&
            pageError == null
        ) {
            Text(
                text = "Stored scene config is not valid JSON — " +
                    "opening with auto-fit framing",
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 24.dp, vertical = 52.dp)
                    .background(
                        Color(0xFF0C0518).copy(alpha = 0.72f),
                        RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
private fun SceneViewerLoading(state: SceneViewerState.Loading) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Filled.ViewInAr,
            contentDescription = null,
            tint = BrandColors.AccentSoft,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            state.step,
            style = MaterialTheme.typography.titleMedium,
            color = BrandColors.OnBackground,
        )
        if (state.total > 0 && state.read > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                "${AppCache.formatBytes(state.read)} of " +
                    AppCache.formatBytes(state.total),
                style = MaterialTheme.typography.bodyMedium,
                color = BrandColors.Muted,
            )
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(
                progress = {
                    (state.read.toFloat() / state.total).coerceIn(0f, 1f)
                },
                color = BrandColors.Accent,
                trackColor = BrandColors.SurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Spacer(Modifier.height(20.dp))
            CircularProgressIndicator(color = BrandColors.Accent)
        }
    }
}

@Composable
private fun SceneViewerFailure(
    reason: String,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BrandColors.BackgroundDeep.copy(alpha = 0.94f))
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Filled.ViewInAr,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "The 3D scene could not be opened",
                style = MaterialTheme.typography.titleMedium,
                color = BrandColors.OnBackground,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                reason,
                style = MaterialTheme.typography.bodyMedium,
                color = BrandColors.Muted,
            )
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onRetry, shape = RoundedCornerShape(16.dp)) {
                    Text("Retry")
                }
                TextButton(onClick = onClose) {
                    Text("Close", color = BrandColors.AccentSoft)
                }
            }
        }
    }
}

/** the bridge the bundled page talks back through (entry.js) */
private class SceneBridge(
    private val onPageError: (String) -> Unit,
    private val onToggleFullscreen: () -> Unit,
) {
    @JavascriptInterface
    fun onViewerError(message: String) {
        onPageError(message)
    }

    @JavascriptInterface
    fun onToggleFullscreen() {
        onToggleFullscreen.invoke()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SceneWebView(
    item: MediaItem,
    sceneFile: File,
    reloadKey: Int,
    onPageError: (String) -> Unit,
    onToggleFullscreen: () -> Unit,
) {
    val title = item.title.ifBlank { item.fileName.ifBlank { "3D Scene" } }
    // callbacks land on the WebView's JS thread — hop to main for state
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                setBackgroundColor(android.graphics.Color.parseColor("#12081F"))
                addJavascriptInterface(
                    SceneBridge(
                        onPageError = { msg ->
                            mainHandler.post { onPageError(msg) }
                        },
                        onToggleFullscreen = {
                            mainHandler.post { onToggleFullscreen() }
                        },
                    ),
                    "AndroidSceneBridge",
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val url = request.url
                        // the page may only ever talk to itself: page +
                        // bundle from assets, scene bytes from the
                        // native cache, config from the stored row.
                        // Anything else is refused loudly in the log —
                        // no host URL or credential reaches the page.
                        if (url.host != SCENE_HOST) {
                            Log.w(
                                "ImgVault",
                                "scene viewer blocked external request: " +
                                    "${url.scheme}://${url.host}${url.path}",
                            )
                            return WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                403,
                                "Blocked",
                                emptyMap(),
                                ByteArrayInputStream(
                                    "external requests are blocked in the scene viewer"
                                        .toByteArray(),
                                ),
                            )
                        }
                        return when (url.path) {
                            "/scene-viewer.html" -> assetResponse(
                                ctx, "scene-viewer/scene-viewer.html", "text/html",
                            )
                            "/scene-viewer.js" -> assetResponse(
                                ctx, "scene-viewer/scene-viewer.js",
                                "application/javascript",
                            )
                            "/scene.spz" -> WebResourceResponse(
                                "application/octet-stream",
                                null,
                                200,
                                "OK",
                                mapOf(
                                    "Content-Length" to sceneFile.length().toString(),
                                    "Cache-Control" to "no-store",
                                ),
                                FileInputStream(sceneFile),
                            )
                            "/scene-config.json" -> WebResourceResponse(
                                "application/json",
                                "utf-8",
                                200,
                                "OK",
                                mapOf("Cache-Control" to "no-store"),
                                ByteArrayInputStream(
                                    (sceneConfigJson(item) ?: "null").toByteArray(),
                                ),
                            )
                            else -> {
                                Log.w(
                                    "ImgVault",
                                    "scene viewer unknown path: ${url.path}",
                                )
                                WebResourceResponse(
                                    "text/plain",
                                    "utf-8",
                                    404,
                                    "Not found",
                                    emptyMap(),
                                    ByteArrayInputStream(ByteArray(0)),
                                )
                            }
                        }
                    }
                }
                loadUrl(sceneViewerUrl(item.id, title))
            }
        },
        update = { view ->
            // Retry after a page-side failure reloads the same scene;
            // the native download already proved the bytes
            val tag = view.tag as? Int
            if (tag != reloadKey) {
                view.tag = reloadKey
                if (tag != null) view.loadUrl(sceneViewerUrl(item.id, title))
            }
        },
        onRelease = { view ->
            view.stopLoading()
            view.removeJavascriptInterface("AndroidSceneBridge")
            view.destroy()
        },
    )
}

private const val SCENE_HOST = "imgvault.scene"

/** the one URL the viewer page is ever loaded from — id + title only */
internal fun sceneViewerUrl(itemId: String, title: String): String =
    "https://$SCENE_HOST/scene-viewer.html" +
        "?id=${percentEncode(itemId)}&title=${percentEncode(title)}"

/** RFC 3986 percent-encoding for the two query values (pure, tested) */
internal fun percentEncode(value: String): String {
    val out = StringBuilder()
    for (byte in value.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '-' || c == '_' || c == '.' || c == '~'
        ) {
            out.append(c)
        } else {
            out.append("%%%02X".format(byte.toInt() and 0xFF))
        }
    }
    return out.toString()
}

private fun assetResponse(
    context: android.content.Context,
    assetPath: String,
    mimeType: String,
): WebResourceResponse = WebResourceResponse(
    mimeType,
    "utf-8",
    200,
    "OK",
    mapOf("Cache-Control" to "no-store"),
    context.assets.open(assetPath),
)
