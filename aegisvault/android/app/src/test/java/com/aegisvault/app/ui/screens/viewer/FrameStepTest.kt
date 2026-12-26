package com.aegisvault.app.ui.screens.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Frame-step durations must come from the track's real frame rate
 * (Format.frameRate), not a fixed 33 ms guess (master upgrade §2).
 */
class FrameStepTest {

    @Test
    fun knownRatesMapToNominalFrameDurations() {
        assertEquals(42L, frameStepMsForRate(23.976f))
        assertEquals(40L, frameStepMsForRate(25f))
        assertEquals(33L, frameStepMsForRate(30f))
        assertEquals(20L, frameStepMsForRate(50f))
        assertEquals(17L, frameStepMsForRate(60f))
        assertEquals(8L, frameStepMsForRate(120f))
    }

    @Test
    fun unknownRateFallsBackTo33ms() {
        assertEquals(33L, frameStepMsForRate(0f))
        assertEquals(33L, frameStepMsForRate(-1f))
    }

    @Test
    fun extremeRatesAreClamped() {
        assertEquals(200L, frameStepMsForRate(1f))
        assertEquals(4L, frameStepMsForRate(1000f))
    }
}
