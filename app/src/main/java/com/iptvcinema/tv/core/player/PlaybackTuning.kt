package com.iptvcinema.tv.core.player

/**
 * Buffering, timeout and recovery constants for playback. Kept in one place so
 * start-up speed and rebuffer behavior can be tuned without touching player code.
 */
object PlaybackTuning {
    // VOD keeps loading well ahead, but in bursts: the loader stops at MAX and restarts at MIN,
    // so it does not sit at the byte cap all the time. The byte cap below usually wins first.
    // Commit 8595840 used 5 minutes plus a heap-sized cap (about 100 MB with largeHeap), which
    // pushed 1.5 GB TVs into system-wide low memory and dropped them back to the HDMI source.
    const val MIN_BUFFER_MS = 50_000
    const val MAX_BUFFER_MS = 120_000
    const val BUFFER_FOR_PLAYBACK_MS = 1_000
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500

    /**
     * The last seconds stay in memory, so a short rewind plays at once without reloading.
     * Media3 reads this once when the player is built, so it applies to live too, where it
     * takes part of the byte cap. Kept short for that reason.
     */
    const val BACK_BUFFER_MS = 15_000

    // ExoPlayer keeps buffered media on the Java heap, and on a TV the system's own TV services
    // share the same small RAM. The cap depends on the device RAM, never on the heap size.
    const val LOW_RAM_TARGET_BUFFER_BYTES = 32 * 1024 * 1024
    const val MAX_TARGET_BUFFER_BYTES = 64 * 1024 * 1024
    const val LOW_RAM_DEVICE_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

    /** At 8 Mbps, 32 MB still holds about 30 seconds, more than the largest live cushion. */
    fun targetBufferBytes(totalRamBytes: Long, isLowRamDevice: Boolean): Int =
        if (isLowRamDevice || totalRamBytes <= LOW_RAM_DEVICE_TOTAL_BYTES) {
            LOW_RAM_TARGET_BUFFER_BYTES
        } else {
            MAX_TARGET_BUFFER_BYTES
        }

    /**
     * Live cushion steps: how far behind the broadcast live playback runs. Many providers send
     * live TS only at real-time speed, so every second of cushion is a second of waiting.
     * Channels start at the small first step for fast zapping; each stall moves the provider
     * one step up, so a weak or slow network earns a bigger cushion.
     */
    val LIVE_CUSHION_STEPS_MS: List<Long> = listOf(3_000L, 10_000L, 20_000L, 30_000L)

    /** A provider that plays this long without a stall moves one cushion step back down. */
    const val LIVE_CUSHION_STEP_DOWN_AFTER_MS = 10 * 60_000L

    /** After a mid-stream stall, playback waits at least this long to rebuild the cushion. */
    const val LIVE_MIN_REBUFFER_MS = 5_000L

    /** Live playback also starts once the buffer is this close to the byte cap. */
    const val BYTE_CAP_START_PERCENT = 90

    const val CONNECT_TIMEOUT_MS = 8_000L
    const val READ_TIMEOUT_MS = 20_000L

    /** Segment/playlist load retries inside ExoPlayer before an error reaches the app. */
    const val LOADABLE_RETRY_COUNT = 6
    const val MAX_LOAD_RETRY_DELAY_MS = 2_000L

    /** Buffering this long with no progress, played or loaded, triggers a re-prepare. */
    const val STALL_TIMEOUT_MS = 15_000L

    /** Short buffering blips under this duration never show an indicator. */
    const val BUFFERING_INDICATOR_DELAY_MS = 500L

    /** Rapid channel up/down presses only start the stream once the user settles. */
    const val CHANNEL_ZAP_DEBOUNCE_MS = 250L

    /** One parental-controls read serves every CH+/- press inside this window. */
    const val ZAP_CHANNEL_FILTER_REUSE_MS = 10_000L

    const val MAX_RETRY_ATTEMPTS = 3
    const val RETRY_BASE_DELAY_MS = 1_000L
}
