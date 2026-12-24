package com.imgvault.app.ui.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The update screen.
 *
 * Every state says what is going on out loud: no silent spinner, no blank
 * screen. The install method is always named on screen — the system prompt is
 * the install method, and the user has to see that.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateScreen(
    onBack: () -> Unit,
    viewModel: UpdateViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Opening the screen checks — the launch check navigates here
    // exactly so the user sees the result without tapping anything,
    // and a manual open checks too instead of showing a stale Idle.
    LaunchedEffect(Unit) {
        viewModel.check()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("App update") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (val current = state) {
                is UpdateState.Idle -> {
                    Text("Check whether a newer build is published.", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { viewModel.check() }) { Text("Check for updates") }
                }

                is UpdateState.Checking -> {
                    // Small inline state only — the screen stays readable,
                    // no full-screen overlay or giant ring (2026-12-24).
                    Button(onClick = {}, enabled = false) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text("  Checking…")
                    }
                    Text(
                        "Asking the server what the newest build is…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is UpdateState.UpToDate -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "You're on the latest version",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                upToDateMessage(
                                    current,
                                    java.text.SimpleDateFormat(
                                        "HH:mm:ss",
                                        java.util.Locale.US,
                                    ).format(java.util.Date(current.checkedAtMs)),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    OutlinedButton(onClick = { viewModel.check() }) { Text("Check again") }
                }

                is UpdateState.Available -> {
                    UpdateCard(
                        title = "Version ${current.manifest.versionName} is available",
                        body = buildString {
                            append("You have ${viewModel.installed.value.versionName}.")
                            if (current.manifest.sizeBytes > 0) {
                                append(" The download is ")
                                append(current.manifest.sizeBytes / (1024 * 1024))
                                append(" MB.")
                            }
                            if (current.manifest.notes.isNotBlank()) {
                                append("\n\n")
                                append(current.manifest.notes)
                            }
                        },
                    )
                    Button(onClick = { viewModel.download() }) { Text("Download") }
                }

                is UpdateState.Blocked -> {
                    UpdateCard(
                        title = "This build is no longer accepted",
                        body = "The server requires version ${current.manifest.minSupportedVersionCode} " +
                            "or newer, and this app is version ${current.installedVersionCode}. " +
                            "Update before using the app again.",
                    )
                    Button(onClick = { viewModel.download() }) { Text("Update now") }
                }

                is UpdateState.Downloading -> {
                    UpdateProgressCard(
                        title = "Downloading version ${current.manifest.versionName}…",
                        progress = current.progress,
                        totalSizeBytes = current.manifest.sizeBytes,
                        caption = "The system install prompt opens by itself when it lands.",
                    )
                }

                is UpdateState.ReadyToInstall -> {
                    UpdateCard(
                        title = "The update is downloaded and verified",
                        body = "Version ${current.manifest.versionName} is ready. The system installer asks " +
                            "you to confirm — Android always shows that prompt for an app update." +
                            (current.notice?.let { "\n\n$it" } ?: ""),
                    )
                    UpdateMethodBadge(text = "Android PackageInstaller (you confirm)")
                    Button(onClick = { viewModel.install() }) { Text("Install the update") }
                }

                is UpdateState.Installing -> {
                    UpdateProgressCard(
                        title = "Installing version ${current.manifest.versionName}",
                        progress = null,
                        totalSizeBytes = 0L,
                        caption = "Confirm the system prompt to finish.",
                    )
                    UpdateMethodBadge(text = "Android PackageInstaller (you confirm)")
                }

                is UpdateState.Installed -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "Update installed",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    "The new build is in place. Restart the app to use it.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                is UpdateState.Failed -> {
                    UpdateCard(title = "The update did not go through", body = current.message)
                    if (current.apk != null) {
                        // the verified APK is still on disk — retrying the
                        // install must not mean downloading it again
                        Button(onClick = { viewModel.install() }) { Text("Install the update") }
                    }
                    OutlinedButton(onClick = { viewModel.check() }) { Text("Try again") }
                }
            }
        }
    }
}

@Composable
private fun UpdateCard(title: String, body: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Calm inline progress: a small spinner (or a thin linear bar when the
 * fraction is known) inside a card. Replaces the giant wavy ring overlay
 * removed 2026-12-24 — the rest of the screen stays readable.
 */
@Composable
private fun UpdateProgressCard(
    title: String,
    progress: Float?,
    totalSizeBytes: Long,
    caption: String,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                val pct = (progress.coerceIn(0f, 1f) * 100).toInt()
                val sizeText = if (totalSizeBytes > 0L) {
                    val totalMb = totalSizeBytes / (1024.0 * 1024.0)
                    " · %.1f / %.1f MB".format(totalMb * progress.coerceIn(0f, 1f), totalMb)
                } else {
                    ""
                }
                Text(
                    "$pct%$sizeText",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                caption,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The visible badge that names the install method (never implied). */
@Composable
fun UpdateMethodBadge(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.PhoneAndroid,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}
