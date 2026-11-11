package com.iptvcinema.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTuningTest {
    private val mb = 1024L * 1024L

    @Test
    fun targetBufferBytes_isFifthOfHeap_onDefaultTvHeap() {
        // The Haier test TV without largeHeap: 192 MB heap growth limit.
        assertEquals((192 * mb / 5).toInt(), PlaybackTuning.targetBufferBytes(192 * mb))
    }

    @Test
    fun targetBufferBytes_isFifthOfHeap_onLargeTvHeap() {
        // The same TV with largeHeap: 512 MB.
        assertEquals((512 * mb / 5).toInt(), PlaybackTuning.targetBufferBytes(512 * mb))
    }

    @Test
    fun targetBufferBytes_neverDropsBelowFloor() {
        assertEquals(PlaybackTuning.MIN_TARGET_BUFFER_BYTES, PlaybackTuning.targetBufferBytes(32 * mb))
    }

    @Test
    fun targetBufferBytes_isCapped_onLargeHeaps() {
        assertEquals(PlaybackTuning.MAX_TARGET_BUFFER_BYTES, PlaybackTuning.targetBufferBytes(4096 * mb))
    }

    @Test
    fun forwardBuffer_loadsContinuously_likeYouTube() {
        // Equal min and max keeps the loader running instead of stopping and restarting.
        assertEquals(PlaybackTuning.MAX_BUFFER_MS, PlaybackTuning.MIN_BUFFER_MS)
        assertTrue(PlaybackTuning.MAX_BUFFER_MS >= 5 * 60_000)
    }

    @Test
    fun backBuffer_keepsRecentSecondsForInstantRewind() {
        assertTrue(PlaybackTuning.BACK_BUFFER_MS >= 30_000)
    }
}
