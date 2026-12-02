package com.imgvault.app.ui.facebook

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Log in to Facebook inside the app, in a real WebView (1.0.41).
 *
 * Why: a shared reel is only a link, and a reel that needs login shows
 * the extractor a login wall instead of a video. The login lives in the
 * WebView's own CookieManager (persisted across restarts), and the
 * extractor reads those cookies — for the plain-HTTP fetch and for the
 * WebView fallback — so a logged-in reel extracts. No password is ever
 * read or stored by the app: the user types it into Facebook's own page,
 * and only the session cookie stays, in the WebView jar.
 *
 * Same shape as TeraBoxLoginScreen: a visible WebView, status text, a
 * Done button once the session cookie (`c_user=`) is seen. When the
 * session eventually dies, the extraction fails loudly naming the login,
 * and the user comes back here and signs in again.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FacebookLoginScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var status by remember {
        mutableStateOf("Sign in to Facebook below — reels that need login will extract after this.")
    }
    var loggedIn by remember { mutableStateOf(false) }

    fun syncFromWebView() {
        val cookies = CookieManager.getInstance()
            .getCookie("https://www.facebook.com").orEmpty()
        if (cookies.contains("c_user=")) {
            Log.i("ImgVault", "facebook webview login: session cookie captured")
            status = "Logged in to Facebook — share a reel again and it will extract."
            loggedIn = true
        } else {
            status = "Not signed in yet — sign in to Facebook below."
            loggedIn = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Log in to Facebook") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (loggedIn) {
                Button(
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) { Text("Done") }
            }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.userAgentString =
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) {
                                super.onPageFinished(view, url)
                                syncFromWebView()
                            }
                        }
                        loadUrl("https://www.facebook.com/login")
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
