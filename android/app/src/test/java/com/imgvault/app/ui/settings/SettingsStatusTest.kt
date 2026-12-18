package com.imgvault.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Settings summary rows (1.0.66) must name only states the app
 * actually knows: a stored key is "Key set", never "Connected";
 * Filemoon has no disabled flag to show; cloud sync is manual, never
 * "On". These cases pin that honesty.
 */
class SettingsStatusTest {

    @Test
    fun `terabox logged in only with a stored session cookie`() {
        assertEquals("Logged in", teraboxStatus(hasCookie = true, hasJsToken = true).value)
        assertEquals(StatusTone.OK, teraboxStatus(hasCookie = true, hasJsToken = false).tone)
        assertEquals("Not logged in", teraboxStatus(hasCookie = false, hasJsToken = true).value)
        assertEquals(StatusTone.WARN, teraboxStatus(hasCookie = false, hasJsToken = true).tone)
        assertEquals("Not logged in", teraboxStatus(hasCookie = false, hasJsToken = false).value)
    }

    @Test
    fun `telegram needs token and channel to read ready`() {
        assertEquals("Ready", telegramStatus(hasBotToken = true, hasChannel = true).value)
        assertEquals("Incomplete", telegramStatus(hasBotToken = true, hasChannel = false).value)
        assertEquals("Incomplete", telegramStatus(hasBotToken = false, hasChannel = true).value)
        assertEquals("Not set", telegramStatus(hasBotToken = false, hasChannel = false).value)
    }

    @Test
    fun `a stored key reads key set, never connected`() {
        val set = apiKeyStatus("Video host", hasKey = true)
        assertEquals("Key set", set.value)
        assertEquals("Video host · API key set", set.subtitle)
        assertEquals("Not set", apiKeyStatus("Video host", hasKey = false).value)
    }

    @Test
    fun `udrop names the one-of-two half state`() {
        assertEquals("Ready", udropStatus(hasKey1 = true, hasKey2 = true).value)
        assertEquals("1 of 2 API keys set", udropStatus(hasKey1 = true, hasKey2 = false).subtitle)
        assertEquals("Incomplete", udropStatus(hasKey1 = false, hasKey2 = true).value)
        assertEquals("Not set", udropStatus(hasKey1 = false, hasKey2 = false).value)
    }

    @Test
    fun `neon without a connection string is the loud one`() {
        assertEquals(StatusTone.BAD, neonStatus(hasConnectionString = false).tone)
        assertEquals("Ready", neonStatus(hasConnectionString = true).value)
    }

    @Test
    fun `cookie sync shows the real count and age, stale warns`() {
        val now = 1_000_000_000_000L
        val fresh = cookieSyncStatus(
            CookieSyncSummary(hasKey = true, pushedAtMs = now - 2 * 3_600_000L, cookieCount = 16),
            now,
        )
        assertEquals("Key set · 16 cookies", fresh.subtitle)
        assertEquals("2h ago", fresh.value)
        assertEquals(StatusTone.OK, fresh.tone)

        val stale = cookieSyncStatus(
            CookieSyncSummary(
                hasKey = true,
                pushedAtMs = now - 3 * 86_400_000L,
                cookieCount = 4,
                stale = true,
            ),
            now,
        )
        assertEquals("Key set · 4 cookies · stale", stale.subtitle)
        assertEquals(StatusTone.WARN, stale.tone)
    }

    @Test
    fun `cookie sync no key, no push and read failure are distinct`() {
        val now = 1_000_000_000_000L
        assertEquals("Checking", cookieSyncStatus(null, now).value)
        assertEquals("Not set", cookieSyncStatus(CookieSyncSummary(hasKey = false), now).value)
        assertEquals("No sync yet", cookieSyncStatus(CookieSyncSummary(hasKey = true), now).value)
        val failed = cookieSyncStatus(
            CookieSyncSummary(hasKey = true, readFailed = true),
            now,
        )
        assertEquals("Check failed", failed.value)
        assertEquals(StatusTone.BAD, failed.tone)
    }

    @Test
    fun `cloud sync value is its last run, never on`() {
        val now = 1_000_000_000_000L
        assertEquals("Never synced", cloudSyncStatus(null, now).value)
        assertEquals("Never synced", cloudSyncStatus(0L, now).value)
        assertEquals("5m ago", cloudSyncStatus(now - 5 * 60_000L, now).value)
    }

    @Test
    fun `relative age boundaries`() {
        val now = 1_000_000_000_000L
        assertEquals("just now", relativeAgeLabel(now, now))
        assertEquals("just now", relativeAgeLabel(now, now + 60_000L))
        assertEquals("1m ago", relativeAgeLabel(now, now - 60_000L))
        assertEquals("59m ago", relativeAgeLabel(now, now - 59 * 60_000L))
        assertEquals("1h ago", relativeAgeLabel(now, now - 3_600_000L))
        assertEquals("23h ago", relativeAgeLabel(now, now - 23 * 3_600_000L))
        assertEquals("1d ago", relativeAgeLabel(now, now - 86_400_000L))
    }
}
