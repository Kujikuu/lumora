package com.iptvcinema.tv.core.player

/**
 * Decides how far behind the broadcast a live channel plays, like YouTube live does.
 *
 * A live stream only arrives as fast as it is broadcast, so the only way to ride out network
 * drops is to run a few seconds behind and keep that gap. Each provider starts at the
 * smallest step, for fast zapping. A stall moves it up one step (a slow or unstable network), and a long run
 * without stalls moves it back down. Pure, with the clock passed in, so it can be unit tested.
 */
class LiveCushionPolicy(
    private val stepsMs: List<Long> = PlaybackTuning.LIVE_CUSHION_STEPS_MS,
    private val stepDownAfterMs: Long = PlaybackTuning.LIVE_CUSHION_STEP_DOWN_AFTER_MS,
) {
    private data class ProviderState(val step: Int, val sinceMs: Long)

    init {
        require(stepsMs.isNotEmpty()) { "At least one cushion step is needed" }
    }

    // Replaced, never mutated in place. Only touched from the main thread.
    private var providers: Map<String, ProviderState> = emptyMap()

    /** The cushion to use when starting a live stream from [providerKey]. */
    fun cushionMs(providerKey: String, nowMs: Long): Long = stepsMs[currentStep(providerKey, nowMs)]

    /** Records a stall and returns the bigger cushion the provider now gets. */
    fun onStall(providerKey: String, nowMs: Long): Long {
        val next = (currentStep(providerKey, nowMs) + 1).coerceAtMost(stepsMs.lastIndex)
        providers = providers + (providerKey to ProviderState(next, nowMs))
        return stepsMs[next]
    }

    // Steps down one level for every full quiet period since the last change.
    private fun currentStep(providerKey: String, nowMs: Long): Int {
        val state = providers[providerKey] ?: return 0
        val quietPeriods = ((nowMs - state.sinceMs) / stepDownAfterMs).coerceAtLeast(0L)
        return (state.step - quietPeriods).coerceAtLeast(0L).toInt()
    }

    companion object {
        /**
         * Resuming after a mid-stream stall waits for the whole (already raised) cushion: the
         * wait is the only way to build the gap, since live data arrives in real time.
         */
        fun rebufferMs(cushionMs: Long): Long =
            cushionMs.coerceAtLeast(PlaybackTuning.LIVE_MIN_REBUFFER_MS)
    }
}
