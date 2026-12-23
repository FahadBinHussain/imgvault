package com.imgvault.app.ui.common

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.imgvault.app.R
import com.imgvault.app.ui.theme.BrandColors

/**
 * The shared page chrome from the approved mockups (1.0.62 gallery,
 * 1.0.66 settings, 1.0.67 the rest): the deep-purple gradient with
 * the violet header glow, the real-icon header tile, circle header
 * buttons, section labels and the white-5% grouped card. One copy —
 * vault, queue, detail, trash and collections all draw THIS, the
 * same rule the grid already follows.
 */

val StatusOk: Color get() = BrandColors.Success
val StatusBad: Color get() = BrandColors.Error
val StatusWarn: Color get() = BrandColors.Warning

@Composable
fun BrandPageBackground(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to BrandColors.HeaderGlow,
                    0.45f to BrandColors.Background,
                    1f to BrandColors.BackgroundDeep,
                ),
            )
            .brandHeaderGlow(),
    ) {
        content()
    }
}

/**
 * The mockup's violet glow behind the header, drawn over the FULL
 * page so it fades out on its own. The old shape was a 300dp box
 * with a 620px radial gradient: at the box's bottom edge the glow
 * still had alpha left, so it clipped to nothing in one step — the
 * visible horizontal seam mid-screen (his screenshot Dec 23).
 * Centered on the top edge, radius under half the height, alpha
 * reaches zero well before the bottom: no edge, no seam.
 */
fun Modifier.brandHeaderGlow(): Modifier = drawBehind {
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(BrandColors.Accent.copy(alpha = 0.34f), Color.Transparent),
            center = Offset(size.width / 2f, 0f),
            radius = size.width * 0.95f,
        ),
    )
}

/** the 42dp circle button in a page header (back, overflow, lock…) */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = modifier
            .size(42.dp)
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = description,
                tint = if (enabled) BrandColors.OnBackground else BrandColors.Faint,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * A tab page's header: the REAL icon tile (never a redrawn bolt,
 * 1.0.63) + title + subtitle, actions on the right.
 */
@Composable
fun TabPageHeader(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Image(
            painter = painterResource(R.drawable.imgvault_icon),
            contentDescription = null,
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(13.dp)),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = BrandColors.OnBackground,
                maxLines = 1,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions()
    }
}

/** a pushed page's header: back circle + title + subtitle, actions right */
@Composable
fun PushedPageHeader(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        CircleIconButton(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            description = "Back",
            onClick = onBack,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = BrandColors.OnBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.1.sp,
        color = BrandColors.Faint,
        modifier = modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp),
    )
}

/** the grouped card: 20dp radius, white-5% fill, hairline border */
@Composable
fun BrandCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.05f),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(20.dp)),
    ) {
        Column { content() }
    }
}

@Composable
fun CardDivider(startIndentDp: Int = 16) {
    HorizontalDivider(
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = Modifier.padding(start = startIndentDp.dp),
    )
}

/**
 * A host's brand tile — the host's real icon (fetched from its own
 * site, bundled in drawable-nodpi) filling the rounded square.
 * Greyed (desaturated + dimmed) when the host cannot take the item,
 * so the whole row reads disabled at a glance, not only its text.
 * Pixvid's mark is the stock Chevereto "ch" tile its site ships as
 * favicon/logo — his call (2026-12-21): keep what they themselves
 * use. A host with no bundled icon keeps the letter tile.
 */
@Composable
fun HostTile(
    hostKey: String,
    modifier: Modifier = Modifier,
    greyed: Boolean = false,
) {
    val key = hostKey.trim().lowercase()
    val iconRes = when (key) {
        "terabox" -> R.drawable.host_terabox
        "telegram" -> R.drawable.host_telegram
        "filemoon" -> R.drawable.host_filemoon
        "udrop" -> R.drawable.host_udrop
        "imgbb" -> R.drawable.host_imgbb
        "pixvid" -> R.drawable.host_pixvid
        else -> null
    }
    if (iconRes != null) {
        Image(
            painter = painterResource(iconRes),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            colorFilter = if (greyed) {
                ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
            } else {
                null
            },
            alpha = if (greyed) 0.45f else 1f,
            modifier = modifier
                .size(42.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(BrandColors.OnBackground.copy(alpha = 0.08f)),
        )
        return
    }
    val letter = hostKey.trim().take(1).uppercase()
    val color = BrandColors.SurfaceVariant
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = if (greyed) BrandColors.OnBackground.copy(alpha = 0.08f) else color,
        modifier = modifier.size(42.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = letter,
                style = MaterialTheme.typography.titleMedium,
                color = if (greyed) BrandColors.Faint else Color.White,
            )
        }
    }
}
