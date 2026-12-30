package com.ljyh.mei.playback

import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import timber.log.Timber

/**
 * Tracks system Spatializer force-enable activity and drives per-slot [SpatialDapGainState].
 * Always enabled (no preference, no settings toggle). Keeps SPATIALIZATION_BEHAVIOR_NEVER untouched.
 *
 * Performance profile:
 *  - Fast 15 ms polling only while spatial tracks are actively playing or inside the 2 s release hold.
 *  - Slow 400 ms heartbeat when idle/paused; any track creation or player state change wakes it immediately.
 *  - Low-priority background thread; reuses primitive arrays (zero per-tick allocations).
 */
@UnstableApi
class SpatializerDapGainController {
    private val lock = Any()
    private val tracks = arrayOfNulls<AudioTrack>(2)
    private val slotSpatialFormat = booleanArrayOf(false, false)
    private val slotAudiblePlaying = booleanArrayOf(false, false)
    private val gainStates = arrayOf(SpatialDapGainState(), SpatialDapGainState())
    private val scratchSpatialActive = booleanArrayOf(false, false)
    private val scratchNonSpatial = booleanArrayOf(false, false)
    private val holdTimer = SpatializerHoldTimer()
    private var lastLoggedForce = false
    private var released = false

    private val thread = HandlerThread("spatial-dap-comp", Process.THREAD_PRIORITY_LOWEST).apply { start() }
    private val handler = Handler(thread.looper)

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (released) return
            val interval = pollOnce()
            if (!released) handler.postDelayed(this, interval)
        }
    }

    init {
        handler.post(pollRunnable)
    }

    fun gainStateForSlot(deckSlot: Int): SpatialDapGainState =
        if (deckSlot in 0..1) gainStates[deckSlot] else defaultUnityState

    fun onTrackCreated(deckSlot: Int, track: AudioTrack) {
        if (deckSlot !in 0..1) return
        synchronized(lock) { tracks[deckSlot] = track }
        wakeImmediately()
    }

    /** From MusicService onAudioInputFormatChanged: whether this deck's format is spatial/Atmos. */
    fun onSlotFormatChanged(deckSlot: Int, isSpatialFormat: Boolean) {
        if (deckSlot !in 0..1) return
        slotSpatialFormat[deckSlot] = isSpatialFormat
        wakeImmediately()
    }

    /** From per-deck Player.Listener: true only when deck is actively playing with non-zero volume. */
    fun onSlotPlaybackChanged(deckSlot: Int, isAudiblePlaying: Boolean) {
        if (deckSlot !in 0..1) return
        slotAudiblePlaying[deckSlot] = isAudiblePlaying
        wakeImmediately()
    }

    private fun wakeImmediately() {
        if (released) return
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    private fun pollOnce(): Long {
        var anySpatialActive = false
        synchronized(lock) {
            for (slot in 0..1) {
                val track = tracks[slot]
                var available = false
                var playing = false
                var spatialEligible = false
                if (track != null) {
                    try {
                        playing = track.playState == AudioTrack.PLAYSTATE_PLAYING
                        val attrs = track.audioAttributes
                        spatialEligible = attrs == null ||
                            attrs.spatializationBehavior != AndroidAudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER
                        available = true
                    } catch (_: Exception) {
                        available = false
                    }
                }
                // Only tracks that are genuinely active in spatialization (spatial format + not NEVER +
                // track PLAYING + deck audible) keep the system Spatializer alive. Muted standby pre-roll
                // tracks and tracks routed to non-spatializer outputs must not extend the hold.
                val spatialActive = available && playing && spatialEligible &&
                    slotSpatialFormat[slot] && slotAudiblePlaying[slot]
                scratchSpatialActive[slot] = spatialActive
                if (spatialActive) anySpatialActive = true
                scratchNonSpatial[slot] = !slotSpatialFormat[slot] && (!available || !spatialEligible)
            }
        }

        val nowMs = SystemClock.uptimeMillis()
        val force = holdTimer.update(nowMs, anySpatialActive)
        for (slot in 0..1) {
            gainStates[slot].targetGain =
                SpatialDapCompensationMath.targetGain(force, scratchNonSpatial[slot])
        }
        if (force != lastLoggedForce) {
            lastLoggedForce = force
            Timber.tag("PlaybackAudio").i(
                "DAP compensation: spatializerForce=%s nonSpatial=[%s, %s]",
                force, scratchNonSpatial[0], scratchNonSpatial[1],
            )
        }
        return if (anySpatialActive || force) FAST_INTERVAL_MS else IDLE_INTERVAL_MS
    }

    fun release() {
        if (released) return
        released = true
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        synchronized(lock) {
            tracks[0] = null
            tracks[1] = null
        }
        for (i in 0..1) gainStates[i].targetGain = 1f
    }

    companion object {
        private const val FAST_INTERVAL_MS = 15L
        private const val IDLE_INTERVAL_MS = 400L
        private val defaultUnityState = SpatialDapGainState(1f)
    }
}
