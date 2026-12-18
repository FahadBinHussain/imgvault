package com.imgvault.app.ui.share

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.imgvault.app.data.share.CreatedShareLink
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.gallery.copyToClipboard
import com.imgvault.app.ui.theme.BrandColors

/**
 * The created/refreshed public link. The URL is shown only here
 * (user data — never logged), with the anyone-with-the-link
 * warning the web shape implies: no expiry, no password, revoke
 * is the only off switch.
 */
@Composable
fun ShareLinkDialog(
    link: CreatedShareLink,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (link.refreshedExisting) "Share link refreshed" else "Share link created") },
        text = {
            Column {
                Text(
                    link.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                )
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        link.url,
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.AccentSoft,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Anyone with this link can view it — there is no expiry or password. " +
                        "Revoke it from Settings → Shared links when it should stop working.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusBad,
                )
                if (link.refreshedExisting) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "The same URL now shows the latest snapshot.",
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (copyToClipboard(context, "ImgVault share link", link.url)) {
                    Toast.makeText(context, "Share link copied", Toast.LENGTH_SHORT).show()
                    onDismiss()
                } else {
                    Toast.makeText(
                        context,
                        "Copy failed — the clipboard refused it. Long-press the link to copy it.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }) { Text("Copy link") }
        },
        dismissButton = {
            TextButton(onClick = {
                if (shareText(context, link.title, link.url)) {
                    onDismiss()
                } else {
                    Toast.makeText(context, "No app accepted the share.", Toast.LENGTH_LONG).show()
                }
            }) { Text("Share…") }
        },
    )
}
