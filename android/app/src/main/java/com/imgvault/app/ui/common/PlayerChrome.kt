package com.imgvault.app.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.delay

/**
 * The video transport from the approved mockup (1.0.102): ONE
 * chrome state drives the top bar, edge arrows, transport,
 * counter, seekbar and action bar together. PlayerView's built-in
 * controller is a second, separate layer with its own tap and
 * timer — that split is what left one layer up when the other hid,
 * and its centre row overlapped the prev/next arrows while its
 * time readout sat on the action bar. So the built-in controller
 * is off everywhere and this is the only transport, shared by the
 * gallery and vault detail screens.
 */
class PlayerChromeState {
    var player by mutableStateOf<Player?>(null)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var isPlaying by mutableStateOf(false)
        private set

    fun bind(player: Player) {
        this.player = player
    }

    fun unbind(player: Player) {
        if (this.player === player) {
            this.player = null
            positionMs = 0L
            durationMs = 0L
            isPlaying = false
        }
    }

    internal fun poll() {
        val current = player ?: return
        positionMs = current.currentPosition.coerceAtLeast(0L)
        val duration = current.duration
        durationMs = if (duration == C.TIME_UNSET || duration < 0L) 0L else duration
        isPlaying = current.isPlaying
    }

    fun togglePlay() {
        val current = player ?: return
        if (current.isPlaying) current.pause() else current.play()
        poll()
    }

    fun skipBy(deltaMs: Long) {
        val current = player ?: return
        current.seekTo(
            seekTargetMs(current.currentPosition, deltaMs, durationMs),
        )
        poll()
    }

    fun seekToFraction(fraction: Float) {
        val current = player ?: return
        if (durationMs <= 0L) return
        current.seekTo(fractionToMs(fraction, durationMs))
        poll()
    }
}

@Composable
fun rememberPlayerChromeState(key: Any?): PlayerChromeState {
    val state = remember(key) { PlayerChromeState() }
    val player = state.player
    LaunchedEffect(player) {
        while (player != null) {
            state.poll()
            delay(250L)
        }
    }
    return state
}

/** "00:26" under an hour, "1:02:03" over it; never negative. */
fun formatPlayerTime(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

/** skip target clamped into [0, duration]; unknown duration only floors at 0 */
fun seekTargetMs(currentMs: Long, deltaMs: Long, durationMs: Long): Long {
    val target = currentMs + deltaMs
    return if (durationMs > 0L) target.coerceIn(0L, durationMs) else target.coerceAtLeast(0L)
}

fun seekFraction(positionMs: Long, durationMs: Long): Float =
    if (durationMs <= 0L) 0f
    else (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

fun fractionToMs(fraction: Float, durationMs: Long): Long =
    (fraction.coerceIn(0f, 1f) * durationMs.toFloat()).toLong()
        .coerceIn(0L, durationMs.coerceAtLeast(0L))

/**
 * Centre transport ONLY: skip back 5, play/pause, skip 15, clear
 * gaps. Prev/next item arrows live at the screen edges in the
 * detail screens, never in this row.
 */
@Composable
fun PlayerTransport(
    state: PlayerChromeState,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && state.player != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            SkipButton(seconds = 5, forward = false) { state.skipBy(-5_000L) }
            Surface(
                shape = CircleShape,
                color = Color.White,
                contentColor = Color(0xFF1A0B2E),
                modifier = Modifier
                    .size(76.dp)
                    .clickable { state.togglePlay() },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (state.isPlaying) {
                            Icons.Filled.Pause
                        } else {
                            Icons.Filled.PlayArrow
                        },
                        contentDescription = if (state.isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
            SkipButton(seconds = 15, forward = true) { state.skipBy(15_000L) }
        }
    }
}

@Composable
private fun SkipButton(seconds: Int, forward: Boolean, onClick: () -> Unit) {
    Surface(
        shape = CircleShape,
        color = Color(0xFF0C0518).copy(alpha = 0.62f),
        contentColor = Color.White,
        modifier = Modifier
            .size(56.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Replay,
                contentDescription = if (forward) {
                    "Forward $seconds seconds"
                } else {
                    "Back $seconds seconds"
                },
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { if (forward) scaleX = -1f },
            )
            Text(
                text = seconds.toString(),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * Seekbar on its own row: current time left of the bar, duration
 * right of it. Sits in the detail screens' bottom column between
 * the counter pill and the action bar, so the times can never
 * land on top of an action label again.
 */
@Composable
fun PlayerSeekRow(state: PlayerChromeState, modifier: Modifier = Modifier) {
    if (state.player == null) return
    var scrubFraction by remember(state.player) { mutableStateOf<Float?>(null) }
    val fraction = scrubFraction ?: seekFraction(state.positionMs, state.durationMs)
    val shownMs = scrubFraction?.let { fractionToMs(it, state.durationMs) }
        ?: state.positionMs
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF0C0518).copy(alpha = 0.82f))
            .padding(horizontal = 16.dp, vertical = 2.dp),
    ) {
        Text(
            text = formatPlayerTime(shownMs),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
        )
        Slider(
            value = fraction,
            onValueChange = { scrubFraction = it },
            onValueChangeFinished = {
                scrubFraction?.let { state.seekToFraction(it) }
                scrubFraction = null
            },
            enabled = state.durationMs > 0L,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = BrandColors.Accent,
                inactiveTrackColor = Color.White.copy(alpha = 0.35f),
            ),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatPlayerTime(state.durationMs),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.75f),
        )
    }
}
