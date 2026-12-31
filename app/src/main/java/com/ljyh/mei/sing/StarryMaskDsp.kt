package com.ljyh.mei.sing

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * StarryStream v1 multi-channel vocal-mask stage for the Dolby Atmos path.
 *
 * The model only takes 44.1 kHz stereo; 7.1.4 (12-channel) PCM decoded from E-AC-3
 * JOC is first resampled per channel into the 44.1 kHz model domain
 * ([StarryMaskResampler]), then a BS.775 stereo downmix ([StarryMaskDownmix]) is fed
 * to [StarryStreamDsp]/[StarryStreamModel]. The model's `vocals_stft`, together with
 * the delay-aligned stereo input STFT, yields one scalar mask per bin/frame; the
 * native side applies that same mask to the STFT of **every** channel before
 * iSTFT/overlap-add. This produces each channel's vocal component, which mixing
 * subtracts according to the level while preserving the spatial layout.
 *
 * The grid matches [StarryStreamDsp] exactly: 44.1 kHz, FFT 4096, hop 1024, 2048
 * frames per block (2 frames), periodic Hann, ortho FFT; the model output block
 * corresponds to absolute song positions `[start - 6144, start - 4096)` (iSTFT 3072
 * + model 3-frame lookahead 3072), consistent with the stereo path's
 * [StarryStreamDsp.LATENCY_SAMPLES]. The caller simply writes `out` at position
 * `start - 6144` in the stem ring, same as the stereo path.
 *
 * Channel order follows the Android/Dolby decoder convention: FL, FR, FC, LFE, BL,
 * BR, SL, SR, TFL, TFR, TBL, TBR; any >= 2 channels use the same mask path (for 2
 * channels, keeping the existing direct stereo path is still recommended).
 */
internal class StarryMaskDsp(val channels: Int) : AutoCloseable {
    private var handle: Long = if (channels >= 2) nativeCreate(channels) else 0L

    init {
        require(channels >= 2) { "StarryMaskDsp requires at least 2 channels, got $channels" }
        require(handle != 0L) { "StarryMaskDsp nativeCreate failed (channels=$channels)" }
    }

    /** Zero the input history, downmix history, and overlap-add tail on seek / flush / re-arm. */
    fun reset() {
        val h = handle
        if (h != 0L) nativeReset(h)
    }

    /**
     * Process one block of 44.1 kHz multichannel PCM and output each channel's vocal
     * component for `[start - 6144, start - 4096)`.
     *
     * @param pcm interleaved multichannel PCM, at least `BLOCK * channels` long,
     *            corresponding to the current block `[start, start + BLOCK)`.
     * @param downmix stereo downmix of the same block (the one fed to
     *                [StarryStreamDsp.analyze]), at least `BLOCK * 2` long.
     * @param vocalsStft model output tensor `[TENSOR_SIZE]`, layout
     *                   `((plane * BINS + bin) * FRAMES + frame)`, with
     *                   plane = L.real, L.imag, R.real, R.imag.
     * @param out interleaved multichannel vocal component, at least
     *            `BLOCK * channels` long, written to `start - 6144` in the stem ring.
     */
    fun apply(pcm: FloatArray, downmix: FloatArray, vocalsStft: FloatArray, out: FloatArray) {
        val h = handle
        if (h == 0L) return
        val samples = BLOCK * channels
        require(pcm.size >= samples) { "pcm too small: ${pcm.size} < $samples" }
        require(out.size >= samples) { "out too small: ${out.size} < $samples" }
        require(downmix.size >= BLOCK * STEREO_CHANNELS) {
            "downmix too small: ${downmix.size} < ${BLOCK * STEREO_CHANNELS}"
        }
        require(vocalsStft.size >= TENSOR_SIZE) { "vocals tensor too small: ${vocalsStft.size} < $TENSOR_SIZE" }
        nativeApply(h, pcm, downmix, vocalsStft, out)
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    private external fun nativeCreate(channels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeApply(
        handle: Long,
        pcm: FloatArray,
        downmix: FloatArray,
        vocalsStft: FloatArray,
        out: FloatArray,
    )

    internal companion object {
        /** Matches StarryStream v1: 44.1 kHz, FFT 4096 / hop 1024, 2048 frames per block. */
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val STEREO_CHANNELS = 2
        const val BLOCK = 2_048
        const val FRAMES = 2
        const val BINS = 2_049

        /** Delay breakdown on the song timeline, keeping the processor and docs aligned: 3072 iSTFT + 3072 model lookahead = 6144. */
        const val STFT_DELAY = 3_072
        const val LOOKAHEAD = 3_072
        const val MODEL_DELAY = 6_144
        const val TENSOR_SIZE = 4 * BINS * FRAMES

        /** Aligned with the processor's MAX_CHANNELS (Atmos 7.1.4 is 12 channels; headroom up to 16). */
        const val MAX_CHANNELS = 16

        init {
            System.loadLibrary("starry_mask_dsp")
        }
    }
}

/**
 * Multichannel -> stereo downmix (BS.775), only for the model.
 *
 * Uses the same weights as the legacy KaraokeVocalProcessor.downmixBlockLocked and
 * LocalAudioDecoder BS.775 downmix: center -3 dB, surround -6 dB, height -9 dB, LFE
 * excluded from the downmix, and the whole mix scaled by 0.5 so the model sees a
 * level close to ordinary stereo.
 * Channel order follows the Android/Dolby decoder convention: FL, FR, FC, LFE, BL,
 * BR, [SL, SR], [TFL, TFR, TBL, TBR].
 * Works for any >= 2 channels with the same rule; unusual layouts beyond
 * 5.1/7.1/7.1.4 fall back to the same mapping.
 */
internal object StarryMaskDownmix {
    const val STEREO_CHANNELS = 2
    const val CENTER_WEIGHT = 0.707f
    const val SURROUND_WEIGHT = 0.5f
    const val HEIGHT_WEIGHT = 0.35f
    const val DOWNMIX_SCALE = 0.5f

    /**
     * Downmix `frames` frames of interleaved multichannel `pcm` into interleaved
     * stereo `out` (at least `frames * 2` long).
     */
    fun block(pcm: FloatArray, frames: Int, channels: Int, out: FloatArray) {
        require(channels >= STEREO_CHANNELS) { "downmix requires at least 2 channels, got $channels" }
        require(frames >= 0) { "frames must be non-negative, got $frames" }
        require(pcm.size >= frames * channels) { "pcm too small: ${pcm.size} < ${frames * channels}" }
        require(out.size >= frames * STEREO_CHANNELS) { "out too small: ${out.size} < ${frames * STEREO_CHANNELS}" }
        for (index in 0 until frames) {
            var left = 0f
            var right = 0f
            val base = index * channels
            for (channel in 0 until channels) {
                val sample = pcm[base + channel]
                when (channel) {
                    0 -> left += sample
                    1 -> right += sample
                    2 -> {
                        left += CENTER_WEIGHT * sample
                        right += CENTER_WEIGHT * sample
                    }
                    3 -> Unit // LFE is excluded from the downmix
                    else -> {
                        val weight = if (channel >= 8) HEIGHT_WEIGHT else SURROUND_WEIGHT
                        if (channel % 2 == 0) left += weight * sample else right += weight * sample
                    }
                }
            }
            out[index * STEREO_CHANNELS] = left * DOWNMIX_SCALE
            out[index * STEREO_CHANNELS + 1] = right * DOWNMIX_SCALE
        }
    }
}

/**
 * N-channel polyphase resampler (interleaved multichannel float), used for
 * bidirectional conversion of multichannel streams between the device sample rate
 * and the 44.1 kHz model domain.
 *
 * Same algorithm as [PolyphaseResampler] (Blackman-windowed sinc, 32 taps,
 * 512 phases + linear interpolation, row normalization), but generalized from a
 * fixed 2 channels to any N, with weight computation hoisted out of the channel
 * loop (each tap's weight is computed once and reused for all channels). It is a
 * separate class so the stereo path's [PolyphaseResampler] stays untouched; the
 * processor only uses this class when `channels > 2`.
 *
 * Stateful: input history and fractional phase persist across calls, `process` input
 * can be chunked, [finish] feeds zeros and emits the tail at end of stream, and
 * [reset] clears the state (seek/flush/track change).
 */
internal class StarryMaskResampler(
    private val inputRate: Int,
    private val outputRate: Int,
    val channels: Int,
) {
    /** Number of input frames fed so far (including zeros appended by [finish]). */
    private var inputAbs = 0L

    /** Number of output frames produced so far. */
    private var outputAbs = 0L

    /** Input-history ring buffer: only the most recent [TAPS] frames are needed. */
    private val history = FloatArray(TAPS * channels)
    private var historyStart = 0
    private var historyLen = 0
    private var historyAbsStart = 0L

    private val ratio = inputRate.toDouble() / outputRate.toDouble()

    /** [phase][tap] coefficient table; phase quantizes the fractional input position. */
    private val table = Array(PHASES + 1) { FloatArray(TAPS) }

    // Must stay after all properties: Kotlin initializes in declaration order, so
    // history/table must already exist when init uses them.
    init {
        require(inputRate > 0 && outputRate > 0) { "rates must be positive" }
        require(channels > 0) { "channels must be positive, got $channels" }
        buildTable()
        primeHistory()
    }

    /**
     * Consume [frames] input frames, write at most `output.size / channels` output
     * frames, and return the number actually written.
     * Output may be fewer frames than input (downsampling) or more (upsampling);
     * input that did not produce output stays in the history, and callers do not need
     * to align block boundaries.
     */
    fun process(input: FloatArray, frames: Int, output: FloatArray): Int {
        require(frames >= 0) { "frames must be non-negative, got $frames" }
        require(input.size >= frames * channels) { "input too small: ${input.size} < ${frames * channels}" }
        val capacity = output.size / channels
        var consumed = 0
        var produced = 0
        while (produced < capacity) {
            val position = outputAbs * ratio
            val base = floor(position).toLong()
            val lastNeeded = base + HALF
            while (inputAbs <= lastNeeded && consumed < frames) {
                append(input, consumed * channels)
                consumed++
                inputAbs++
            }
            if (inputAbs <= lastNeeded) break
            if (base - HALF + 1 < historyAbsStart) {
                // The output position fell outside the input history (upstream fed too
                // much at once or just reset): emit silence for this frame and advance the
                // output cursor.
                Arrays.fill(output, produced * channels, produced * channels + channels, 0f)
                produced++
                outputAbs++
                continue
            }
            interpolate(position, base, output, produced * channels)
            produced++
            outputAbs++
        }
        // Input that did not produce output must still enter the history: fractional
        // phase and continuity with later blocks depend on it.
        while (consumed < frames) {
            append(input, consumed * channels)
            consumed++
            inputAbs++
        }
        return produced
    }

    /**
     * Emit the filter tail at end of stream: fill up to `floor(inputFrames * out/in)`
     * frames, feeding zeros for the extra input. Without this call, the end of a
     * segment would lose a few samples (the sinc kernel needs "future" input).
     */
    fun finish(output: FloatArray): Int {
        val expected = floor(inputAbs.toDouble() * outputRate / inputRate).toLong()
        val capacity = output.size / channels
        var produced = 0
        while (outputAbs < expected && produced < capacity) {
            val position = outputAbs * ratio
            val base = floor(position).toLong()
            val lastNeeded = base + HALF
            while (inputAbs <= lastNeeded) {
                appendZeros()
                inputAbs++
            }
            if (base - HALF + 1 < historyAbsStart) {
                Arrays.fill(output, produced * channels, produced * channels + channels, 0f)
                produced++
                outputAbs++
                continue
            }
            interpolate(position, base, output, produced * channels)
            produced++
            outputAbs++
        }
        return produced
    }

    fun reset() {
        inputAbs = 0L
        outputAbs = 0L
        primeHistory()
    }

    /**
     * Pre-fill the history buffer with [TAPS] frames of zeros (absolute positions
     * -TAPS ... -1), matching the real playback semantics of "starting from silence".
     */
    private fun primeHistory() {
        Arrays.fill(history, 0f)
        historyStart = 0
        historyLen = TAPS
        historyAbsStart = -TAPS.toLong()
    }

    private fun append(input: FloatArray, inputBase: Int) {
        if (historyLen == TAPS) {
            historyStart = (historyStart + 1) % TAPS
            historyAbsStart++
            historyLen--
        }
        val slot = (historyStart + historyLen) % TAPS
        val dst = slot * channels
        for (channel in 0 until channels) {
            history[dst + channel] = input[inputBase + channel]
        }
        historyLen++
    }

    private fun appendZeros() {
        if (historyLen == TAPS) {
            historyStart = (historyStart + 1) % TAPS
            historyAbsStart++
            historyLen--
        }
        val slot = (historyStart + historyLen) % TAPS
        val dst = slot * channels
        Arrays.fill(history, dst, dst + channels, 0f)
        historyLen++
    }

    private fun interpolate(position: Double, base: Long, output: FloatArray, outBase: Int) {
        val fraction = (position - base).toFloat()
        val scaled = fraction * PHASES
        var phase = scaled.toInt()
        if (phase < 0) phase = 0
        if (phase >= PHASES) phase = PHASES - 1
        val blend = scaled - phase
        val current = table[phase]
        val next = table[phase + 1]

        // Same weights as PolyphaseResampler; here each tap's weight is computed once and then applied to all channels.
        val firstAbsolute = base - HALF + 1
        var slot = ((historyStart + (firstAbsolute - historyAbsStart)) % TAPS).toInt()
        if (slot < 0) slot += TAPS
        for (channel in 0 until channels) {
            output[outBase + channel] = 0f
        }
        val hist = history
        val ch = channels
        for (tap in 0 until TAPS) {
            val weight = current[tap] + (next[tap] - current[tap]) * blend
            val src = slot * ch
            for (channel in 0 until ch) {
                output[outBase + channel] += hist[src + channel] * weight
            }
            slot++
            if (slot == TAPS) slot = 0
        }
    }

    private fun buildTable() {
        // Upsampling cuts off at the input Nyquist, downsampling at the output Nyquist: neither direction aliases.
        val cutoff = minOf(1.0, outputRate.toDouble() / inputRate.toDouble())
        for (phase in 0..PHASES) {
            val fraction = phase.toDouble() / PHASES
            val row = table[phase]
            var sum = 0.0
            for (tap in 0 until TAPS) {
                // Fractional distance from the input sample for tap `tap` to the interpolation point.
                val offset = fraction + (HALF - 1) - tap
                val window = if (abs(offset) <= HALF) {
                    0.42 + 0.5 * cos(PI * offset / HALF) + 0.08 * cos(2 * PI * offset / HALF)
                } else {
                    0.0
                }
                val argument = offset * cutoff * PI
                val sinc = if (abs(argument) < 1e-9) 1.0 else sin(argument) / argument
                val weight = cutoff * sinc * window
                row[tap] = weight.toFloat()
                sum += weight
            }
            if (sum != 0.0) {
                for (tap in 0 until TAPS) row[tap] = (row[tap] / sum).toFloat()
            }
        }
    }

    private companion object {
        const val TAPS = 32
        const val HALF = TAPS / 2

        /** Phase quantization: 512 steps plus linear interpolation; phase error < 0.02 sample at 44.1 kHz. */
        const val PHASES = 512
    }
}
