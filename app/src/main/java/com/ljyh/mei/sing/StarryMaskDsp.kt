package com.ljyh.mei.sing

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * StarryStream v1 的杜比全景声（多声道）人声掩码阶段。
 *
 * 模型只吃 44.1 kHz 立体声；E-AC-3 JOC 解码出的 7.1.4（12 声道）PCM 先逐声道重采样进
 * 44.1 kHz 模型域（[StarryMaskResampler]），再把 BS.775 立体声下混（[StarryMaskDownmix]）
 * 送给 [StarryStreamDsp]/[StarryStreamModel]。模型返回的 `vocals_stft` 与延迟对齐的立体声
 * 输入 STFT 一起推出每 bin/帧一个标量 mask，原生侧把同一个 mask 套用到**每个**声道的
 * STFT 上再做 iSTFT/重叠相加：得到每个声道的人声分量，混音时按强度减掉，空间布局不变。
 *
 * 网格与 [StarryStreamDsp] 完全一致：44.1 kHz、FFT 4096、hop 1024、每块 2048 帧（2 帧）、
 * 周期 Hann、ortho FFT；模型输出块对应歌曲绝对位置 `[start - 6144, start - 4096)`
 * （iSTFT 3072 + 模型 3 帧前瞻 3072），与立体声路径的 [StarryStreamDsp.LATENCY_SAMPLES] 一致。
 * 调用方把 `out` 写在 stem ring 的 `start - 6144` 位置即可，与立体声路径相同。
 *
 * 声道顺序沿用 Android/Dolby 解码器惯例：FL, FR, FC, LFE, BL, BR, SL, SR, TFL, TFR, TBL, TBR；
 * 任意 ≥2 声道都走同一条 mask 链路（2 声道仍建议保留现有立体声直通路径）。
 */
internal class StarryMaskDsp(val channels: Int) : AutoCloseable {
    private var handle: Long = if (channels >= 2) nativeCreate(channels) else 0L

    init {
        require(channels >= 2) { "StarryMaskDsp requires at least 2 channels, got $channels" }
        require(handle != 0L) { "StarryMaskDsp nativeCreate failed (channels=$channels)" }
    }

    /** seek / flush / 重新 arm 时清零输入历史、下混历史与重叠相加尾部。 */
    fun reset() {
        val h = handle
        if (h != 0L) nativeReset(h)
    }

    /**
     * 处理一块 44.1 kHz 多声道 PCM，输出 `[start - 6144, start - 4096)` 区间每个声道的人声分量。
     *
     * @param pcm 交织多声道 PCM，长度至少 `BLOCK * channels`，对应当前块 `[start, start + BLOCK)`。
     * @param downmix 同一块的立体声下混（送进 [StarryStreamDsp.analyze] 的那份），长度至少 `BLOCK * 2`。
     * @param vocalsStft 模型输出张量 `[TENSOR_SIZE]`，布局 `((plane * BINS + bin) * FRAMES + frame)`，
     *                   plane = L.real, L.imag, R.real, R.imag。
     * @param out 交织多声道人声分量，长度至少 `BLOCK * channels`，写到 stem ring 的 `start - 6144`。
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
        /** 与 StarryStream v1 一致：44.1 kHz、FFT 4096/hop 1024、每块 2048 帧。 */
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val STEREO_CHANNELS = 2
        const val BLOCK = 2_048
        const val FRAMES = 2
        const val BINS = 2_049

        /** 歌曲时间轴上的延迟拆分，便于处理器与文档对齐：3072 iSTFT + 3072 模型前瞻 = 6144。 */
        const val STFT_DELAY = 3_072
        const val LOOKAHEAD = 3_072
        const val MODEL_DELAY = 6_144
        const val TENSOR_SIZE = 4 * BINS * FRAMES

        /** 与处理器 MAX_CHANNELS 对齐（Atmos 7.1.4 是 12 声道，留余量到 16）。 */
        const val MAX_CHANNELS = 16

        init {
            System.loadLibrary("starry_mask_dsp")
        }
    }
}

/**
 * 多声道 → 立体声下混（BS.775），只给模型看。
 *
 * 与旧 KaraokeVocalProcessor.downmixBlockLocked、LocalAudioDecoder 的 BS.775 下混保持同一组权重：
 * 中置 −3 dB、环绕 −6 dB、高度 −9 dB，LFE 不进下混，整体再乘 0.5 让模型看到的电平接近普通立体声。
 * 声道顺序按 Android/Dolby 解码器惯例：FL, FR, FC, LFE, BL, BR, [SL, SR], [TFL, TFR, TBL, TBR]。
 * 对任意 ≥2 声道都按同一规则工作；5.1/7.1/7.1.4 之外的非常规布局退化为同一映射。
 */
internal object StarryMaskDownmix {
    const val STEREO_CHANNELS = 2
    const val CENTER_WEIGHT = 0.707f
    const val SURROUND_WEIGHT = 0.5f
    const val HEIGHT_WEIGHT = 0.35f
    const val DOWNMIX_SCALE = 0.5f

    /** 把 `frames` 帧交织多声道 `pcm` 下混成交织立体声 `out`（长度至少 `frames * 2`）。 */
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
                    3 -> Unit // LFE 不参与下混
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
 * N 声道版多相重采样器（交织多声道 float），用于多声道流在设备采样率与 44.1 kHz 模型域之间双向转换。
 *
 * 算法与 [PolyphaseResampler] 相同（Blackman 窗 sinc、32 抽头、512 相位 + 线性插值、行归一化），
 * 只是把声道数从固定 2 推广到任意 N，并把权重计算提到声道循环外（每个抽头算一次权重，复用给所有声道）。
 * 独立成类是为了让立体声路径的 [PolyphaseResampler] 完全不动；处理器只在 `channels > 2` 时使用本类。
 *
 * 有状态：跨调用保留输入历史与小数相位，`process` 的输入可分块；[finish] 在流结束补零吐出尾巴；
 * [reset] 清空状态（seek/flush/换歌）。
 */
internal class StarryMaskResampler(
    private val inputRate: Int,
    private val outputRate: Int,
    val channels: Int,
) {
    /** 已喂入的输入帧数（含 [finish] 补的零）。 */
    private var inputAbs = 0L

    /** 已产出的输出帧数。 */
    private var outputAbs = 0L

    /** 输入历史环形缓冲：只需要最近 [TAPS] 帧。 */
    private val history = FloatArray(TAPS * channels)
    private var historyStart = 0
    private var historyLen = 0
    private var historyAbsStart = 0L

    private val ratio = inputRate.toDouble() / outputRate.toDouble()

    /** [phase][tap] 系数表；相位是小数输入位置的量化。 */
    private val table = Array(PHASES + 1) { FloatArray(TAPS) }

    // 必须放在所有属性之后：Kotlin 按声明顺序初始化，init 里用到 history/table 时它们得已经就绪。
    init {
        require(inputRate > 0 && outputRate > 0) { "rates must be positive" }
        require(channels > 0) { "channels must be positive, got $channels" }
        buildTable()
        primeHistory()
    }

    /**
     * 消费 [frames] 帧输入，写出最多 `output.size / channels` 帧输出，返回实际写出的帧数。
     * 输出可能少于输入（降采样）或多于输入（升采样）；没算到输出的输入留在历史里，
     * 调用方不需要对齐块边界。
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
                // 输出位置落到输入历史之外（上游一次喂太多或刚刚 reset）：该帧出静音并追上输出游标。
                Arrays.fill(output, produced * channels, produced * channels + channels, 0f)
                produced++
                outputAbs++
                continue
            }
            interpolate(position, base, output, produced * channels)
            produced++
            outputAbs++
        }
        // 没算到输出的输入也要进历史：小数相位与后续块的连续性靠它。
        while (consumed < frames) {
            append(input, consumed * channels)
            consumed++
            inputAbs++
        }
        return produced
    }

    /**
     * 流结束时把滤波器尾巴吐出来：补齐到 `floor(inputFrames * out/in)` 帧，多出来的部分喂零。
     * 不调用它，一段音频的末尾会少掉几个样本（sinc 核需要“未来”的输入）。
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

    /** 历史缓冲先填满 [TAPS] 帧零（绝对位置 -TAPS … -1），与真实播放“从静音开始”一致。 */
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

        // 与 PolyphaseResampler 同一套权重；这里每个抽头只算一次权重，再套用到所有声道。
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
        // 升采样时截止在输入奈奎斯特，降采样时压到输出奈奎斯特：两个方向都不混叠。
        val cutoff = minOf(1.0, outputRate.toDouble() / inputRate.toDouble())
        for (phase in 0..PHASES) {
            val fraction = phase.toDouble() / PHASES
            val row = table[phase]
            var sum = 0.0
            for (tap in 0 until TAPS) {
                // 抽头 tap 对应的输入样本离插值点的小数距离。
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

        /** 相位量化级数：512 级 + 线性插值，44.1 kHz 下相位误差 < 0.02 个样本。 */
        const val PHASES = 512
    }
}
