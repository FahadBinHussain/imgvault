@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package com.imgvault.app.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.imgvault.app.data.DetailEdits
import com.imgvault.app.data.editCreationDateText
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.normalizeEditTags
import com.imgvault.app.data.validateDetailEdits
import com.imgvault.app.ui.theme.BrandColors
import java.time.Instant
import java.time.ZoneOffset

/**
 * The detail edit sheet (parity #32) — one Save for the whole field
 * set, like the web lightbox's edit mode. Fields follow the kind:
 * every item edits title / description / tags / creation date /
 * source URLs; a link item adds its link URL; an image adds the two
 * host URLs the web edits (Pixvid / ImgBB). Filemoon / uDrop /
 * TeraBox / Telegram URLs are not offered — editable nowhere, their
 * cleanup ids ride beside them.
 *
 * Validation runs before the sheet closes and names the field that
 * cannot save; the write itself is the parent's (optimistic apply,
 * loud failure, revert).
 */
@Composable
fun DetailEditSheet(
    item: MediaItem,
    onDismiss: () -> Unit,
    onSave: (DetailEdits) -> Unit,
) {
    var title by remember(item.id) { mutableStateOf(item.pageTitle) }
    var description by remember(item.id) { mutableStateOf(item.description) }
    var tags by remember(item.id) { mutableStateOf(item.tags) }
    var newTag by remember(item.id) { mutableStateOf("") }
    var creationDate by remember(item.id) {
        mutableStateOf(editCreationDateText(item.creationDate))
    }
    var sourcePageUrl by remember(item.id) { mutableStateOf(item.sourcePageUrl) }
    var sourceImageUrl by remember(item.id) { mutableStateOf(item.sourceImageUrl) }
    var linkUrl by remember(item.id) { mutableStateOf(item.linkUrl) }
    var pixvidUrl by remember(item.id) { mutableStateOf(item.pixvidUrl) }
    var imgbbUrl by remember(item.id) { mutableStateOf(item.imgbbUrl) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var showDatePicker by remember(item.id) { mutableStateOf(false) }

    fun addTags(raw: String) {
        val added = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (added.isNotEmpty()) tags = normalizeEditTags(tags + added)
        newTag = ""
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = BrandColors.Surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 720.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Edit details",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = BrandColors.OnBackground,
            )
            EditField("Title", title, { title = it })
            EditField("Description", description, { description = it }, singleLine = false)

            Text(
                text = "TAGS",
                style = MaterialTheme.typography.labelMedium,
                color = BrandColors.Muted,
            )
            if (tags.isEmpty()) {
                Text(
                    text = "No tags",
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.Faint,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    tags.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = BrandColors.SurfaceVariant,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 14.dp, end = 6.dp),
                            ) {
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = BrandColors.OnBackground,
                                    modifier = Modifier.padding(vertical = 7.dp),
                                )
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Remove tag $tag",
                                    tint = BrandColors.Muted,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clickable { tags = tags - tag }
                                        .padding(2.dp),
                                )
                            }
                        }
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newTag,
                    onValueChange = { newTag = it },
                    singleLine = true,
                    placeholder = { Text("Add a tag", color = BrandColors.Faint) },
                    colors = editFieldColors(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { addTags(newTag) }) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("Add", color = BrandColors.AccentSoft)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    EditField(
                        "Creation date (yyyy-MM-dd, blank clears)",
                        creationDate,
                        { creationDate = it },
                    )
                }
                TextButton(onClick = { showDatePicker = true }) {
                    Text("Pick", color = BrandColors.AccentSoft)
                }
            }

            if (item.isLink) {
                EditField("Link URL", linkUrl, { linkUrl = it })
            }
            EditField("Source page URL", sourcePageUrl, { sourcePageUrl = it })
            EditField("Source image URL", sourceImageUrl, { sourceImageUrl = it })
            if (item.mediaKind == "image") {
                EditField("Pixvid URL", pixvidUrl, { pixvidUrl = it })
                EditField("ImgBB URL", imgbbUrl, { imgbbUrl = it })
            }

            error?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    if (newTag.isNotBlank()) addTags(newTag)
                    val edits = DetailEdits(
                        pageTitle = title,
                        description = description,
                        tags = normalizeEditTags(tags),
                        creationDate = creationDate,
                        sourcePageUrl = sourcePageUrl,
                        sourceImageUrl = sourceImageUrl,
                        linkUrl = if (item.isLink) linkUrl else null,
                        pixvidUrl = if (item.mediaKind == "image") pixvidUrl else null,
                        imgbbUrl = if (item.mediaKind == "image") imgbbUrl else null,
                    )
                    val problem = validateDetailEdits(edits)
                    if (problem != null) {
                        error = problem
                    } else {
                        onSave(edits)
                    }
                },
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Text("Save changes", style = MaterialTheme.typography.titleSmall)
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text("Cancel", color = BrandColors.Muted)
            }
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(item.id) {
            runCatching {
                java.time.LocalDate.parse(creationDate)
                    .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrNull()
        }
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialMillis,
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            // the picker speaks UTC midnight; the field
                            // is a local calendar date
                            creationDate = Instant.ofEpochMilli(millis)
                                .atZone(ZoneOffset.UTC).toLocalDate().toString()
                        }
                        showDatePicker = false
                    },
                ) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }
}

@Composable
private fun editFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = BrandColors.Accent,
    unfocusedBorderColor = Color.White.copy(alpha = 0.14f),
    focusedContainerColor = Color.White.copy(alpha = 0.04f),
    unfocusedContainerColor = Color.White.copy(alpha = 0.04f),
    focusedTextColor = BrandColors.OnBackground,
    unfocusedTextColor = BrandColors.OnBackground,
    cursorColor = BrandColors.AccentSoft,
    focusedLabelColor = BrandColors.AccentSoft,
    unfocusedLabelColor = BrandColors.Muted,
)

@Composable
private fun EditField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    singleLine: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 3,
        label = { Text(label) },
        colors = editFieldColors(),
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Transparent, RoundedCornerShape(14.dp))
            .border(0.dp, Color.Transparent, RoundedCornerShape(14.dp)),
    )
}
