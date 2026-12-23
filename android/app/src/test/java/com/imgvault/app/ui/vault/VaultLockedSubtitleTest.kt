package com.imgvault.app.ui.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The locked vault screen must reveal nothing about the contents —
 * not even how many items exist (his order Dec 23, after the lock
 * screen showed "192 items · encrypted on this device"). The count
 * lives in the unlocked header only.
 */
class VaultLockedSubtitleTest {

    @Test
    fun `locked subtitle is the generic line`() {
        assertEquals("Encrypted on this device", VAULT_LOCKED_SUBTITLE)
    }

    @Test
    fun `locked subtitle carries no count`() {
        assertFalse(VAULT_LOCKED_SUBTITLE.any { it.isDigit() })
        assertFalse(VAULT_LOCKED_SUBTITLE.contains("items", ignoreCase = true))
    }
}
