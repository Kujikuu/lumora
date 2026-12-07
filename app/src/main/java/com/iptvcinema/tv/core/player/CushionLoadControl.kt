package com.iptvcinema.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Wraps [DefaultLoadControl] and only changes when live playback may start: it waits until the
 * live cushion is loaded, so the channel runs a few seconds behind the broadcast and short
 * network drops are absorbed. VOD keeps the default fast start.
 *
 * Every method the default control implements is forwarded by hand, so none of its behaviour
 * falls back to the interface defaults.
 */
@OptIn(UnstableApi::class)
class CushionLoadControl(
    private val delegate: DefaultLoadControl,
    private val targetBufferBytes: Int,
) : LoadControl {
    /** Set by the main thread, read on the playback thread. */
    @Volatile var liveCushionMs: Long? = null

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val cushionMs = liveCushionMs ?: return delegate.shouldStartPlayback(parameters)
        val start = LiveStartRule.shouldStart(
            bufferedDurationUs = parameters.bufferedDurationUs,
            rebuffering = parameters.rebuffering,
            cushionMs = cushionMs,
            targetLiveOffsetUs = parameters.targetLiveOffsetUs,
            allocatedBytes = delegate.allocator.totalBytesAllocated.toLong(),
            targetBufferBytes = targetBufferBytes.toLong(),
        )
        logWait(parameters, cushionMs, start)
        return start
    }

    private var lastLogMs = 0L

    // Playback thread only. At most one line a second while live playback waits.
    private fun logWait(parameters: LoadControl.Parameters, cushionMs: Long, start: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!start && now - lastLogMs < 1_000) return
        lastLogMs = now
        android.util.Log.d(
            "CushionLoadControl",
            "start=$start buffered=${parameters.bufferedDurationUs / 1000}ms cushion=${cushionMs}ms " +
                "rebuffer=${parameters.rebuffering} offset=${parameters.targetLiveOffsetUs} " +
                "bytes=${delegate.allocator.totalBytesAllocated}",
        )
    }

    override fun getAllocator(): Allocator = delegate.allocator

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long =
        delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldContinueLoading(parameters)

    override fun shouldContinuePreloading(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)
}

/** The start rule for live playback. Pure, so it can be unit tested without a player. */
object LiveStartRule {
    // An HLS live window may not hold more than the target offset, so the wait is kept this
    // far under it; otherwise playback could wait for data that does not exist yet.
    private const val LIVE_OFFSET_HEADROOM_US = 2_000_000L

    fun shouldStart(
        bufferedDurationUs: Long,
        rebuffering: Boolean,
        cushionMs: Long,
        targetLiveOffsetUs: Long,
        allocatedBytes: Long,
        targetBufferBytes: Long,
    ): Boolean {
        val waitMs = if (rebuffering) LiveCushionPolicy.rebufferMs(cushionMs) else cushionMs
        var requiredUs = waitMs * 1_000L
        if (targetLiveOffsetUs != C.TIME_UNSET && targetLiveOffsetUs > LIVE_OFFSET_HEADROOM_US) {
            requiredUs = requiredUs.coerceAtMost(targetLiveOffsetUs - LIVE_OFFSET_HEADROOM_US)
        }
        // A high-bitrate channel can hit the byte cap before the cushion; loading stops there,
        // so waiting longer would never start playback.
        val byteCapReached = allocatedBytes * 100 >= targetBufferBytes * PlaybackTuning.BYTE_CAP_START_PERCENT
        return bufferedDurationUs >= requiredUs || byteCapReached
    }
}
