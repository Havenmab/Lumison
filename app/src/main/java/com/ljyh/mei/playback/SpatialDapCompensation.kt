package com.ljyh.mei.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.tanh

/**
 * Pure-JVM model of the compensation for the system's non-spatialized output DAP gain cut.
 *
 * Verified against root logcat on HyperOS (Dolby DAP `DlbDap2Process` on `deep_buffer` `io 21`):
 *  - While system Spatializer is force-enabled by a spatializable track (`AUTO`, not `NEVER`),
 *    the non-spatialized output's global DAP gets `set system gain: 0` (`vol = 0`).
 *  - While Spatializer is OFF, that same DAP gets `set system gain: 64` (`vol = 64`).
 *  - DAP `vol` (`dap_cpdp_system_gain_set`) uses 1/16 dB units (paired `preg = -384` / `vol = 384`
 *    = -24 dB / +24 dB; `dvli = -256` = -16 LUFS target), so 64 -> 0 is +4 dB -> 0 dB = a 4 dB cut.
 *  - System `forceEnable` turns ON immediately (~2 ms) when an `AUTO` track starts playing and
 *    turns OFF exactly 2000 ms after the last `AUTO` track pauses (cancelled if another resumes).
 *  - DAP `vol` lands ~28 ms after `forceEnable 1` and ~18 ms after `forceEnable 0`.
 */
internal object SpatialDapCompensationMath {
    /** Release hold after last spatial track pauses, matching system force-spatializer release. */
    const val RELEASE_HOLD_MS = 2_000L

    /** +4 dB linear gain that restores `vol = 64` (+4 dB) while system DAP `vol` is at 0. */
    const val COMPENSATION_GAIN = 1.5848932f

    /** Below this amplitude no soft-knee shaping is applied (unity linear region). */
    private const val KNEE_START = 0.70f
    private const val KNEE_CEIL = 0.99f
    private const val KNEE_SPAN = KNEE_CEIL - KNEE_START

    fun softKnee(sample: Float): Float {
        val magnitude = if (sample < 0f) -sample else sample
        if (magnitude <= KNEE_START) return sample
        val ratio = (magnitude - KNEE_START) / KNEE_SPAN
        val shaped = KNEE_START + KNEE_SPAN * tanh(ratio.toDouble()).toFloat()
        return if (sample < 0f) -shaped else shaped
    }

    /** Linear amplitude multiplier ramp target for a single slot. */
    fun targetGainForSlot(
        enabled: Boolean,
        spatializerForceEnabled: Boolean,
        slotHasNonSpatialTrack: Boolean,
    ): Float = if (enabled && spatializerForceEnabled && slotHasNonSpatialTrack) COMPENSATION_GAIN else 1f
}

/** Snapshot of one physical AudioTrack relevant to system Spatializer force-enable state. */
internal data class TrackSpatialSnapshot(
    val playing: Boolean,
    /** True iff AudioAttributes.spatializationBehavior != SPATIALIZATION_BEHAVIOR_NEVER. */
    val spatialEligible: Boolean,
)

/**
 * Pure state machine mirroring system Spatializer `forceEnable` from active AudioTracks,
 * plus per-deck-slot compensation target computation.
 */
internal class SpatialDapCompensationModel(
    private val trackCount: Int = 2,
) {
    var forceEnabled: Boolean = false
        private set
    private var lastSpatialActiveMs: Long = Long.MIN_VALUE / 2

    fun update(
        nowMs: Long,
        enabled: Boolean,
        slotTracks: List<List<TrackSpatialSnapshot>>,
    ): FloatArray {
        require(slotTracks.size == trackCount) { "Expected $trackCount slots, got ${slotTracks.size}" }
        val anySpatialActive = slotTracks.any { tracks ->
            tracks.any { it.playing && it.spatialEligible }
        }
        if (anySpatialActive) {
            lastSpatialActiveMs = nowMs
            forceEnabled = true
        } else if (nowMs - lastSpatialActiveMs >= SpatialDapCompensationMath.RELEASE_HOLD_MS) {
            forceEnabled = false
        }

        val out = FloatArray(trackCount)
        for (slot in 0 until trackCount) {
            // Non-spatial compensation applies only to a slot whose current audio stream is
            // non-spatial (NEVER). Slots with no active track keep unity until their track
            // exists; once their non-spatial track exists, compensation applies while forced.
            val tracks = slotTracks[slot]
            val hasSpatialTrack = tracks.any { it.spatialEligible }
            val slotHasNonSpatialTrack = tracks.isNotEmpty() && !hasSpatialTrack
            out[slot] = SpatialDapCompensationMath.targetGainForSlot(
                enabled = enabled,
                spatializerForceEnabled = forceEnabled,
                slotHasNonSpatialTrack = slotHasNonSpatialTrack,
            )
        }
        return out
    }
}

/**
 * Per-deck PCM gain stage restoring the 4 dB cut the system applies to non-spatialized output DAP
 * while Spatializer is active. Unity is byte-exact passthrough; changes ramp per sample over
 * [RAMP_MS] ms with no flush, seek or AudioTrack rebuild. Applies soft-knee peak limiting so
 * +4 dB never hard-clips 16-bit PCM.
 */
class SpatialDapGainCompProcessor(
    private val targetGainProvider: () -> Float,
) : BaseAudioProcessor() {
    private var sampleRate = 48_000
    private var channelCount = 2
    private var encoding = C.ENCODING_INVALID
    private var frameBytes = 4

    private var currentGain = 1f
    private var targetGain = 1f
    private var rampStartGain = 1f
    private var rampFramesTotal = 1
    private var rampFramesLeft = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        frameBytes = bytesPerSample * channelCount
        rampFramesTotal = (sampleRate.toLong() * RAMP_MS / 1_000L).toInt().coerceAtLeast(1)
        val initial = sanitizeTarget(targetGainProvider())
        currentGain = initial
        targetGain = initial
        rampFramesLeft = 0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        refreshTarget()

        val output = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
        inputBuffer.order(ByteOrder.nativeOrder())

        if (rampFramesLeft == 0 && currentGain == 1f && targetGain == 1f) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        val frames = if (frameBytes > 0) inputBuffer.remaining() / frameBytes else 0
        if (encoding == C.ENCODING_PCM_FLOAT) {
            repeat(frames) {
                val gain = nextFrameGain()
                val kneeWeight = ((gain - 1f) / (SpatialDapCompensationMath.COMPENSATION_GAIN - 1f)).coerceIn(0f, 1f)
                repeat(channelCount) {
                    val scaled = inputBuffer.float * gain
                    output.putFloat(applyKneeBlend(scaled, kneeWeight).coerceIn(-1f, 1f))
                }
            }
        } else {
            repeat(frames) {
                val gain = nextFrameGain()
                val kneeWeight = ((gain - 1f) / (SpatialDapCompensationMath.COMPENSATION_GAIN - 1f)).coerceIn(0f, 1f)
                repeat(channelCount) {
                    val sample = inputBuffer.short / Short.MAX_VALUE.toFloat()
                    val scaled = sample * gain
                    val rendered = applyKneeBlend(scaled, kneeWeight)
                    output.putShort((rendered.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
                }
            }
        }
        while (inputBuffer.hasRemaining()) output.put(inputBuffer.get())
        output.flip()
    }

    override fun onFlush() {
        val target = sanitizeTarget(targetGainProvider())
        currentGain = target
        targetGain = target
        rampStartGain = target
        rampFramesLeft = 0
    }

    override fun onReset() {
        sampleRate = 48_000
        channelCount = 2
        encoding = C.ENCODING_INVALID
        frameBytes = 4
        currentGain = 1f
        targetGain = 1f
        rampStartGain = 1f
        rampFramesTotal = 1
        rampFramesLeft = 0
    }

    private fun applyKneeBlend(scaled: Float, kneeWeight: Float): Float {
        if (kneeWeight <= 0f) return scaled
        return scaled + kneeWeight * (SpatialDapCompensationMath.softKnee(scaled) - scaled)
    }

    private fun refreshTarget() {
        val newTarget = sanitizeTarget(targetGainProvider())
        if (newTarget != targetGain) {
            rampStartGain = currentGain
            targetGain = newTarget
            rampFramesTotal = (sampleRate.toLong() * RAMP_MS / 1_000L).toInt().coerceAtLeast(1)
            rampFramesLeft = rampFramesTotal
        }
    }

    private fun nextFrameGain(): Float {
        if (rampFramesLeft > 0) {
            rampFramesLeft--
            currentGain = if (rampFramesLeft == 0) {
                targetGain
            } else {
                val progress = 1f - rampFramesLeft.toFloat() / rampFramesTotal
                rampStartGain + (targetGain - rampStartGain) * progress
            }
        } else {
            currentGain = targetGain
        }
        return currentGain
    }

    private fun sanitizeTarget(raw: Float): Float =
        if (raw.isFinite() && raw >= 1f && raw <= 2f) raw else 1f

    companion object {
        /** 20 ms linear ramp aligns with DAP's own parameter crossfade without clicks. */
        const val RAMP_MS = 20L
    }
}
