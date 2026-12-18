package com.imgvault.app.data.vault

import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.TELEGRAM_VAULT_MAX_BYTES

/**
 * Vault management pure logic (parity #24/#25): passcode form rules
 * and the vault-blob host pre-flight. No crypto, no network — the
 * repository/runner own those; this file only decides what is
 * allowed and names why not, so the unit tests pin it.
 */

/** extension rule: at least 4 characters, no trim, no complexity */
const val VAULT_PASSCODE_MIN_LENGTH = 4

/** why a new passcode cannot be used, or null when it can */
fun validateNewVaultPasscode(passcode: String, confirm: String): String? = when {
    passcode.length < VAULT_PASSCODE_MIN_LENGTH ->
        "The vault password needs at least $VAULT_PASSCODE_MIN_LENGTH characters."
    passcode != confirm -> "The two passwords do not match."
    else -> null
}

/**
 * Why a passcode change cannot proceed, or null. The current
 * password is verified by the repository (hash compare) BEFORE this
 * runs — [currentVerified] false names the wrong-current failure
 * and nothing is changed.
 */
fun validateVaultPasscodeChange(
    currentVerified: Boolean,
    newPasscode: String,
    confirm: String,
): String? = when {
    !currentVerified -> "The current vault password is wrong — nothing was changed."
    else -> validateNewVaultPasscode(newPasscode, confirm)
}

/** IVG1 encrypted size for a plaintext of [plainBytes] (header + per-chunk iv/tag) */
fun vaultEncryptedSize(plainBytes: Long): Long {
    if (plainBytes < 0) return 0
    val chunk = 8L * 1024 * 1024
    val chunks = if (plainBytes == 0L) 1 else (plainBytes + chunk - 1) / chunk
    return 16 + plainBytes + chunks * (12 + 16)
}

/** one vault-blob host leg after pre-flight */
data class VaultLegPlan(
    val host: String,
    val label: String,
    val selected: Boolean,
    /** can this leg run at all (configured + fits the cap) */
    val eligible: Boolean,
    /** why not / cap note — always named, never a silent grey */
    val note: String,
)

/**
 * The picker rows: every catalog vault host, selected or not,
 * eligible or greyed with the reason (parity #25, the extension's
 * `assertVaultBlobHostSizes` as a pre-flight instead of a throw:
 * Telegram's Bot API read-back cap is 20 MB of ENCRYPTED blob;
 * uDrop/TeraBox publish no cap). [plainBytes] <= 0 means the size
 * is unknown yet (a link extraction) — the cap note still shows,
 * eligibility is then decided by configuration only and the runner
 * re-checks the real encrypted size before any byte goes out.
 */
fun vaultLegPlans(
    selected: List<String>,
    plainBytes: Long,
    configured: Set<String>,
): List<VaultLegPlan> {
    val encrypted = vaultEncryptedSize(plainBytes)
    return ProviderCatalog.VAULT_BLOB_HOST_SERVICES.map { service ->
        val cap = service.vaultMaxBytes
        val isConfigured = service.key in configured
        val overCap = cap != null && plainBytes > 0 && encrypted > cap
        val note = when {
            !isConfigured -> when (service.key) {
                "udrop" -> "Add the uDrop keys in Settings first"
                "telegram" -> "Add the Telegram bot token + channel in Settings first"
                else -> "Not configured in Settings"
            }
            overCap -> "Encrypted blob is ${formatVaultBytes(encrypted)} — over Telegram's " +
                "${formatVaultBytes(cap!!)} Bot API read-back cap"
            cap != null -> "Up to ${formatVaultBytes(cap)} encrypted (Bot API read-back cap)"
            else -> "No published size cap"
        }
        VaultLegPlan(
            host = service.key,
            label = service.label,
            selected = service.key in selected,
            eligible = isConfigured && !overCap,
            note = note,
        )
    }
}

/**
 * Why the picked set cannot run, or null. At least one host, and
 * every picked host eligible — a picked-but-ineligible host is a
 * loud refusal before anything uploads, never a silent drop.
 */
fun vaultLegSelectionError(plans: List<VaultLegPlan>): String? {
    val picked = plans.filter { it.selected }
    if (picked.isEmpty()) return "Pick at least one vault host."
    val bad = picked.firstOrNull { !it.eligible }
    if (bad != null) return "${bad.label} cannot take this blob: ${bad.note}."
    return null
}

/** toggle one host; the last selected host cannot be deselected (extension rule) */
fun toggleVaultHost(selected: List<String>, host: String): List<String> =
    if (host in selected) {
        if (selected.size <= 1) selected else selected - host
    } else {
        selected + host
    }

fun formatVaultBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 ->
        String.format(java.util.Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
    bytes >= 1024L * 1024 ->
        String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/** the Telegram cap, named for the runner's assert */
val VAULT_TELEGRAM_CAP_BYTES: Long = TELEGRAM_VAULT_MAX_BYTES
