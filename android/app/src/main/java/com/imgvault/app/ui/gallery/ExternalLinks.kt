package com.imgvault.app.ui.gallery

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Open a URL in the browser — the app has no Custom Tabs dependency, so a
 * plain ACTION_VIEW intent is the route the app already uses for opening
 * things outside itself (UpdateViewModel opens system settings the same
 * way). Only http/https URLs open: anything else fails loudly instead of
 * handing a weird scheme to the system.
 *
 * Returns true when the intent was fired, false when there was nothing
 * openable (blank URL, non-http scheme, no browser) — the caller says so
 * out loud instead of looking dead.
 */
fun openExternalUrl(context: Context, url: String): Boolean {
    val target = url.trim()
    if (target.isEmpty()) return false
    val uri = runCatching { Uri.parse(target) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase().orEmpty()
    if (scheme != "http" && scheme != "https") {
        Log.w("ImgVault", "refusing to open non-http(s) URL: $scheme")
        return false
    }
    return try {
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (error: Exception) {
        Log.w("ImgVault", "no app can open $target: ${error.message}")
        false
    }
}
