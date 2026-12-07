package com.iptvcinema.tv.core.player

import androidx.media3.common.C
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStartRuleTest {
    private val cap = 32L * 1024 * 1024

    private fun start(
        bufferedMs: Long,
        rebuffering: Boolean = false,
        cushionMs: Long = 10_000,
        targetLiveOffsetMs: Long? = null,
        allocatedBytes: Long = 0,
    ) = LiveStartRule.shouldStart(
        bufferedDurationUs = bufferedMs * 1_000,
        rebuffering = rebuffering,
        cushionMs = cushionMs,
        targetLiveOffsetUs = targetLiveOffsetMs?.times(1_000) ?: C.TIME_UNSET,
        allocatedBytes = allocatedBytes,
        targetBufferBytes = cap,
    )

    @Test
    fun `first start waits for the whole cushion`() {
        assertFalse(start(bufferedMs = 9_000))
        assertTrue(start(bufferedMs = 10_000))
    }

    @Test
    fun `rebuffer waits for the whole raised cushion`() {
        assertFalse(start(bufferedMs = 19_000, rebuffering = true, cushionMs = 20_000))
        assertTrue(start(bufferedMs = 20_000, rebuffering = true, cushionMs = 20_000))
    }

    @Test
    fun `fast first start needs only the small cushion`() {
        assertTrue(start(bufferedMs = 3_000, cushionMs = 3_000))
    }

    @Test
    fun `HLS wait stays under the live offset so it can always be reached`() {
        assertTrue(start(bufferedMs = 18_000, cushionMs = 30_000, targetLiveOffsetMs = 20_000))
    }

    @Test
    fun `byte cap starts playback even before the cushion`() {
        assertTrue(start(bufferedMs = 1_000, cushionMs = 30_000, allocatedBytes = cap * 95 / 100))
        assertFalse(start(bufferedMs = 1_000, cushionMs = 30_000, allocatedBytes = cap / 2))
    }
}
