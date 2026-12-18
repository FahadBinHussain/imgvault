package com.imgvault.app.ui.settings

/**
 * The summary-row statuses on the redesigned Settings screen (1.0.66).
 *
 * Pure mapping from REAL stored state to the row's subtitle + status
 * value — nothing here invents a state the app does not know:
 *
 * - a stored API key reads "Key set", never "Connected" (no live check
 *   ran, so claiming a connection would be a lie);
 * - Filemoon has no disabled flag anywhere in app state, so it reads
 *   like every other key host — the mockup's red "Disabled" had no
 *   backing and is not shown;
 * - settings cloud sync is manual-only (there is no on/off toggle), so
 *   its value is when it last ran, never "On";
 * - TeraBox shows the stored session, not an account email (the app
 *   stores a cookie, not which account it belongs to).
 */
enum class StatusTone { OK, WARN, BAD, NEUTRAL }

data class RowStatus(
    val subtitle: String,
    val value: String,
    val tone: StatusTone,
)

fun teraboxStatus(hasCookie: Boolean, hasJsToken: Boolean): RowStatus = when {
    hasCookie && hasJsToken ->
        RowStatus("Session cookie + jsToken stored", "Logged in", StatusTone.OK)
    hasCookie ->
        RowStatus("Session cookie stored", "Logged in", StatusTone.OK)
    hasJsToken ->
        RowStatus("jsToken only — no session cookie", "Not logged in", StatusTone.WARN)
    else ->
        RowStatus("No session yet", "Not logged in", StatusTone.NEUTRAL)
}

fun telegramStatus(hasBotToken: Boolean, hasChannel: Boolean): RowStatus = when {
    hasBotToken && hasChannel ->
        RowStatus("Bot token set · channel set", "Ready", StatusTone.OK)
    hasBotToken ->
        RowStatus("Bot token set · no channel", "Incomplete", StatusTone.WARN)
    hasChannel ->
        RowStatus("Channel set · no bot token", "Incomplete", StatusTone.WARN)
    else ->
        RowStatus("No bot token or channel", "Not set", StatusTone.NEUTRAL)
}

/** one stored API key — [kind] names what the host is for, e.g. "Video host". */
fun apiKeyStatus(kind: String, hasKey: Boolean): RowStatus =
    if (hasKey) {
        RowStatus("$kind · API key set", "Key set", StatusTone.OK)
    } else {
        RowStatus("$kind · no API key", "Not set", StatusTone.NEUTRAL)
    }

/** uDrop takes two keys; one of two is a real, nameable half-state. */
fun udropStatus(hasKey1: Boolean, hasKey2: Boolean): RowStatus = when {
    hasKey1 && hasKey2 ->
        RowStatus("2 API keys set", "Ready", StatusTone.OK)
    hasKey1 || hasKey2 ->
        RowStatus("1 of 2 API keys set", "Incomplete", StatusTone.WARN)
    else ->
        RowStatus("No API key", "Not set", StatusTone.NEUTRAL)
}

fun neonStatus(hasConnectionString: Boolean): RowStatus =
    if (hasConnectionString) {
        RowStatus("Connection string set", "Ready", StatusTone.OK)
    } else {
        RowStatus("No connection string", "Not set", StatusTone.BAD)
    }

/**
 * What the cookie-sync mailbox read found. [pushedAtMs] / [cookieCount]
 * are null until a sync has actually been pushed and read back.
 */
data class CookieSyncSummary(
    val hasKey: Boolean,
    val pushedAtMs: Long? = null,
    val cookieCount: Int? = null,
    val stale: Boolean = false,
    val readFailed: Boolean = false,
)

fun cookieSyncStatus(summary: CookieSyncSummary?, nowMs: Long): RowStatus = when {
    summary == null ->
        RowStatus("Reading the sync mailbox…", "Checking", StatusTone.NEUTRAL)
    !summary.hasKey ->
        RowStatus("No sync key set", "Not set", StatusTone.NEUTRAL)
    summary.readFailed ->
        RowStatus("Key set · mailbox could not be read", "Check failed", StatusTone.BAD)
    summary.pushedAtMs == null ->
        RowStatus("Key set · nothing pushed yet", "No sync yet", StatusTone.WARN)
    else -> RowStatus(
        subtitle = "Key set · ${summary.cookieCount ?: 0} cookies" +
            if (summary.stale) " · stale" else "",
        value = relativeAgeLabel(nowMs, summary.pushedAtMs),
        tone = if (summary.stale) StatusTone.WARN else StatusTone.OK,
    )
}

/** cloud sync runs only when tapped — the value is its last run, not a switch. */
fun cloudSyncStatus(lastSyncAtMs: Long?, nowMs: Long): RowStatus =
    if (lastSyncAtMs == null || lastSyncAtMs <= 0L) {
        RowStatus("Manual · this device + extension", "Never synced", StatusTone.NEUTRAL)
    } else {
        RowStatus(
            "Manual · this device + extension",
            relativeAgeLabel(nowMs, lastSyncAtMs),
            StatusTone.OK,
        )
    }

/** "just now" / "5m ago" / "2h ago" / "3d ago" — a future stamp reads "just now". */
fun relativeAgeLabel(nowMs: Long, thenMs: Long): String {
    val ageMs = nowMs - thenMs
    return when {
        ageMs < 60_000L -> "just now"
        ageMs < 3_600_000L -> "${ageMs / 60_000L}m ago"
        ageMs < 86_400_000L -> "${ageMs / 3_600_000L}h ago"
        else -> "${ageMs / 86_400_000L}d ago"
    }
}
