package com.iptvcinema.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTuningTest {
    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    @Test
    fun `small TVs get the low RAM buffer cap`() {
        // The RealtekATV: 1.5 GB of RAM shared with the TV services.
        assertEquals(32 * mb, PlaybackTuning.targetBufferBytes(1536 * mb, isLowRamDevice = false).toLong())
        assertEquals(32 * mb, PlaybackTuning.targetBufferBytes(2 * gb, isLowRamDevice = false).toLong())
    }

    @Test
    fun `low RAM flag wins over total RAM`() {
        assertEquals(
            PlaybackTuning.LOW_RAM_TARGET_BUFFER_BYTES,
            PlaybackTuning.targetBufferBytes(4 * gb, isLowRamDevice = true),
        )
    }

    @Test
    fun `bigger devices get the larger cap and never more`() {
        assertEquals(PlaybackTuning.MAX_TARGET_BUFFER_BYTES, PlaybackTuning.targetBufferBytes(4 * gb, isLowRamDevice = false))
        assertEquals(PlaybackTuning.MAX_TARGET_BUFFER_BYTES, PlaybackTuning.targetBufferBytes(64 * gb, isLowRamDevice = false))
        assertTrue(PlaybackTuning.MAX_TARGET_BUFFER_BYTES <= 64 * mb)
    }

    @Test
    fun `VOD loads in bursts between min and max`() {
        assertTrue(PlaybackTuning.MIN_BUFFER_MS < PlaybackTuning.MAX_BUFFER_MS)
        assertTrue(PlaybackTuning.MAX_BUFFER_MS <= 120_000)
    }

    @Test
    fun `back buffer still covers a ten second rewind`() {
        assertTrue(PlaybackTuning.BACK_BUFFER_MS >= 10_000)
    }

    @Test
    fun `low RAM cap holds the largest cushion at a normal live bitrate`() {
        val bytesPerSecondAt8Mbps = 8_000_000L / 8
        val largestCushionSeconds = PlaybackTuning.LIVE_CUSHION_STEPS_MS.last() / 1000
        assertTrue(PlaybackTuning.LOW_RAM_TARGET_BUFFER_BYTES >= bytesPerSecondAt8Mbps * largestCushionSeconds)
    }
}
