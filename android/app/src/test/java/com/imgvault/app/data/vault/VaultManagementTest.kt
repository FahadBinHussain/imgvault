package com.imgvault.app.data.vault

import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.vault.VaultKindFilter
import com.imgvault.app.ui.vault.filterVaultItems
import com.imgvault.app.ui.vault.toggleVaultSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** parity #24/#25/#26 pure logic */
class VaultManagementTest {

    @Test
    fun `new passcode needs 4 chars and a matching confirm`() {
        assertNotNull(validateNewVaultPasscode("abc", "abc"))
        assertNotNull(validateNewVaultPasscode("abcd", "abce"))
        assertNull(validateNewVaultPasscode("abcd", "abcd"))
        // full password: symbols/letters fine, no trim
        assertNull(validateNewVaultPasscode(" p@ss word! ", " p@ss word! "))
    }

    @Test
    fun `change with wrong current fails before anything`() {
        val error = validateVaultPasscodeChange(false, "newpass", "newpass")
        assertTrue(error!!.contains("current"))
        assertNull(validateVaultPasscodeChange(true, "newpass", "newpass"))
    }

    @Test
    fun `encrypted size counts header and chunk overhead`() {
        assertEquals(16L + 28, vaultEncryptedSize(0))
        assertEquals(16L + 100 + 28, vaultEncryptedSize(100))
        val eightMiB = 8L * 1024 * 1024
        assertEquals(16 + eightMiB + 28, vaultEncryptedSize(eightMiB))
        assertEquals(16 + eightMiB + 1 + 56, vaultEncryptedSize(eightMiB + 1))
    }

    @Test
    fun `telegram leg greys over the 20 MB encrypted cap with reason`() {
        val plans = vaultLegPlans(
            selected = listOf("terabox", "telegram"),
            plainBytes = 21L * 1024 * 1024,
            configured = setOf("terabox", "telegram", "udrop"),
        )
        val telegram = plans.first { it.host == "telegram" }
        assertEquals(false, telegram.eligible)
        assertTrue(telegram.note.contains("cap"))
        assertNotNull(vaultLegSelectionError(plans))
        // unpicking telegram clears the error
        val fixed = vaultLegPlans(
            listOf("terabox"), 21L * 1024 * 1024,
            setOf("terabox", "telegram", "udrop"),
        )
        assertNull(vaultLegSelectionError(fixed))
    }

    @Test
    fun `unconfigured udrop greys naming settings, empty pick refused`() {
        val plans = vaultLegPlans(
            selected = listOf("udrop"),
            plainBytes = 1000,
            configured = setOf("terabox"),
        )
        val udrop = plans.first { it.host == "udrop" }
        assertEquals(false, udrop.eligible)
        assertTrue(udrop.note.contains("Settings"))
        assertNotNull(vaultLegSelectionError(plans))
        assertNotNull(
            vaultLegSelectionError(
                vaultLegPlans(emptyList(), 1000, setOf("terabox")),
            ),
        )
    }

    @Test
    fun `last selected host cannot be deselected`() {
        assertEquals(listOf("terabox"), toggleVaultHost(listOf("terabox"), "terabox"))
        assertEquals(
            listOf("terabox"),
            toggleVaultHost(listOf("terabox", "udrop"), "udrop"),
        )
        assertEquals(
            listOf("terabox", "udrop"),
            toggleVaultHost(listOf("terabox"), "udrop"),
        )
    }

    private fun item(
        id: String,
        kind: String = "image",
        title: String = id,
        size: Long = 0,
        added: String = "",
        tags: List<String> = emptyList(),
        description: String = "",
        linkUrl: String = "",
    ) = VaultItem(
        id = id,
        fileName = title,
        mimeType = "",
        sizeBytes = size,
        hosts = emptyList(),
        raw = MediaItem(id = id),
        kind = kind,
        description = description,
        linkUrl = linkUrl,
        addedTimestamp = added,
        tags = tags,
        isVideo = kind == "video",
    )

    @Test
    fun `vault filter searches description and link, kinds include audio scene`() {
        val items = listOf(
            item("a", kind = "audio", description = "rain sounds"),
            item("b", kind = "scene"),
            item("c", kind = "link", linkUrl = "https://example.com/post"),
            item("d", kind = "image", tags = listOf("cat")),
        )
        assertEquals(
            listOf("a"),
            filterVaultItems(items, "rain", VaultKindFilter.ALL, null, "newest")
                .map { it.id },
        )
        assertEquals(
            listOf("c"),
            filterVaultItems(items, "example.com", VaultKindFilter.LINKS, null, "newest")
                .map { it.id },
        )
        assertEquals(
            listOf("b"),
            filterVaultItems(items, "", VaultKindFilter.SCENES, null, "newest")
                .map { it.id },
        )
        assertEquals(
            listOf("d"),
            filterVaultItems(items, "", VaultKindFilter.ALL, "CAT", "newest")
                .map { it.id },
        )
    }

    @Test
    fun `vault sort orders match gallery`() {
        val items = listOf(
            item("old", title = "banana", size = 30, added = "2026-01-01"),
            item("new", title = "apple", size = 10, added = "2026-02-01"),
            item("mid", title = "cherry", size = 20, added = "2026-01-15"),
        )
        fun ids(order: String) =
            filterVaultItems(items, "", VaultKindFilter.ALL, null, order).map { it.id }
        assertEquals(listOf("new", "mid", "old"), ids("newest"))
        assertEquals(listOf("old", "mid", "new"), ids("oldest"))
        assertEquals(listOf("new", "old", "mid"), ids("title-asc"))
        assertEquals(listOf("mid", "old", "new"), ids("title-desc"))
        assertEquals(listOf("old", "mid", "new"), ids("size-desc"))
        assertEquals(listOf("new", "mid", "old"), ids("size-asc"))
    }

    @Test
    fun `selection toggle adds and removes`() {
        assertEquals(setOf("a"), toggleVaultSelection(emptySet(), "a"))
        assertEquals(emptySet<String>(), toggleVaultSelection(setOf("a"), "a"))
    }
}
