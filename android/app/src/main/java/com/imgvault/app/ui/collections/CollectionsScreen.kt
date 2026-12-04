@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.collections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.imgvault.app.data.collections.Collection

/**
 * The collections list.
 *
 * Each row names the collection and how many items it holds (the stored
 * `image_count`, kept by the item operations — trash, restore, assign).
 * Tapping a row opens the collection in the gallery, scoped to that
 * collection's items, with a banner and a way back to all items.
 */
@Composable
fun CollectionsScreen(
    onBack: () -> Unit,
    onOpenCollection: (Collection) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: CollectionsViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()

    var showCreate by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Collection?>(null) }
    var deleting by remember { mutableStateOf<Collection?>(null) }

    LaunchedEffect(Unit) { viewModel.load() }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Collections") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showCreate = true }, enabled = !busy) {
                        Icon(Icons.Filled.Add, contentDescription = "New collection")
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (val current = state) {
                CollectionsUiState.Loading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))

                is CollectionsUiState.Failed -> Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(text = "The collections could not be loaded", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = viewModel::load) { Text("Retry") }
                }

                is CollectionsUiState.Ready -> {
                    if (current.collections.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(text = "No collections yet", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "Create one, then assign items to it from an item's detail screen.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            if (current.notice != null) {
                                item {
                                    Text(
                                        text = current.notice,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    )
                                }
                            }
                            items(current.collections, key = { it.id }) { collection ->
                                ListItem(
                                    headlineContent = { Text(collection.name) },
                                    supportingContent = {
                                        Text(
                                            text = listOfNotNull(
                                                collection.description.ifBlank { null },
                                                "${collection.imageCount} item${if (collection.imageCount == 1) "" else "s"}",
                                            ).joinToString(" · "),
                                        )
                                    },
                                    leadingContent = {
                                        Icon(Icons.Filled.Folder, contentDescription = null)
                                    },
                                    trailingContent = {
                                        Row {
                                            IconButton(onClick = { renaming = collection }, enabled = !busy) {
                                                Icon(Icons.Filled.Edit, contentDescription = "Rename ${collection.name}")
                                            }
                                            IconButton(onClick = { deleting = collection }, enabled = !busy) {
                                                Icon(Icons.Filled.Delete, contentDescription = "Delete ${collection.name}")
                                            }
                                        }
                                    },
                                    modifier = Modifier.clickable { onOpenCollection(collection) },
                                )
                            }
                        }
                    }
                    if (current.notice != null && current.collections.isEmpty()) {
                        Text(
                            text = current.notice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(16.dp),
                        )
                    }
                }
            }
        }
    }

    if (showCreate) {
        CollectionNameDialog(
            title = "New collection",
            onDismiss = { showCreate = false },
            onSave = { name, description ->
                showCreate = false
                viewModel.create(name, description)
            },
        )
    }

    renaming?.let { collection ->
        CollectionNameDialog(
            title = "Rename collection",
            initialName = collection.name,
            initialDescription = collection.description,
            onDismiss = { renaming = null },
            onSave = { name, _ ->
                renaming = null
                viewModel.rename(collection.id, name)
            },
        )
    }

    deleting?.let { collection ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete \"${collection.name}\"?") },
            text = {
                Text(
                    "The ${collection.imageCount} item${if (collection.imageCount == 1) "" else "s"} in it stay in the gallery — they just lose the assignment.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    viewModel.delete(collection.id, collection.name)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun CollectionNameDialog(
    title: String,
    initialName: String = "",
    initialDescription: String = "",
    onDismiss: () -> Unit,
    onSave: (name: String, description: String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank()) {
                    error = "Collection name is required"
                    return@TextButton
                }
                onSave(name, description)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
