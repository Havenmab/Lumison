package com.ljyh.mei.playback

import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import com.ljyh.mei.constants.SpatializerDapCompensationKey
import com.ljyh.mei.utils.dataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Tracks system Spatializer force-enable activity from our own AudioTracks and publishes the
 * per-deck compensation target gain consumed by [SpatialDapGainCompProcessor].
 *
 * Never touches AudioAttributes, never alters routing and never touches the spatialized deck's
 * gain: stereo tracks keep SPATIALIZATION_BEHAVIOR_NEVER (no spatial coloration), and only get
 * back the 4 dB that the system's ordinary output DAP loses while Spatializer is force-enabled.
 */
@kotlin.OptIn(UnstableApi::class)
class SpatializerDapGainController(
    context: android.content.Context,
    scope: CoroutineScope,
) {
    private val lock = Any()
    private val currentTracks = arrayOfNulls<AudioTrack>(2)
    private val model = SpatialDapCompensationModel(trackCount = 2)
    @Volatile private var preferenceEnabled = true
    @Volatile private var targetGains = floatArrayOf(1f, 1f)

    private val thread = HandlerThread("spatial-dap-comp", android.os.Process.THREAD_PRIORITY_DEFAULT).apply {
        start()
    }
    private val handler = Handler(thread.looper)
    private var released = false

    private val prefJob: Job = scope.launch {
        context.dataStore.data.collectLatest { prefs ->
            preferenceEnabled = prefs[SpatializerDapCompensationKey] ?: true
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollOnce()
            if (!released) handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    init {
        handler.post(pollRunnable)
    }

    /** Called from ProfileAudioOutputProvider.onTrackCreated for a deck's newly created AudioTrack. */
    fun onTrackCreated(deckSlot: Int, track: AudioTrack) {
        if (deckSlot !in 0..1) return
        synchronized(lock) { currentTracks[deckSlot] = track }
    }

    fun targetGainForSlot(deckSlot: Int): Float =
        targetGains.getOrElse(deckSlot) { 1f }

    private fun pollOnce() {
        val snapshots: List<List<TrackSpatialSnapshot>>
        synchronized(lock) {
            snapshots = currentTracks.map { track ->
                val snap = snapshotOf(track)
                if (snap != null) listOf(snap) else emptyList()
            }
        }
        val previousForce = model.forceEnabled
        val previousTargets = targetGains
        val next = model.update(SystemClock.uptimeMillis(), preferenceEnabled, snapshots)
        targetGains = next
        if (model.forceEnabled != previousForce ||
            next[0] != previousTargets[0] || next[1] != previousTargets[1]
        ) {
            Timber.tag("PlaybackAudio").i(
                "DAP compensation: spatializerForce=%s pref=%s slotTargets=[%.3f, %.3f]",
                model.forceEnabled, preferenceEnabled, next[0], next[1],
            )
        }
    }

    private fun snapshotOf(track: AudioTrack?): TrackSpatialSnapshot? {
        if (track == null) return null
        return try {
            val playing = track.playState == AudioTrack.PLAYSTATE_PLAYING
            val attrs = track.audioAttributes
            val spatialEligible = attrs != null &&
                attrs.spatializationBehavior != AndroidAudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER
            TrackSpatialSnapshot(playing = playing, spatialEligible = spatialEligible)
        } catch (_: Exception) {
            null
        }
    }

    fun release() {
        if (released) return
        released = true
        prefJob.cancel()
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        synchronized(lock) {
            currentTracks[0] = null
            currentTracks[1] = null
        }
    }

    private companion object {
        /** 15 ms polling tracks AudioTrack.playState within the DAP gain crossfade window. */
        const val POLL_INTERVAL_MS = 15L
    }
}
