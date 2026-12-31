package com.ljyh.mei.sing

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import com.ljyh.mei.utils.dataStore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/** Karaoke toggle (off by default). */
internal val KaraokeEnabledKey = booleanPreferencesKey("karaoke.enabled")

/** Vocal retention ratio 0..1: 1 = original, 0 = accompaniment only (written by the player's karaoke button). */
internal val KaraokeLevelKey = floatPreferencesKey("karaoke.level")

/**
 * Mirror karaoke settings from DataStore into a read-only snapshot for lock-free
 * reads on the audio thread.
 *
 * The processor runs on the playback thread and cannot suspend there to read
 * DataStore, so an [AtomicReference] holds a copy of the latest values here.
 * The toggle and level are only runtime state inside the processor: the output
 * format **does not change with the toggle** (the model sample-rate difference is
 * absorbed inside the processor by PolyphaseResampler), so the audio pipeline
 * needs no renegotiation. [changes] is therefore only for UI and logging and no
 * longer triggers sink rebuilds.
 */
internal class KaraokeSettingsState(
    context: Context,
    scope: CoroutineScope,
) {
    private val current = AtomicReference(KaraokeSettings())
    private val mutableChanges = MutableStateFlow(KaraokeSettings())

    /** Emits on every settings change (the processor reads [snapshot] per block; this is for UI and logging). */
    val changes: StateFlow<KaraokeSettings> = mutableChanges.asStateFlow()
    private val observation: Job = scope.launch {
        context.dataStore.data.collectLatest { preferences ->
            val settings = KaraokeSettings(
                enabled = preferences[KaraokeEnabledKey] ?: false,
                level = (preferences[KaraokeLevelKey] ?: KaraokeSettings.DEFAULT_LEVEL)
                    .coerceIn(0f, 1f),
            )
            current.set(settings)
            mutableChanges.value = settings
            // Sync the real-time snapshot to the audio thread (the processor reads it).
            KaraokeRuntimeState.publish(settings)
        }
    }

    fun snapshot(): KaraokeSettings = current.get()

    fun release() {
        observation.cancel()
    }
}

/**
 * Real-time snapshot used by the audio thread.
 *
 * The UI writes here **per frame** while dragging the slider, without waiting for
 * DataStore: a DataStore write must persist to disk and then travel back through
 * Flow to the snapshot, adding hundreds of milliseconds of lag while dragging, so
 * it would only take effect on release. When the toggle transitions (level crosses
 * 1.0), the player is called back to flush old audio already queued in AudioTrack:
 * that is the real reason the toggle feels slow on this device (hardware buffer
 * 176400 frames ~ 4 s, now reduced to 76800 frames ~ 1.6 s, still with a lower
 * bound).
 */
internal object KaraokeRuntimeState {
    private val current = AtomicReference(KaraokeSettings())

    private val mutableEnabled = MutableStateFlow(false)

    /** Toggle state observed by the UI (per-frame level drag updates do not trigger recomposition; only toggle transitions emit). */
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    /** Toggle transition callback: the argument is the new enabled value. The player rebuilds output here to flush the buffer. */
    @Volatile
    var onEnabledTransition: ((Boolean) -> Unit)? = null

    fun snapshot(): KaraokeSettings = current.get()

    /**
     * Authoritative value from DataStore (synced at startup and after async
     * persistence). It also aligns the toggle when no transition callback fires.
     */
    fun publish(settings: KaraokeSettings) = apply(settings)

    /** Last printed level, remembered for throttled logging. */
    private var previewLogged = 1f

    /** Preview level while dragging in the UI: updates the live snapshot only, without persisting. */
    fun previewLevel(level: Float) {
        val bounded = level.coerceIn(0f, 1f)
        // Keep a little hysteresis: finger jitter at the top would flip the toggle around
        // 1.0 repeatedly, and flushing every time makes playback stutter.
        apply(KaraokeSettings(enabled = bounded < 0.999f, level = bounded))
        // This chain is "UI thread -> atomic reference -> audio thread" with no await in
        // between; a throttled log line helps verify it on a real device.
        if (kotlin.math.abs(bounded - previewLogged) >= 0.05f) {
            previewLogged = bounded
            Timber.tag("KaraokeRuntime").d("level preview %.2f", bounded)
        }
    }

    private fun apply(settings: KaraokeSettings) {
        val previous = current.getAndSet(settings)
        // StateFlow only emits when the value actually changes: dragging the level does not repeatedly notify the UI.
        mutableEnabled.value = settings.enabled
        if (previous.enabled != settings.enabled) {
            onEnabledTransition?.invoke(settings.enabled)
        }
    }
}
