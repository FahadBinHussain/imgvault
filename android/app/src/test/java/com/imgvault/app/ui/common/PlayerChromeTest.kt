package com.imgvault.app.ui.common

import org.junit.Assert.assertEquals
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
}
