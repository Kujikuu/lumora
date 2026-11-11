package com.iptvcinema.tv.core.design.components

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerScrubLogicTest {

    @Test
    fun bufferedFraction_isShareOfDuration() {
        assertEquals(0.25f, PlayerScrubLogic.bufferedFraction(bufferedMs = 25_000L, durationMs = 100_000L), 0.0001f)
    }

    @Test
    fun bufferedFraction_isClampedToFullTrack() {
        assertEquals(1f, PlayerScrubLogic.bufferedFraction(bufferedMs = 150_000L, durationMs = 100_000L), 0.0001f)
    }

    @Test
    fun bufferedFraction_isZeroWithoutDuration() {
        assertEquals(0f, PlayerScrubLogic.bufferedFraction(bufferedMs = 25_000L, durationMs = 0L), 0.0001f)
    }

    @Test
    fun bufferedFraction_isZeroForNegativeBuffer() {
        assertEquals(0f, PlayerScrubLogic.bufferedFraction(bufferedMs = -1L, durationMs = 100_000L), 0.0001f)
    }
}
