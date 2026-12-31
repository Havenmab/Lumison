package com.ljyh.mei.sing

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Rational-ratio, windowed-sinc resampler (interleaved stereo float).
 *
 * Why it exists: StarryStream only accepts 44.1 kHz, while the playback pipeline
 * usually runs at the source sample rate (Apple Music catalog is mostly 44.1 kHz;
 * lossless also includes 48/96/192). A pair of stateful resamplers absorbs this
 * inside the processor, so the AudioProcessor output format **always equals the
 * input format** and Media3 never needs to rebuild the sink: the format does not
 * change, and resampling happens here.
 *
 * Implementation notes:
 * - Windowed sinc (Blackman window) plus a phase table. Each output sample falls
 *   between two input samples and uses a 32-tap sinc kernel for fractional-delay
 *   interpolation; phase is quantized into [PHASES] steps with linear interpolation
 *   between adjacent phases.
 * - Each coefficient row is normalized to 1: DC gain stays exactly 1, so long
 *   playback does not accumulate level drift.
 * - For downsampling, the cutoff is lowered to the output Nyquist
 *   (`cutoff = out/in`) to avoid aliasing on 96/192 kHz sources.
 * - Stateful: input history and fractional phase persist across calls, so `process`
 *   input can be split into arbitrary chunks.
 */
internal class PolyphaseResampler(
    private val inputRate: Int,
    private val outputRate: Int,
) {
    /** Number of input frames fed so far (including zeros appended by [finish]). */
    private var inputAbs = 0L

    /** Number of output frames produced so far. */
    private var outputAbs = 0L

    /** Input-history ring buffer: only the most recent [TAPS] frames are needed. */
    private val history = FloatArray(TAPS * CHANNELS)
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
        buildTable()
        primeHistory()
    }

    /**
     * Consume [frames] input frames, write at most `output.size / 2` output frames,
     * and return the number actually written.
     *
     * Output may be fewer frames than input (downsampling) or more (upsampling).
     * Input that cannot be fully written stays in the history and is consumed on the
     * next call: callers do not need to align block boundaries.
     */
    fun process(input: FloatArray, frames: Int, output: FloatArray): Int {
        val capacity = output.size / CHANNELS
        var consumed = 0
        var produced = 0
        while (produced < capacity) {
            val position = outputAbs * ratio
            val base = floor(position).toLong()
            val lastNeeded = base + HALF
            while (inputAbs <= lastNeeded && consumed < frames) {
                append(input[consumed * CHANNELS], input[consumed * CHANNELS + 1])
                consumed++
                inputAbs++
            }
            if (inputAbs <= lastNeeded) break
            if (base - HALF + 1 < historyAbsStart) {
                // The output position fell outside the input history (upstream fed too much
                // at once, or just reset): no samples are available for this frame, so emit
                // silence and advance the output cursor. This used to read past history and
                // crashed on 96 kHz tracks.
                output[produced * CHANNELS] = 0f
                output[produced * CHANNELS + 1] = 0f
                produced++
                outputAbs++
                continue
            }
            interpolate(position, base, output, produced)
            produced++
            outputAbs++
        }
        // Input that did not produce output must still enter the history: fractional
        // phase and continuity with later blocks depend on it.
        while (consumed < frames) {
            append(input[consumed * CHANNELS], input[consumed * CHANNELS + 1])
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
        val capacity = output.size / CHANNELS
        var produced = 0
        while (outputAbs < expected && produced < capacity) {
            val position = outputAbs * ratio
            val base = floor(position).toLong()
            val lastNeeded = base + HALF
            while (inputAbs <= lastNeeded) {
                append(0f, 0f)
                inputAbs++
            }
            if (base - HALF + 1 < historyAbsStart) {
                output[produced * CHANNELS] = 0f
                output[produced * CHANNELS + 1] = 0f
                produced++
                outputAbs++
                continue
            }
            interpolate(position, base, output, produced)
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
     * -TAPS ... -1).
     *
     * The interpolation point of the first output sample needs to "see" negative
     * input indices; treating those positions as silent preamble to the digital stream
     * both avoids out-of-bounds access and matches the real playback semantics of
     * "starting from silence".
     */
    private fun primeHistory() {
        java.util.Arrays.fill(history, 0f)
        historyStart = 0
        historyLen = TAPS
        historyAbsStart = -TAPS.toLong()
    }

    private fun append(left: Float, right: Float) {
        if (historyLen == TAPS) {
            historyStart = (historyStart + 1) % TAPS
            historyAbsStart++
            historyLen--
        }
        val slot = (historyStart + historyLen) % TAPS
        history[slot * CHANNELS] = left
        history[slot * CHANNELS + 1] = right
        historyLen++
    }

    private fun interpolate(position: Double, base: Long, output: FloatArray, index: Int) {
        val fraction = (position - base).toFloat()
        val scaled = fraction * PHASES
        var phase = scaled.toInt()
        if (phase < 0) phase = 0
        if (phase >= PHASES) phase = PHASES - 1
        val blend = scaled - phase
        val current = table[phase]
        val next = table[phase + 1]

        var left = 0f
        var right = 0f
        val firstAbsolute = base - HALF + 1
        var slot = (historyStart + (firstAbsolute - historyAbsStart).toInt()).mod(TAPS)
        for (tap in 0 until TAPS) {
            val weight = current[tap] + (next[tap] - current[tap]) * blend
            left += history[slot * CHANNELS] * weight
            right += history[slot * CHANNELS + 1] * weight
            slot++
            if (slot == TAPS) slot = 0
        }
        output[index * CHANNELS] = left
        output[index * CHANNELS + 1] = right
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
        const val CHANNELS = 2
        const val TAPS = 32
        const val HALF = TAPS / 2

        /** Phase quantization: 512 steps plus linear interpolation; phase error < 0.02 sample at 44.1 kHz. */
        const val PHASES = 512
    }
}
