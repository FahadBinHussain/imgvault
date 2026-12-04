package com.imgvault.app.core.security

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the SecureStore key names for the host API keys. The names must
 * match the extension's settings keys exactly (`apiKeyFields` in
 * `packages/shared/providerCatalog.js`: pixvidApiKey, imgbbApiKey,
 * filemoonApiKey, udropKey1, udropKey2) — a drift here silently
 * orphans the stored key. The values themselves live only in the
 * Keystore-backed store and are never asserted here.
 */
class SettingsKeysTest {

    @Test
    fun `imgbb key name matches the extension`() {
        assertEquals("imgbbApiKey", SecureStore.KEY_IMGBB_API_KEY)
    }

    @Test
    fun `pixvid key name matches the extension`() {
        assertEquals("pixvidApiKey", SecureStore.KEY_PIXVID_API_KEY)
    }

    @Test
    fun `filemoon key name matches the extension`() {
        assertEquals("filemoonApiKey", SecureStore.KEY_FILEMOON_API_KEY)
    }

    @Test
    fun `udrop key1 name matches the extension`() {
        assertEquals("udropKey1", SecureStore.KEY_UDROP_KEY1)
    }

    @Test
    fun `udrop key2 name matches the extension`() {
        assertEquals("udropKey2", SecureStore.KEY_UDROP_KEY2)
    }
}
