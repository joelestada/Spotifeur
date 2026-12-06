package fr.spotifeur.playback

import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Buffering for the road. With Android Auto connected, up to [CAR_MAX_MS] of the current track is read
 * ahead (loading starts again below [CAR_MIN_MS]), enough to cross a tunnel or a stretch without coverage.
 * On the phone the player keeps Media3's default of [PHONE_MAX_MS], as before.
 *
 * Audio at 320 kbps takes about 40 kB a second, so the longest buffer holds about 10 MB.
 *
 * Every method is forwarded by hand: Kotlin's `by` delegation does not forward the default methods of a
 * Java interface, and LoadControl's defaults throw.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RoadLoadControl : LoadControl {
    private val delegate = DefaultLoadControl.Builder()
        .setBufferDurationsMs(CAR_MIN_MS, CAR_MAX_MS, START_MS, RESTART_MS)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getAllocator(playerId: PlayerId): Allocator = delegate.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        if (CarMode.active.value) delegate.shouldContinueLoading(parameters)
        else parameters.bufferedDurationUs < PHONE_MAX_MS * 1000L && delegate.shouldContinueLoading(parameters)

    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean =
        delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = delegate.shouldStartPlayback(parameters)

    companion object {
        const val CAR_MIN_MS = 120_000
        const val CAR_MAX_MS = 240_000
        const val PHONE_MAX_MS = DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
        private const val START_MS = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS
        private const val RESTART_MS = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
    }
}
