package com.iptvcinema.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveCushionPolicyTest {
    private val minute = 60_000L

    @Test
    fun `new provider starts fast at three seconds`() {
        assertEquals(3_000L, LiveCushionPolicy().cushionMs("a", nowMs = 0))
    }

    @Test
    fun `each stall moves one step up and stops at thirty seconds`() {
        val policy = LiveCushionPolicy()
        assertEquals(10_000L, policy.onStall("a", nowMs = 1_000))
        assertEquals(20_000L, policy.onStall("a", nowMs = 2_000))
        assertEquals(30_000L, policy.onStall("a", nowMs = 3_000))
        assertEquals(30_000L, policy.onStall("a", nowMs = 4_000))
        assertEquals(30_000L, policy.cushionMs("a", nowMs = 5_000))
    }

    @Test
    fun `providers are tracked apart`() {
        val policy = LiveCushionPolicy()
        policy.onStall("slow", nowMs = 0)
        assertEquals(10_000L, policy.cushionMs("slow", nowMs = 1))
        assertEquals(3_000L, policy.cushionMs("fast", nowMs = 1))
    }

    @Test
    fun `quiet play steps back down one level per period`() {
        val policy = LiveCushionPolicy()
        policy.onStall("a", nowMs = 0)
        policy.onStall("a", nowMs = 0)
        assertEquals(20_000L, policy.cushionMs("a", nowMs = 9 * minute))
        assertEquals(10_000L, policy.cushionMs("a", nowMs = 10 * minute))
        assertEquals(3_000L, policy.cushionMs("a", nowMs = 25 * minute))
    }

    @Test
    fun `a stall after stepping down climbs from the current level`() {
        val policy = LiveCushionPolicy()
        policy.onStall("a", nowMs = 0)
        policy.onStall("a", nowMs = 0)
        assertEquals(20_000L, policy.onStall("a", nowMs = 11 * minute))
    }

    @Test
    fun `rebuffer waits for the whole cushion but at least five seconds`() {
        assertEquals(20_000L, LiveCushionPolicy.rebufferMs(20_000))
        assertEquals(5_000L, LiveCushionPolicy.rebufferMs(3_000))
    }
}
