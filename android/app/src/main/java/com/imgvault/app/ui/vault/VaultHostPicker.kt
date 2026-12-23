package com.imgvault.app.ui.vault

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.vault.VaultLegPlan
import com.imgvault.app.data.vault.toggleVaultHost
import com.imgvault.app.data.vault.vaultLegPlans
import com.imgvault.app.data.vault.vaultLegSelectionError
import com.imgvault.app.ui.theme.BrandColors

/** which vault hosts are configured right now (real settings state) */
fun configuredVaultHosts(): Set<String> {
    val settings = ServiceLocator.settings
    val configured = mutableSetOf("terabox")
    if (!settings.udropKey1.isNullOrBlank() && !settings.udropKey2.isNullOrBlank()) {
        configured += "udrop"
    }
    if (!settings.telegramBotToken.isNullOrBlank() &&
        !settings.telegramChannel.isNullOrBlank()
    ) {
        configured += "telegram"
    }
    return configured
}

/** default picker selection: TeraBox, plus Telegram when it can take it */
fun defaultVaultHosts(plainBytes: Long): List<String> {
    val configured = configuredVaultHosts()
    val plans = vaultLegPlans(listOf("terabox", "telegram"), plainBytes, configured)
    val telegram = plans.firstOrNull { it.host == "telegram" }
    return if (telegram?.eligible == true) listOf("terabox", "telegram")
    else listOf("terabox")
}

/**
 * Vault blob host picker (parity #25): every catalog vault host,
 * multi-select, ineligible hosts greyed with the reason (missing
 * keys, Telegram 20 MB cap on the encrypted size), last selected
 * cannot be deselected. Returns the selection error or null.
 */
@Composable
fun VaultHostPicker(
    selected: List<String>,
    plainBytes: Long,
    onSelectedChange: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val plans = vaultLegPlans(selected, plainBytes, configuredVaultHosts())
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Vault blob hosts — pick one or more",
            style = MaterialTheme.typography.titleSmall,
            color = BrandColors.OnBackground,
        )
        plans.forEach { plan ->
            VaultHostRow(
                plan = plan,
                onToggle = {
                    if (plan.eligible || plan.selected) {
                        onSelectedChange(toggleVaultHost(selected, plan.host))
                    }
                },
            )
        }
        vaultLegSelectionError(plans)?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun VaultHostRow(plan: VaultLegPlan, onToggle: () -> Unit) {
    val alpha = if (plan.eligible) 1f else 0.45f
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.05f),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (plan.selected) BrandColors.Accent
                else BrandColors.OnBackground.copy(alpha = 0.09f),
                RoundedCornerShape(16.dp),
            )
            .clickable(enabled = plan.eligible || plan.selected, onClick = onToggle),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Checkbox(
                checked = plan.selected,
                onCheckedChange = { onToggle() },
                enabled = plan.eligible || plan.selected,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    plan.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground.copy(alpha = alpha),
                )
                Text(
                    plan.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted.copy(alpha = alpha),
                )
            }
        }
    }
}
