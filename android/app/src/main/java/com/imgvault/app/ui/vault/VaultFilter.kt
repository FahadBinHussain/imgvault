package com.imgvault.app.ui.vault

import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.VaultItem

/**
 * Vault grid filtering/sorting (parity #26) — the gallery's rules
 * over decrypted vault items: search title/file/description/tags/
 * link, exact-tag scope, kind chips incl. Audio/Scene, and the
 * gallery's 7 sort orders. Pure, so tests pin it.
 */
/**
 * The locked screen's subtitle — generic on purpose. The item
 * count must never show before unlock (his order Dec 23: the
 * count itself is a security leak); it lives in the unlocked
 * header only.
 */
const val VAULT_LOCKED_SUBTITLE = "Encrypted on this device"

enum class VaultKindFilter(val label: String) {
    ALL("All"),
    VIDEOS("Videos"),
    IMAGES("Images"),
    AUDIO("Audio"),
    LINKS("Links"),
    SCENES("3D"),
}

fun VaultItem.matchesVaultKind(filter: VaultKindFilter): Boolean = when (filter) {
    VaultKindFilter.ALL -> true
    VaultKindFilter.VIDEOS -> isVideo || kind == "video"
    VaultKindFilter.IMAGES -> kind == "image"
    VaultKindFilter.AUDIO -> isAudio
    VaultKindFilter.LINKS -> isLink
    VaultKindFilter.SCENES -> isScene
}

fun VaultItem.matchesVaultQuery(query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    return title.contains(q, ignoreCase = true) ||
        fileName.contains(q, ignoreCase = true) ||
        pageTitle.contains(q, ignoreCase = true) ||
        description.contains(q, ignoreCase = true) ||
        linkUrl.contains(q, ignoreCase = true) ||
        tags.any { it.contains(q, ignoreCase = true) }
}

fun filterVaultItems(
    items: List<VaultItem>,
    query: String,
    kind: VaultKindFilter,
    tag: String?,
    sortOrder: String,
): List<VaultItem> {
    val scoped = if (tag.isNullOrBlank()) {
        items
    } else {
        items.filter { item -> item.tags.any { it.trim().equals(tag, ignoreCase = true) } }
    }
    val searched = scoped.filter { it.matchesVaultQuery(query) }
    val kinded = searched.filter { it.matchesVaultKind(kind) }
    return sortVaultItems(kinded, sortOrder)
}

fun sortVaultItems(list: List<VaultItem>, sortOrder: String): List<VaultItem> {
    val kindOrder = mapOf("image" to 0, "video" to 1, "audio" to 2, "link" to 3, "scene" to 4)
    val indexed = list.withIndex()
    val comparator = Comparator<IndexedValue<VaultItem>> { a, b ->
        val result = when (sortOrder) {
            AppSettings.SORT_OLDEST -> a.value.addedTimestamp.compareTo(b.value.addedTimestamp)
            AppSettings.SORT_TITLE_ASC, AppSettings.SORT_TITLE ->
                a.value.title.lowercase().compareTo(b.value.title.lowercase())
            AppSettings.SORT_TITLE_DESC ->
                b.value.title.lowercase().compareTo(a.value.title.lowercase())
            AppSettings.SORT_SIZE_DESC -> b.value.sizeBytes.compareTo(a.value.sizeBytes)
            AppSettings.SORT_SIZE_ASC -> a.value.sizeBytes.compareTo(b.value.sizeBytes)
            AppSettings.SORT_KIND ->
                (kindOrder[a.value.kind] ?: 99).compareTo(kindOrder[b.value.kind] ?: 99)
            else -> b.value.addedTimestamp.compareTo(a.value.addedTimestamp)
        }
        if (result != 0) result else a.index.compareTo(b.index)
    }
    return indexed.sortedWith(comparator).map { it.value }
}

/** toggle one id in a selection set (parity #26 select mode) */
fun toggleVaultSelection(selected: Set<String>, id: String): Set<String> =
    if (id in selected) selected - id else selected + id
