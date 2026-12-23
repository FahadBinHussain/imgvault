package com.imgvault.app.ui.logs

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.upload.UploadLogEntry
import com.imgvault.app.data.upload.UploadLogStatus
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.common.StatusOk
import com.imgvault.app.ui.theme.BrandColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

/**
 * Upload history (parity #40) — the extension Logs page shape:
 * every queue run's item, hosts, result, reason and time, newest
 * first, bounded retention (200 entries / 90 days), clearable.
 */
@Composable
fun UploadLogsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by ServiceLocator.uploadLogStore.entries
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var confirmClear by remember { mutableStateOf(false) }

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Upload logs",
                subtitle = if (entries.isEmpty()) {
                    "No upload history yet"
                } else {
                    "${entries.size} entries · newest first · kept 90 days"
                },
                onBack = onBack,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    CircleIconButton(
                        icon = Icons.Filled.Delete,
                        description = "Clear upload history",
                        onClick = { confirmClear = true },
                        enabled = entries.isNotEmpty(),
                    )
                },
            )
            if (entries.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Filled.History,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "No uploads logged yet",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = BrandColors.OnBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Every upload run lands here with its hosts, result and reason — " +
                            "including failures and recovered interruptions.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.Muted,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 104.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(entries, key = { it.id }) { entry ->
                        UploadLogRow(entry)
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear upload history?") },
            text = {
                Text("All ${entries.size} log entries are deleted. Uploads and queue rows are not touched.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        try {
                            ServiceLocator.uploadLogStore.clear()
                            Toast.makeText(context, "Upload history cleared", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            Toast.makeText(
                                context,
                                "Clear failed: ${e.message ?: e::class.java.simpleName}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }) { Text("Clear history") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun UploadLogRow(entry: UploadLogEntry) {
    val status = runCatching { UploadLogStatus.valueOf(entry.status) }
        .getOrDefault(UploadLogStatus.INFO)
    val (icon, tint, label) = when (status) {
        UploadLogStatus.SUCCESS -> Triple(Icons.Filled.CheckCircle, StatusOk, "Saved")
        UploadLogStatus.WARNING -> Triple(Icons.Filled.Warning, BrandColors.Warning, "Saved with warning")
        UploadLogStatus.FAILED -> Triple(Icons.Filled.Error, StatusBad, "Failed")
        UploadLogStatus.RETRY -> Triple(Icons.Filled.Refresh, BrandColors.Warning, "Retrying")
        UploadLogStatus.RECOVERED -> Triple(Icons.Filled.History, BrandColors.Warning, "Recovered")
        UploadLogStatus.STARTED -> Triple(Icons.Filled.PlayCircle, BrandColors.AccentSoft, "Started")
        UploadLogStatus.INFO -> Triple(Icons.Filled.Info, BrandColors.AccentSoft, "Info")
    }
    BrandCard {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text(
                    entry.itemTitle.ifBlank { entry.fileName }.ifBlank { "Shared file" },
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                    modifier = Modifier.weight(1f),
                )
                Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
            }
            Spacer(Modifier.height(6.dp))
            val meta = buildList {
                if (entry.hosts.isNotEmpty()) add(entry.hosts.joinToString(", "))
                add(formatLogTime(entry.createdAtMs))
            }.joinToString(" · ")
            Text(meta, style = MaterialTheme.typography.bodySmall, color = BrandColors.Muted)
            if (entry.message.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    entry.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (status == UploadLogStatus.FAILED) StatusBad else BrandColors.OnBackground,
                )
            }
        }
    }
}

private fun formatLogTime(ms: Long): String =
    DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(ms))
