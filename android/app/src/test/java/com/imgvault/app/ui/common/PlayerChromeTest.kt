package com.imgvault.app.ui.common

import org.junit.Assert.assertEquals
import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerChromeTest {
    @Test
    fun `time formats like the mockup readout`() {
        assertEquals("00:00", formatPlayerTime(0L))
        assertEquals("00:26", formatPlayerTime(26_000L))
        assertEquals("01:32", formatPlayerTime(92_000L))
        assertEquals("1:02:03", formatPlayerTime(3_723_000L))
        assertEquals("00:00", formatPlayerTime(-5_000L))
    }

    @Test
    fun `skip clamps into the video`() {
        assertEquals(0L, seekTargetMs(3_000L, -5_000L, 92_000L))
        assertEquals(92_000L, seekTargetMs(90_000L, 15_000L, 92_000L))
        assertEquals(41_000L, seekTargetMs(26_000L, 15_000L, 92_000L))
        assertEquals(0L, seekTargetMs(3_000L, -5_000L, 0L))
    }

    @Test
    fun `seek fraction round trips and clamps`() {
        assertEquals(0.5f, seekFraction(46_000L, 92_000L), 0.001f)
        assertEquals(0f, seekFraction(46_000L, 0L), 0.001f)
        assertEquals(1f, seekFraction(200_000L, 92_000L), 0.001f)
        assertEquals(46_000L, fractionToMs(0.5f, 92_000L))
        assertEquals(92_000L, fractionToMs(2f, 92_000L))
        assertEquals(0L, fractionToMs(-1f, 92_000L))
    }

    @Test
    fun `buffering with playing intent offers pause, not play`() {
        // network stall: isPlaying is false, intent still playing.
        // The icon must offer PAUSE so he can stop the autoplay
        // before data returns (user correction 2027-01-01).
        val control = centerControl(
            playWhenReady = true,
            playbackState = Player.STATE_BUFFERING,
        )
        assertTrue(control.showPauseIcon)
        assertTrue(control.buffering)
        assertEquals("Buffering, tap to pause", control.contentDescription)
    }

    @Test
    fun `paused during buffering shows play and stays paused`() {
        val control = centerControl(
            playWhenReady = false,
            playbackState = Player.STATE_BUFFERING,
        )
        assertFalse(control.showPauseIcon)
        assertTrue(control.buffering)
        assertEquals(
            "Buffering, paused, tap to play",
            control.contentDescription,
        )
    }

    @Test
    fun `ready and ended follow intent`() {
        assertTrue(
            centerControl(true, Player.STATE_READY).showPauseIcon,
        )
        assertFalse(
            centerControl(false, Player.STATE_READY).showPauseIcon,
        )
        assertFalse(
            centerControl(true, Player.STATE_ENDED).showPauseIcon,
        )
        assertFalse(
            centerControl(true, Player.STATE_READY).buffering,
        )
    }
}
