package fr.spotifeur.playback

import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl

/**
 * Buffering for the road. With Android Auto connected, up to [CAR_MAX_MS] of the current track is read
 * ahead (loading starts again below [CAR_MIN_MS]), enough to cross a tunnel or a stretch without coverage.
 * On the phone the player keeps Media3's default of [PHONE_MAX_MS], as before.
 *
 * Audio at 320 kbps takes about 40 kB a second, so the longest buffer holds about 10 MB.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RoadLoadControl private constructor(private val delegate: DefaultLoadControl) : LoadControl by delegate {
    constructor() : this(DefaultLoadControl.Builder()
        .setBufferDurationsMs(CAR_MIN_MS, CAR_MAX_MS, START_MS, RESTART_MS)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build())

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        if (CarMode.active.value) delegate.shouldContinueLoading(parameters)
        else parameters.bufferedDurationUs < PHONE_MAX_MS * 1000L && delegate.shouldContinueLoading(parameters)

    companion object {
        const val CAR_MIN_MS = 120_000
        const val CAR_MAX_MS = 240_000
        const val PHONE_MAX_MS = DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
        private const val START_MS = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS
        private const val RESTART_MS = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
    }
}
