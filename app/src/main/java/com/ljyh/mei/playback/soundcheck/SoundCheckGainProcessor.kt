package com.ljyh.mei.playback.soundcheck

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Per-physical-deck slot metadata shared between playback/loader/controller threads and audio thread. */
class SoundCheckSlotState {
    @Volatile var loudness: SoundCheckLoudnessInfo? = null
    @Volatile var adjustToAlbumLoudness: Boolean = false
}

/**
 * Applies Sound Check loudness normalization as mixer-input pregain on a single ExoPlayer deck.
 *
 * Why an AudioProcessor instead of ExoPlayer/deck volume:
 *  - `deck.volume` / `player.volume` in this app is already owned by AudioPlayer pause/start fades and
 *    AutoMix crossfade envelopes; DefaultAudioSink routes `setVolume` to `AudioOutput.setVolume`,
 *    separate from the PCM processor chain.
 *  - Each physical deck has its own processor instance and slot state, so during AutoMix the standby
 *    deck already holds the incoming item's gain and deck promotion needs no handoff.
 *  - Changing the toggle never flushes, seeks or rebuilds AudioTrack; gain changes are applied
 *    in place with a short [GAIN_RAMP_MS] ms linear per-frame ramp to prevent clicks.
 *  - Output audio format always equals input format, so AudioSink never reconfigures for this.
 *
 * Media3 flushes processors (`AudioSink.flush` -> `AudioProcessingPipeline.flush`) on new-stream
 * position resets and discontinuities before queuing the new stream's PCM; [onFlush] snaps the gain
 * to the current item's target immediately so no previous item's gain leaks into a new stream.
 */
class SoundCheckGainProcessor(
    private val slotState: SoundCheckSlotState,
    private val configurationProvider: () -> SoundCheckConfiguration,
) : BaseAudioProcessor() {
    private var sampleRate = 48000
    private var channelCount = 2
    private var encoding = C.ENCODING_INVALID
    private var bytesPerSample = 2
    private var frameBytes = 4

    private var cachedInitialized = false
    private var cachedEnabled = true
    private var cachedForceAlbum = false
    private var cachedAdjustAlbum = false
    private var cachedLoudness: SoundCheckLoudnessInfo? = null

    private var targetGain = 1f
    private var currentGain = 1f
    private var rampStartGain = 1f
    private var rampFramesTotal = 1
    private var rampFramesRemaining = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 0) return AudioProcessor.AudioFormat.NOT_SET
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        frameBytes = bytesPerSample * channelCount
        cachedInitialized = false
        refreshTargetGain()
        // Newly configured stream starts directly at its target gain (no ramp from previous stream).
        currentGain = targetGain
        rampFramesRemaining = 0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        refreshTargetGain()
        val output = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
        inputBuffer.order(ByteOrder.nativeOrder())

        // Steady unity gain: byte-identical pass-through (zero math, zero sample modification).
        if (rampFramesRemaining == 0 && currentGain == 1f && targetGain == 1f) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        while (inputBuffer.remaining() >= frameBytes) {
            val gain = nextGainForFrame()
            if (encoding == C.ENCODING_PCM_FLOAT) {
                repeat(channelCount) {
                    val sample = inputBuffer.float
                    output.putFloat(sample * gain)
                }
            } else {
                repeat(channelCount) {
                    val sample = inputBuffer.short / Short.MAX_VALUE.toFloat()
                    val scaled = (sample * gain).coerceIn(-1f, 1f)
                    output.putShort((scaled * Short.MAX_VALUE).toInt().toShort())
                }
            }
        }
        // Any incomplete trailing frame bytes are forwarded untouched.
        if (inputBuffer.hasRemaining()) {
            output.put(inputBuffer)
        }
        output.flip()
    }

    override fun onFlush() {
        // Stream boundary / discontinuity: apply current item's gain from the very first sample.
        refreshTargetGain()
        currentGain = targetGain
        rampFramesRemaining = 0
    }

    override fun onReset() {
        sampleRate = 48000
        channelCount = 2
        encoding = C.ENCODING_INVALID
        bytesPerSample = 2
        frameBytes = 4
        cachedInitialized = false
        targetGain = 1f
        currentGain = 1f
        rampStartGain = 1f
        rampFramesTotal = 1
        rampFramesRemaining = 0
    }

    private fun refreshTargetGain() {
        val config = configurationProvider()
        val loudness = slotState.loudness
        val adjustAlbum = slotState.adjustToAlbumLoudness
        if (cachedInitialized &&
            cachedEnabled == config.enabled &&
            cachedForceAlbum == config.forceAlbumLoudness &&
            cachedAdjustAlbum == adjustAlbum &&
            cachedLoudness === loudness
        ) {
            return
        }
        cachedInitialized = true
        cachedEnabled = config.enabled
        cachedForceAlbum = config.forceAlbumLoudness
        cachedAdjustAlbum = adjustAlbum
        cachedLoudness = loudness

        val newTarget = SoundCheckMath.computeLinearGain(
            info = loudness,
            enabled = config.enabled,
            adjustToAlbumLoudness = adjustAlbum,
            forceAlbumLoudness = config.forceAlbumLoudness,
        ).let { if (it.isFinite() && it > 0f) it else 1f }

        if (newTarget != targetGain) {
            // Ramp from wherever currentGain currently is (handles rapid toggle changes cleanly).
            rampStartGain = currentGain
            targetGain = newTarget
            rampFramesTotal = (sampleRate.toLong() * GAIN_RAMP_MS / 1000L).toInt().coerceAtLeast(1)
            rampFramesRemaining = rampFramesTotal
        }
    }

    private fun nextGainForFrame(): Float {
        if (rampFramesRemaining > 0) {
            rampFramesRemaining--
            if (rampFramesRemaining == 0) {
                currentGain = targetGain
            } else {
                val progress = 1f - rampFramesRemaining.toFloat() / rampFramesTotal
                currentGain = rampStartGain + (targetGain - rampStartGain) * progress
            }
        } else {
            currentGain = targetGain
        }
        return currentGain
    }

    companion object {
        /** 8 ms linear micro-ramp on in-place changes (toggle / metadata arrival), click-free. */
        const val GAIN_RAMP_MS = 8L
    }
}
