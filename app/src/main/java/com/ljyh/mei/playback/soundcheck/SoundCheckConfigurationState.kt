package com.ljyh.mei.playback.soundcheck

import android.content.Context
import com.ljyh.mei.constants.SoundCheckEnabledKey
import com.ljyh.mei.constants.SoundCheckForceAlbumKey
import com.ljyh.mei.utils.dataStore
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Observes Sound Check preferences into a lock-free snapshot read by the audio threads. */
class SoundCheckConfigurationState(
    context: Context,
    scope: CoroutineScope,
) {
    private val current = AtomicReference(SoundCheckConfiguration())
    private val observation: Job = scope.launch {
        context.dataStore.data.collectLatest { preferences ->
            current.set(
                SoundCheckConfiguration(
                    enabled = preferences[SoundCheckEnabledKey] ?: true,
                    forceAlbumLoudness = preferences[SoundCheckForceAlbumKey] ?: false,
                ),
            )
        }
    }

    fun snapshot(): SoundCheckConfiguration = current.get()

    fun release() = observation.cancel()
}
