package com.ljyh.mei.sing

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import timber.log.Timber

/** 唱歌（人声分离）的设置快照。level 是"人声保留比例"：1 = 原声，0 = 只剩伴奏。 */
internal data class KaraokeSettings(
    val enabled: Boolean = false,
    val level: Float = DEFAULT_LEVEL,
) {
    companion object {
        const val DEFAULT_LEVEL = 1f

        /** 滑块视觉上的最低位置（约 6.4%）。音频侧把"到底"当成 0，见 vocalGainFor。 */
        const val MIN_LEVEL = 10f / 156f
    }
}

/**
 * StarryStream v1 实时人声分离，常驻在 Media3 的 AudioProcessor 链里。
 *
 * 模型是 44.1 kHz 立体声、每步 2048 样本（2 帧 STFT，hop 1024）、9 个显式循环状态；
 * native STFT/iSTFT 走 kissfft（[StarryStreamDsp]），推理走 LiteRT/TFLite（[StarryStreamModel]）。
 *
 * 处理策略沿用之前实时唱歌管线的约束：
 *
 * 1. **输出格式永远等于输入格式**。模型吃 44.1 kHz：立体声路径的其它采样率由 [PolyphaseResampler]
 *    在内部双向重采样；多声道（Dolby Atmos，2..16 声道）由 [StarryMaskResampler] 逐声道双向重采样，
 *    再用 BS.775 立体声下混喂模型，并把 [StarryMaskDsp] 算出的标量 mask 套到每个声道；
 *    而不是把输出报成 44.1 kHz 交给 Media3（避免 sink 重建导致的硬停顿）。
 * 2. **推理在独立线程**。queueInput 只做"把输入压进 ring + 取出已经算好的帧"；
 *    一块 2048 帧（46.44 ms）的推理压在播放线程上会掉帧。
 * 3. **块间天然连续**。[StarryStreamDsp] 自带 3072 样本分析历史与重叠相加尾部，相邻块无缝衔接。
 *    混音用 `in - (1-level) * vocal`：level=1 时逐样本等于原声，开关与强度变化只是增益变化。
 * 4. **只输出人声轨已经算到的帧**。读取游标上限是 `min(已写入原声, 人声轨已就绪)`，
 *    等不到就先少给 sink 一点数据；只有模型持续落后 [STARVE_LIMIT_MS] 才退回原声。
 * 5. **跟不上就淡出到原声**，重新进入分离时用 [WET_FADE_FRAMES] 淡入。
 * 6. **关闭后不回退到直通**。同一条流里一旦分离过就继续走"延迟 + 增益"路径（level 拉回 1
 *    等于逐样本原声），只有 flush（seek/换歌/换格式）才回到直通。
 * 7. 支持 2..16 声道：2 声道保持既有立体声路径；>2 声道（Atmos 7.1.4=12 声道）走多声道 mask 路径。
 *    格式/声道/采样率不受支持时仍在 [onConfigure] 整段旁路。
 */
@UnstableApi
internal class KaraokeVocalProcessor(
    private val settings: () -> KaraokeSettings,
    private val modelProvider: () -> File,
) : BaseAudioProcessor() {

    // ---- 配置：onConfigure 决定 ----
    private var encoder = C.ENCODING_PCM_16BIT
    private var inputRate = StarryStreamDsp.SAMPLE_RATE
    private var frameBytes = CHANNELS * Short.SIZE_BYTES

    // ---- 模型采样率（44.1 kHz）域的引擎状态：全部由 lock 保护 ----
    private val lock = ReentrantLock()
    private val work = lock.newCondition()
    private val inferenceLock = ReentrantLock(true)

    private var inRing = FloatArray(RING_FRAMES * CHANNELS)
    private var stemRing = FloatArray(RING_FRAMES * CHANNELS)
    private var inWrite = 0L
    private var inProcessed = 0L
    private var stemReadyEnd = 0L
    private var outRead = 0L
    private var generation = 0L

    @Volatile private var running = false
    @Volatile private var active = false
    @Volatile private var engaged = false
    @Volatile private var endOfStream = false

    /** 人声轨是否已经和读取游标对上：false 时输出原声，等 worker 从 `outRead` 重新对齐。 */
    @Volatile private var stemArmed = false
    private var armRequested = false
    private var worker: Thread? = null

    private var dsp: StarryStreamDsp? = null
    private var model: StarryStreamModel? = null
    @Volatile private var engineLoading = false
    @Volatile private var engineFailed = false

    /** 设备采样率下的帧计数：进多少吐多少，长曲不漂。 */
    private var sourceFrames = 0L
    private var outputFrames = 0L

    // 立体声路径（channels == 2）：PolyphaseResampler；多声道路径（channels > 2）：StarryMaskResampler。
    private var down: PolyphaseResampler? = null
    private var up: PolyphaseResampler? = null
    private var downMulti: StarryMaskResampler? = null
    private var upMulti: StarryMaskResampler? = null

    /** 多声道 mask 阶段（channels > 2 时创建；立体声路径为 null）。 */
    private var maskDsp: StarryMaskDsp? = null
    /** 多声道块 → 立体声下混（44.1 kHz 模型域），每块由 StarryMaskDownmix.block 填充。 */
    private var downmix = FloatArray(StarryStreamDsp.BLOCK * 2)

    private var gain = 1f
    private var wetFadeStart = Long.MIN_VALUE

    // ---- 播放线程独占的缓冲 ----
    private var source = FloatArray(0)
    private var bufModel = FloatArray(0)
    private var devMix = FloatArray(0)

    /** 当前流的声道数：2 = 立体声直通模型；>2 = Dolby Atmos 等多声道 PCM（2..MAX_CHANNELS）。 */
    private var channels = CHANNELS

    /** ring 的帧容量与帧掩码（ringFrames 必须是 2 的幂；ring 是 44.1 kHz 模型域，索引按帧计）。 */
    private var ringFrames = RING_FRAMES
    private var ringFrameMask = (RING_FRAMES - 1).toLong()

    /**
     * ring 槽位基址：帧位置 -> 该帧首声道的下标。
     * 不能用 `(ringFrames*channels-1)` 当掩码（12 声道时不是 2 的幂，旧 Atmos 实现的隐患）。
     */
    private fun ringBase(position: Long): Int = ((position and ringFrameMask) * channels).toInt()

    /** 单次最多输出帧数：多声道用较小的 [MULTICHANNEL_OUT_FRAMES]，避免 12 声道大缓冲。 */
    private fun outCapFrames(): Int = if (channels > CHANNELS) MULTICHANNEL_OUT_FRAMES else MAX_OUT_FRAMES

    /** 清空 ring 积压的阈值：多声道 ring 是 2^17（2.97 s），4 s 阈值永远不可达，改用 ring 的一半。 */
    private val drainThreshold: Long get() = if (channels > CHANNELS) ringFrames / 2L else DRAIN_THRESHOLD_FRAMES

    private var mixModel = FloatArray(MAX_OUT_FRAMES * CHANNELS)
    private var block = FloatArray(StarryStreamDsp.BLOCK * CHANNELS)
    private var vocal = FloatArray(StarryStreamDsp.BLOCK * CHANNELS)
    private val spectralIn = FloatArray(StarryStreamDsp.INPUT_SIZE)
    private val spectralOut = FloatArray(StarryStreamDsp.OUTPUT_SIZE)

    private var eosTail: ByteBuffer? = null

    /** 等不到人声轨的起始时刻（lock 保护）：超过 [STARVE_LIMIT_MS] 才退回原声。 */
    private var starveSinceMs = 0L

    /** 最近一次 arm 的时刻/读取位置/块数：首个分词块就绪前给更宽的 starve 宽限，并用于打点。 */
    private var armAtMs = 0L
    private var armRead = 0L
    private var armBlocks = 0
    private var firstStemsLogged = false

    /** 上一次 flush/configure 的时刻，用来量"多久之后才重新有输出"（诊断开关延迟）。 */
    private var flushAtMs = 0L
    private var outputLogged = true

    /**
     * 切换遮掩：开关时要 flush 掉 AudioTrack 里已排队的音频，而 seek 之后解码器往往从更早的
     * sync/segment 位置重新起播，那一小段会被重放一遍。这里用一段静音把它盖住，随后淡入，
     * 听感是"一个很短的停顿"，而不是"同一句话说了两遍"。
     */
    @Volatile private var maskRequested = false
    private var maskFrames = 0L
    private var entryFadeFrames = 0L

    // ---- 诊断 ----
    @Volatile private var inferenceNanos = 0L
    @Volatile private var inferenceBlocks = 0L
    @Volatile private var dryFrames = 0L

    /** 人声估计与输入的能量累计，用来算"模型在这段素材上找到了多少人声"。 */
    @Volatile private var vocalEnergyAccumulator = 0.0
    @Volatile private var inputEnergyAccumulator = 0.0

    // ---- 输出连续性诊断：定位"偶尔卡一下 + 爆音"到底出在哪一步 ----
    @Volatile private var emptyOutputCalls = 0L
    @Volatile private var trimmedCalls = 0L
    @Volatile private var dryReentries = 0L
    @Volatile private var minReadableFrames = Long.MAX_VALUE
    @Volatile private var flowWindowStartMs = 0L

    // ---- 流控/背压诊断：定位"加速/追赶"是否来自 ring 溢出丢帧或 starve 回退 ----
    @Volatile private var ringDropCalls = 0L
    @Volatile private var ringDropFrames = 0L
    @Volatile private var starveFires = 0L
    @Volatile private var backpressureCalls = 0L
    private var windowBackpressureCalls = 0L
    private var maxBacklogFrames = 0L

    /**
     * 预加载模型：拨开关时先调一次，把资产复制 + LiteRT 会话建立挪到用户开始听之前，
     * 免得第一次开启时先安静一大截。
     */
    fun preload() {
        ensureEngineAsync()
    }

    /**
     * 请一次切换遮掩：开关时由播放服务在 seek 之前调用，flush 之后先出 [MASK_MS] 毫秒静音，
     * 再 [ENTRY_FADE_MS] 毫秒淡入，用来盖掉 seek 重解码导致的那一小段重放。
     */
    fun requestSwitchMask() {
        maskRequested = true
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val inputChannels = inputAudioFormat.channelCount
        val multichannel = inputChannels > CHANNELS
        val supported = inputChannels in CHANNELS..MAX_CHANNELS &&
            (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
                inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) &&
            inputAudioFormat.sampleRate in MIN_RATE..MAX_RATE
        if (!supported) {
            // 仅不支持编码/采样率或声道数超出 2..MAX_CHANNELS 时整段旁路；多声道（Atmos）已支持。
            Timber.tag(TAG).d(
                "karaoke bypassed: %d Hz %d ch enc=%d (StarryStream supports 2..%d ch, 8k..192k)",
                inputAudioFormat.sampleRate,
                inputChannels,
                inputAudioFormat.encoding,
                MAX_CHANNELS,
            )
            closeMaskDsp()
            down = null
            up = null
            downMulti = null
            upMulti = null
            releaseEngine()
            return AudioProcessor.AudioFormat.NOT_SET
        }
        encoder = inputAudioFormat.encoding
        inputRate = inputAudioFormat.sampleRate
        channels = inputChannels
        ringFrames = if (multichannel) MULTICHANNEL_RING_FRAMES else RING_FRAMES
        ringFrameMask = (ringFrames - 1).toLong()
        frameBytes = channels * if (encoder == C.ENCODING_PCM_FLOAT) Float.SIZE_BYTES else Short.SIZE_BYTES
        // 换了格式/换了曲目：允许重新尝试加载模型。
        engineFailed = false
        try {
            inRing = FloatArray(ringFrames * channels)
            stemRing = FloatArray(ringFrames * channels)
            mixModel = FloatArray(MAX_OUT_FRAMES * channels)
            block = FloatArray(StarryStreamDsp.BLOCK * channels)
            vocal = FloatArray(StarryStreamDsp.BLOCK * channels)
            downmix = FloatArray(StarryStreamDsp.BLOCK * 2)
            down = null
            up = null
            downMulti = null
            upMulti = null
            if (inputRate != StarryStreamDsp.SAMPLE_RATE) {
                if (multichannel) {
                    downMulti = StarryMaskResampler(inputRate, StarryStreamDsp.SAMPLE_RATE, channels)
                    upMulti = StarryMaskResampler(StarryStreamDsp.SAMPLE_RATE, inputRate, channels)
                } else {
                    down = PolyphaseResampler(inputRate, StarryStreamDsp.SAMPLE_RATE)
                    up = PolyphaseResampler(StarryStreamDsp.SAMPLE_RATE, inputRate)
                }
            }
            // 多声道 mask 阶段：锁外建新实例，再在推理锁内切换并释放旧实例（worker 只在推理锁内使用 maskDsp）。
            val newMask = if (multichannel) StarryMaskDsp(channels) else null
            inferenceLock.withLock {
                val previousMask = maskDsp
                maskDsp = newMask
                previousMask?.let { closeQuietly { it.close() } }
            }
            resetStreamState()
        } catch (error: Throwable) {
            // onConfigure 抛异常会让 ExoPlayer 直接报播放错误：唱歌出问题绝不能拖垮播放。
            Timber.tag(TAG).e(error, "karaoke configure failed; bypassing")
            closeMaskDsp()
            down = null
            up = null
            downMulti = null
            upMulti = null
            releaseEngine()
            return AudioProcessor.AudioFormat.NOT_SET
        }
        // 关键：原样返回输入格式。sink 因此永远不需要为唱歌重建。
        Timber.tag(TAG).d(
            "karaoke ready: %d Hz %d ch enc=%d (StarryStream mixed INT8, target %d Hz)",
            inputRate,
            channels,
            encoder,
            StarryStreamDsp.SAMPLE_RATE,
        )
        if (multichannel) {
            Timber.tag(TAG).d(
                "karaoke multichannel mask: %d ch, %s, downmix BS.775 stereo -> StarryStream; mask per channel",
                channels,
                if (inputRate == StarryStreamDsp.SAMPLE_RATE) {
                    "no resample"
                } else {
                    "resample $inputRate->${StarryStreamDsp.SAMPLE_RATE}->$inputRate"
                },
            )
        }
        return AudioProcessor.AudioFormat(inputRate, channels, encoder)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val framesIn = inputBuffer.remaining() / frameBytes
        if (framesIn <= 0) {
            inputBuffer.position(inputBuffer.limit())
            replaceOutputBuffer(0).flip()
            return
        }
        try {
            processInputBuffer(inputBuffer, framesIn)
        } catch (error: Throwable) {
            // 同样的理由：这里是播放线程，异常逃出去等于播放失败。降级成直通并记录一次。
            Timber.tag(TAG).e(error, "karaoke queueInput failed; falling back to pass-through")
            active = false
            engaged = false
            inputBuffer.position(inputBuffer.limit())
            replaceOutputBuffer(0).flip()
        }
    }

    private fun processInputBuffer(inputBuffer: ByteBuffer, framesIn: Int) {
        val state = settings()
        val wasActive = active
        active = state.enabled
        if (active) {
            engaged = true
            ensureEngineAsync()
            // 人声轨没对齐就请求重新对齐：首播、重新打开、换歌后都走这一条。
            lock.withLock {
                if (!stemArmed && !armRequested) {
                    armRequested = true
                    work.signalAll()
                }
                // 重新打开时从"原声"开始渐变，避免一上来就按目标强度切进湿声。
                if (!wasActive) {
                    gain = 1f
                    flushAtMs = SystemClock.elapsedRealtime()
                    outputLogged = false
                }
            }
        } else if (wasActive) {
            // 关掉推理后模型状态与音频时间轴就脱节了：下次打开必须重新对齐。
            lock.withLock { stemArmed = false }
        }
        if (active != wasActive) {
            Timber.tag(TAG).d(
                "karaoke: enabled=%s engaged=%s read=%d write=%d stem=%d",
                active, engaged, outRead, inWrite, stemReadyEnd,
            )
        }
        if (!engaged && maskFrames <= 0L && entryFadeFrames <= 0L) {
            // 本条流从没开过唱歌：逐字节直通，格式与长度都不动。
            copyThrough(inputBuffer)
            return
        }
        // 遮掩期间要能自己产出静音帧，所以走 ring 这条路（关闭状态下它等于原声直通）。
        engaged = true

        val ringUsedNow = inWrite - outRead
        val ringRoomNow = (ringFrames - ringUsedNow).coerceAtLeast(0L)
        // 立体声用 PolyphaseResampler，多声道用 StarryMaskResampler；两者在输入率 != 44.1k 时都要按模型帧估算。
        val resamplingDown = down != null || downMulti != null
        val nominalModelFrames = if (!resamplingDown) {
            framesIn.toLong()
        } else {
            (framesIn.toLong() * StarryStreamDsp.SAMPLE_RATE / inputRate).coerceAtLeast(1L)
        }
        // 背压：ring 积压到水位后不再消费输入（保留 inputBuffer.remaining 让 Media3 下一拍重试），
        // 同时下面仍从 ring 排出已就绪的人声轨，直到 backlog 排空。这样 Media3 的 sink 在无输出窗口
        // 不会把解码器结果无限灌进 ring，也就不会触发 pushInputLocked 的丢帧（丢帧=内容跳段/听感加速）。
        val acceptFrames = acceptedInputFrames(framesIn, nominalModelFrames, ringUsedNow, ringRoomNow)
        val backpressured = acceptFrames < framesIn
        if (backpressured) {
            backpressureCalls++
            windowBackpressureCalls++
        }
        var framesModel = 0
        val pushPcm: FloatArray?
        if (acceptFrames > 0) {
            val pcm = readInput(inputBuffer, acceptFrames)
            sourceFrames += acceptFrames
            val downsampler = down
            val downMultiSampler = downMulti
            when {
                downMultiSampler != null -> {
                    ensureBufModel(acceptFrames)
                    framesModel = downMultiSampler.process(pcm, acceptFrames, bufModel)
                    pushPcm = bufModel
                }
                downsampler != null -> {
                    ensureBufModel(acceptFrames)
                    framesModel = downsampler.process(pcm, acceptFrames, bufModel)
                    pushPcm = bufModel
                }
                else -> {
                    pushPcm = pcm
                    framesModel = acceptFrames
                }
            }
        } else {
            // 这次不消费输入（ring 满/到水位，或单帧不足以重采样）；输出只从已有 ring 读取。
            pushPcm = null
        }

        val framesOutModel: Int
        lock.withLock {
            if (framesModel > 0 && pushPcm != null) {
                pushInputLocked(pushPcm, framesModel)
            }
            // 只输出**人声轨已经算到**的帧。人声轨是每 46 ms 一整块（2048 帧）算出来的，
            // 而 sink 大约每 20–50 ms 来要一次数据；如果把可用的都一次抽干，下一次调用就会
            // 没有数据可给，听感就是"一跳一跳 + 恢复时爆音"。
            // 所以每次只吐"刚推进来的量"的 1.5 倍，靠 ring 里的积压吸收块边界；积压超过 4 秒
            // （暂停恢复/seek 之后）才放开快速排空。
            val limit = if (!active || !stemArmed) inWrite else minOf(inWrite, stemReadyEnd)
            var readable = limit - outRead
            if (readable <= 0L && active) {
                // 模型真的跟不上（正常一块 ~29 ms，留 250 ms 余量）：退回原声，别把 sink 饿死。
                val now = SystemClock.elapsedRealtime()
                if (starveSinceMs == 0L) starveSinceMs = now
                val waited = now - starveSinceMs
                // arm 后的第一个块至少要 4 个 2048 块（8192 帧）才产出人声轨；这段宽限期内
                // 先别按 250 ms 回退，否则新引擎冷启动会稳定误触发 starve（漏原声+空输出）。
                val armGrace = armAtMs != 0L && stemReadyEnd <= armRead
                val limitMs = if (armGrace) STARVE_ARM_LIMIT_MS else STARVE_LIMIT_MS
                if (waited >= limitMs) {
                    readable = inWrite - outRead
                    starveSinceMs = 0L
                    starveFires++
                    Timber.tag(TAG).d(
                        "karaoke starve: read=%d write=%d stemReady=%d backlog=%d waitedMs=%d armGrace=%s",
                        outRead,
                        inWrite,
                        stemReadyEnd,
                        inWrite - outRead,
                        waited,
                        armGrace,
                    )
                }
            } else {
                starveSinceMs = 0L
            }
            val hardCap = outCapFrames().toLong()
            // 一次最多只产出"这一拍真正能写进 sink 的量"，避免高解析度曲目重采样后
            // 多出来的处理结果被丢掉、输出游标和重采样器状态对不上。
            val budgetDev = (sourceFrames - outputFrames).coerceAtLeast(0L)
            val budgetModel = if (down == null && up == null && downMulti == null && upMulti == null) {
                budgetDev
            } else {
                budgetDev * StarryStreamDsp.SAMPLE_RATE / inputRate
            }
            val backlog = inWrite - outRead
            if (backlog > maxBacklogFrames) maxBacklogFrames = backlog
            // 背压时 framesModel 可能是 0 或部分值：用本拍应到输入量做基准，保证 backlog 排得动。
            val capBasis = maxOf(framesModel.toLong(), nominalModelFrames)
            val smoothCap = capBasis + capBasis / 2
            val cap = if (backlog > drainThreshold) hardCap else minOf(smoothCap, hardCap)
            val wanted = minOf(readable, cap, budgetModel).coerceAtLeast(0L).toInt()
            framesOutModel = wanted
            if (wanted > 0) {
                renderMixLocked(wanted)
                applyMaskLocked(wanted)
                outRead += wanted
            }
            if (wanted == 0) emptyOutputCalls++
            if (readable < minReadableFrames) minReadableFrames = readable
        }
        // 每秒一条：只在真的出现空输出/被截断/掉回原声时才打，用来定位"卡一下 + 爆音"。
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - flowWindowStartMs >= 1_000L) {
            flowWindowStartMs = nowMs
            if (emptyOutputCalls > 0L || trimmedCalls > 0L || dryReentries > 0L || windowBackpressureCalls > 0L) {
                val averageInferenceMs = if (inferenceBlocks > 0L) {
                    inferenceNanos / 1e6 / inferenceBlocks
                } else {
                    0.0
                }
                Timber.tag(TAG).d(
                    "karaoke flow: empty=%d trimmed=%d dryReentry=%d minReadable=%d backlog=%d procLag=%d stemLag=%d" +
                        " outRead=%d inWrite=%d stemReady=%d src=%d out=%d unemitted=%d drops=%d dropCalls=%d" +
                        " starve=%d backpressure=%d maxBacklog=%d inferMs=%.1f active=%s armed=%s",
                    emptyOutputCalls,
                    trimmedCalls,
                    dryReentries,
                    if (minReadableFrames == Long.MAX_VALUE) 0L else minReadableFrames,
                    inWrite - outRead,
                    inWrite - inProcessed,
                    inWrite - stemReadyEnd,
                    outRead,
                    inWrite,
                    stemReadyEnd,
                    sourceFrames,
                    outputFrames,
                    sourceFrames - outputFrames,
                    ringDropFrames,
                    ringDropCalls,
                    starveFires,
                    backpressureCalls,
                    maxBacklogFrames,
                    averageInferenceMs,
                    active,
                    stemArmed,
                )
                emptyOutputCalls = 0L
                trimmedCalls = 0L
                dryReentries = 0L
                minReadableFrames = Long.MAX_VALUE
                windowBackpressureCalls = 0L
                maxBacklogFrames = 0L
            }
        }
        if (framesOutModel == 0) {
            // 这一拍没有可输出的人声轨（在攒第一块，或模型恰好还没算完）：先不给 sink 数据，
            // AudioTrack 里的存量会盖过这几十毫秒，比塞原声好得多。
            replaceOutputBuffer(0).flip()
            return
        }
        if (!outputLogged) {
            outputLogged = true
            Timber.tag(TAG).d(
                "karaoke: output resumed %d ms after flush/configure",
                SystemClock.elapsedRealtime() - flushAtMs,
            )
        }

        val upsampler = up
        val upMultiSampler = upMulti
        val outPcm: FloatArray
        val produced: Int
        when {
            upMultiSampler != null -> {
                ensureDevMix(framesOutModel)
                produced = upMultiSampler.process(mixModel, framesOutModel, devMix)
                outPcm = devMix
            }
            upsampler != null -> {
                ensureDevMix(framesOutModel)
                produced = upsampler.process(mixModel, framesOutModel, devMix)
                outPcm = devMix
            }
            else -> {
                outPcm = mixModel
                produced = framesOutModel
            }
        }
        // 输出帧数不超过已消费的源帧数：累计不漂移，段的末尾也不会多吐。
        val allowed = minOf((sourceFrames - outputFrames).coerceAtLeast(0L), produced.toLong()).toInt()
        if (allowed < produced) trimmedCalls++
        writeOutput(outPcm, allowed)
        outputFrames += allowed
    }

    override fun onQueueEndOfStream() {
        if (!engaged) return
        val startedAtMs = SystemClock.elapsedRealtime()
        lock.withLock {
            endOfStream = true
            work.signalAll()
        }
        // 模型有 6144 样本的延迟，收尾要让它把最后几块算完，否则段尾会被截掉。
        val deadline = SystemClock.elapsedRealtime() + EOS_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val done = lock.withLock {
                !active || dsp == null || model == null ||
                    (channels > CHANNELS && maskDsp == null) ||
                    (inProcessed >= inWrite && stemReadyEnd >= inWrite)
            }
            if (done) break
            try {
                Thread.sleep(4L)
            } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        eosTail = buildTail()
        val tailFrames = eosTail?.let { it.remaining() / frameBytes } ?: 0
        Timber.tag(TAG).d(
            "karaoke eos: waitedMs=%d tailFrames=%d unemitted=%d drops=%d dropCalls=%d",
            SystemClock.elapsedRealtime() - startedAtMs,
            tailFrames,
            sourceFrames - outputFrames,
            ringDropFrames,
            ringDropCalls,
        )
    }

    override fun getOutput(): ByteBuffer {
        val tail = eosTail
        if (tail != null) {
            eosTail = null
            return tail
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = eosTail == null && super.isEnded()

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val wasEngaged = engaged
        val readBefore = outRead
        val writeBefore = inWrite
        val sourceBefore = sourceFrames
        val outputBefore = outputFrames
        val dropsBefore = ringDropFrames
        val dropCallsBefore = ringDropCalls
        val starveBefore = starveFires
        flushAtMs = SystemClock.elapsedRealtime()
        outputLogged = false
        Timber.tag(TAG).d(
            "karaoke: flush (engaged=%s, read=%d, write=%d, src=%d, out=%d, unemitted=%d, drops=%d, dropCalls=%d, starve=%d)",
            wasEngaged,
            readBefore,
            writeBefore,
            sourceBefore,
            outputBefore,
            sourceBefore - outputBefore,
            dropsBefore,
            dropCallsBefore,
            starveBefore,
        )
        lock.withLock {
            generation++
            engaged = false
            endOfStream = false
            inWrite = 0L
            inProcessed = 0L
            stemReadyEnd = 0L
            outRead = 0L
            sourceFrames = 0L
            outputFrames = 0L
            stemArmed = false
            armRequested = false
            starveSinceMs = 0L
            armAtMs = 0L
            armRead = 0L
            armBlocks = 0
            firstStemsLogged = false
            windowBackpressureCalls = 0L
            maxBacklogFrames = 0L
            gain = 1f
            wetFadeStart = Long.MIN_VALUE
            work.signalAll()
        }
        down?.reset()
        up?.reset()
        downMulti?.reset()
        upMulti?.reset()
        eosTail = null
        armMaskIfRequested()
        // 只有这里会和推理抢 dsp/model/maskDsp 的状态，用推理锁对齐。
        inferenceLock.withLock {
            if (wasEngaged) {
                dsp?.reset()
                model?.reset()
            }
            maskDsp?.reset()
        }
        if (wasEngaged) {
            Timber.tag(TAG).d("karaoke: flushed after engaged stream")
        }
    }

    override fun onReset() {
        val unemittedBefore = sourceFrames - outputFrames
        val dropsBefore = ringDropFrames
        val dropCallsBefore = ringDropCalls
        releaseEngine()
        closeMaskDsp()
        lock.withLock {
            generation++
            engaged = false
            active = false
            endOfStream = false
            inWrite = 0L
            inProcessed = 0L
            stemReadyEnd = 0L
            outRead = 0L
            sourceFrames = 0L
            outputFrames = 0L
            stemArmed = false
            armRequested = false
            starveSinceMs = 0L
            armAtMs = 0L
            armRead = 0L
            armBlocks = 0
            firstStemsLogged = false
            windowBackpressureCalls = 0L
            maxBacklogFrames = 0L
            gain = 1f
            wetFadeStart = Long.MIN_VALUE
        }
        down?.reset()
        up?.reset()
        downMulti?.reset()
        upMulti?.reset()
        downMulti = null
        upMulti = null
        eosTail = null
        if (unemittedBefore > 0L || dropsBefore > 0L || dropCallsBefore > 0L) {
            Timber.tag(TAG).d(
                "karaoke: reset unemitted=%d drops=%d dropCalls=%d",
                unemittedBefore,
                dropsBefore,
                dropCallsBefore,
            )
        }
    }

    // ------------------------------------------------------------------
    // 混音与 IO
    // ------------------------------------------------------------------

    /**
     * 从 [outRead] 起渲染 [frames] 帧模型采样率（44.1 kHz）输出。
     *
     * `out = in - (1 - level) * vocal`：level=1 时逐样本等于原声，所以强度/开关都只是增益变化。
     * 模型还没算到的位置输出原声；从"原声"重新进入"分离"时按 [WET_FADE_FRAMES] 淡入。
     */
    private fun renderMixLocked(frames: Int) {
        val target = vocalGainFor(settings().level)
        val step = 1f / GAIN_RAMP_FRAMES
        val canSeparate = active && stemArmed && dsp != null && model != null
        val stemEnd = stemReadyEnd
        val channelCount = channels
        var position = outRead
        var current = gain
        var dry = 0L
        for (index in 0 until frames) {
            val outBase = index * channelCount
            if (canSeparate && position < stemEnd) {
                if (wetFadeStart == Long.MIN_VALUE) wetFadeStart = position
                val fade = ((position - wetFadeStart + 1).toFloat() / WET_FADE_FRAMES).coerceIn(0f, 1f)
                val amount = (1f - current) * fade
                val slotBase = ringBase(position)
                for (channel in 0 until channelCount) {
                    mixModel[outBase + channel] = inRing[slotBase + channel] - amount * stemRing[slotBase + channel]
                }
            } else {
                // 没算到（或已关闭）：原声。重新进入分离时要重新淡入。
                if (canSeparate && wetFadeStart != Long.MIN_VALUE) dryReentries++
                wetFadeStart = Long.MIN_VALUE
                val slotBase = ringBase(position)
                for (channel in 0 until channelCount) {
                    mixModel[outBase + channel] = inRing[slotBase + channel]
                }
                if (canSeparate) dry++
            }
            current += if (target > current) minOf(step, target - current) else -minOf(step, current - target)
            position++
        }
        gain = current
        if (dry > 0L) dryFrames += dry
    }

    /**
     * 滑块位置 -> 实际的人声保留比例。
     *
     * 滑块视觉上留了一点余量（最底部是 [KaraokeSettings.MIN_LEVEL]，约 6.4%），但音频侧把"到底"当成 0。
     */
    private fun vocalGainFor(level: Float): Float {
        val bounded = level.coerceIn(0f, 1f)
        return if (bounded <= KaraokeSettings.MIN_LEVEL + 1e-4f) 0f else bounded
    }

    /**
     * 把切换处的这一小段换成静音 + 淡入。
     *
     * 只在 flush/configure 之后的那一次请求里生效，长度由 [MASK_MS] 决定。
     */
    private fun applyMaskLocked(frames: Int) {
        if (maskFrames <= 0L && entryFadeFrames <= 0L) return
        val channelCount = channels
        for (index in 0 until frames) {
            val base = index * channelCount
            if (maskFrames > 0L) {
                for (channel in 0 until channelCount) mixModel[base + channel] = 0f
                maskFrames--
            } else if (entryFadeFrames > 0L) {
                val factor = 1f - entryFadeFrames / ENTRY_FADE_FRAMES.toFloat()
                for (channel in 0 until channelCount) mixModel[base + channel] *= factor
                entryFadeFrames--
            }
        }
    }

    private fun armMaskIfRequested() {
        if (!maskRequested) return
        maskRequested = false
        maskFrames = MASK_FRAMES
        entryFadeFrames = ENTRY_FADE_FRAMES
        Timber.tag(TAG).d(
            "karaoke: masking %d ms + %d ms fade-in after the switch",
            MASK_MS,
            ENTRY_FADE_MS,
        )
    }

    private fun pushInputLocked(pcm: FloatArray, frames: Int) {
        if (frames <= 0) return
        val used = inWrite - outRead
        val room = (ringFrames - used).coerceAtLeast(0L)
        val count = minOf(frames.toLong(), room).toInt()
        if (count < frames) {
            ringDropCalls++
            ringDropFrames += (frames - count)
            Timber.tag(TAG).w(
                "karaoke ring full: dropping %d of %d frames (inWrite=%d outRead=%d backlog=%d dropCalls=%d dropFrames=%d)",
                frames - count,
                frames,
                inWrite,
                outRead,
                used,
                ringDropCalls,
                ringDropFrames,
            )
        }
        val channelCount = channels
        for (i in 0 until count) {
            val dst = ringBase(inWrite + i)
            val src = i * channelCount
            for (channel in 0 until channelCount) {
                inRing[dst + channel] = pcm[src + channel]
            }
        }
        inWrite += count
        work.signalAll()
    }

    /**
     * 本次最多消费多少设备帧输入：返回 0 时保留 inputBuffer.remaining，让 Media3 的 sink 形成反压。
     *
     * Media3 的 sink 在处理器"吞掉输入但暂时不产输出"时不会停喂（handleBuffer 只要输入被消费就返回
     * true），解码器会在人声轨未就绪的无输出窗口里把几秒音频灌进 ring；ring 满后只能丢帧，听感就是
     * 内容被快进/跳段。这里把 ring 积压钳在 [BACKPRESSURE_FRAMES] 以内：ring 为空时允许整块进入
     * （避免单块大于水位时永远消费不了），非空时只放行到水位的 headroom，并用 [ACCEPT_SAFETY_FRAMES]
     * 给重采样相位取整留余量。排放输出不依赖输入消费，所以不会卡住 backlog 排空。
     */
    private fun acceptedInputFrames(
        framesIn: Int,
        nominalModelFrames: Long,
        ringUsed: Long,
        ringRoom: Long,
    ): Int {
        if (ringRoom <= 0L) return 0
        val softCap = if (ringUsed <= 0L) {
            maxOf(BACKPRESSURE_FRAMES, nominalModelFrames + ACCEPT_SAFETY_FRAMES)
        } else {
            BACKPRESSURE_FRAMES
        }
        val headroom = (softCap - ringUsed).coerceAtLeast(0L)
        val modelBudget = minOf(headroom, (ringRoom - ACCEPT_SAFETY_FRAMES).coerceAtLeast(0L))
        if (modelBudget <= 0L) return 0
        // 立体声/多声道重采样器任一存在时都要把模型帧预算换算成设备帧。
        return if (down == null && downMulti == null) {
            minOf(framesIn.toLong(), modelBudget).toInt()
        } else {
            minOf(framesIn.toLong(), modelBudget * inputRate / StarryStreamDsp.SAMPLE_RATE).toInt()
        }
    }

    private fun readInput(inputBuffer: ByteBuffer, frames: Int): FloatArray {
        val count = frames * channels
        if (source.size < count) source = FloatArray(count)
        inputBuffer.order(ByteOrder.nativeOrder())
        if (encoder == C.ENCODING_PCM_FLOAT) {
            inputBuffer.asFloatBuffer().get(source, 0, count)
            inputBuffer.position(inputBuffer.position() + count * Float.SIZE_BYTES)
        } else {
            val shorts = inputBuffer.asShortBuffer()
            for (index in 0 until count) source[index] = shorts.get(index) * SHORT_TO_FLOAT
            inputBuffer.position(inputBuffer.position() + count * Short.SIZE_BYTES)
        }
        return source
    }

    private fun copyThrough(inputBuffer: ByteBuffer) {
        val out = replaceOutputBuffer(inputBuffer.remaining())
        out.put(inputBuffer)
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun writeOutput(pcm: FloatArray, frames: Int) {
        if (frames <= 0) {
            replaceOutputBuffer(0).flip()
            return
        }
        val out = replaceOutputBuffer(frames * frameBytes)
        putSamples(out, pcm, frames)
        out.flip()
    }

    private fun putSamples(out: ByteBuffer, pcm: FloatArray, frames: Int) {
        out.order(ByteOrder.nativeOrder())
        val count = frames * channels
        if (encoder == C.ENCODING_PCM_FLOAT) {
            for (index in 0 until count) out.putFloat(pcm[index])
        } else {
            for (index in 0 until count) out.putShort(sampleOf(pcm[index]))
        }
    }

    private fun sampleOf(value: Float): Short =
        (value.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()

    private fun ensureBufModel(framesIn: Int) {
        // Long 运算：96/192 kHz 下 framesIn（如 buildTail 的 32768）乘采样率会溢出 Int。
        val needed = (framesIn.toLong() * StarryStreamDsp.SAMPLE_RATE / inputRate + TAIL_SLACK_FRAMES).toInt()
        if (bufModel.size < needed * channels) bufModel = FloatArray(needed * channels)
    }

    private fun ensureDevMix(framesModel: Int) {
        // Long 运算：32768 * 96000 在 Int 下溢出，devMix 不扩容会让 up.process 被旧容量截断。
        val needed = (framesModel.toLong() * inputRate / StarryStreamDsp.SAMPLE_RATE + TAIL_SLACK_FRAMES).toInt()
        if (devMix.size < needed * channels) devMix = FloatArray(needed * channels)
    }

    /** 流结束时把 ring 里剩下的帧（含重采样器尾巴）全部挤出来，别让曲尾少几十毫秒。 */
    private fun buildTail(): ByteBuffer? {
        // 1. 下采样器尾巴：立体声用 PolyphaseResampler，多声道用 StarryMaskResampler（逐声道）。
        val downMultiSampler = downMulti
        if (downMultiSampler != null) {
            ensureBufModel(0)
            val tail = downMultiSampler.finish(bufModel)
            if (tail > 0) lock.withLock { pushInputLocked(bufModel, tail) }
        } else {
            down?.let { downsampler ->
                ensureBufModel(0)
                val tail = downsampler.finish(bufModel)
                if (tail > 0) lock.withLock { pushInputLocked(bufModel, tail) }
            }
        }
        var remaining = lock.withLock { (inWrite - outRead).coerceAtLeast(0L).toInt() }
        if (remaining <= 0) return null
        // 输出缓冲按设备帧分配：重采样路径下 remaining（模型帧）经 up 后会变成 remaining * inputRate / 44100 帧；
        // 之前按 remaining + 512 分配，48/96/192 kHz 在 EOS 仍有 backlog 时会 BufferOverflow。
        val resamplingUp = up != null || upMulti != null
        val capacityFrames = if (!resamplingUp) {
            remaining + TAIL_SLACK_FRAMES * 2
        } else {
            ((remaining.toLong() * inputRate + StarryStreamDsp.SAMPLE_RATE - 1) / StarryStreamDsp.SAMPLE_RATE +
                TAIL_SLACK_FRAMES * 2 + 64L).toInt()
        }
        val out = ByteBuffer
            .allocateDirect(capacityFrames * frameBytes)
            .order(ByteOrder.nativeOrder())
        while (remaining > 0) {
            val frames = minOf(remaining, outCapFrames())
            lock.withLock {
                renderMixLocked(frames)
                outRead += frames
            }
            val upsampler = up
            val upMultiSampler = upMulti
            val pcm: FloatArray
            val produced: Int
            when {
                upMultiSampler != null -> {
                    ensureDevMix(frames)
                    produced = upMultiSampler.process(mixModel, frames, devMix)
                    pcm = devMix
                }
                upsampler != null -> {
                    ensureDevMix(frames)
                    produced = upsampler.process(mixModel, frames, devMix)
                    pcm = devMix
                }
                else -> {
                    pcm = mixModel
                    produced = frames
                }
            }
            val allowed = minOf((sourceFrames - outputFrames).coerceAtLeast(0L), produced.toLong()).toInt()
            if (allowed > 0) {
                putSamples(out, pcm, allowed)
                outputFrames += allowed
            }
            remaining -= frames
        }
        // 2. 上采样器尾巴：同样按立体声/多声道分支 finish。
        val upMultiSampler = upMulti
        if (upMultiSampler != null) {
            ensureDevMix(0)
            val tail = upMultiSampler.finish(devMix)
            val allowed = minOf((sourceFrames - outputFrames).coerceAtLeast(0L), tail.toLong()).toInt()
            if (allowed > 0) {
                putSamples(out, devMix, allowed)
                outputFrames += allowed
            }
        } else {
            up?.let { upsampler ->
                ensureDevMix(0)
                val tail = upsampler.finish(devMix)
                val allowed = minOf((sourceFrames - outputFrames).coerceAtLeast(0L), tail.toLong()).toInt()
                if (allowed > 0) {
                    putSamples(out, devMix, allowed)
                    outputFrames += allowed
                }
            }
        }
        out.flip()
        return if (out.hasRemaining()) out else null
    }

    // ------------------------------------------------------------------
    // 推理线程
    // ------------------------------------------------------------------

    private fun ensureEngineAsync() {
        lock.withLock {
            if (dsp != null && model != null) return
            if (engineLoading || engineFailed) return
            engineLoading = true
        }
        val loadStartedAtMs = SystemClock.elapsedRealtime()
        Thread({
            try {
                val file = modelProvider()
                val createdDsp = StarryStreamDsp()
                val createdModel = StarryStreamModel(file)
                lock.withLock {
                    dsp = createdDsp
                    model = createdModel
                    engineLoading = false
                    startWorkerLocked()
                }
                Timber.tag(TAG).d(
                    "karaoke engine ready: %s (%d ms)",
                    file.name,
                    SystemClock.elapsedRealtime() - loadStartedAtMs,
                )
            } catch (error: Throwable) {
                lock.withLock {
                    engineLoading = false
                    engineFailed = true
                    active = false
                }
                Timber.tag(TAG).w(error, "karaoke engine unavailable; staying bypassed")
            }
        }, "karaoke-engine").apply {
            isDaemon = true
            start()
        }
    }

    private fun startWorkerLocked() {
        if (running) return
        running = true
        val thread = Thread({ workerLoop() }, "karaoke-stem")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    private fun stopWorker() {
        lock.withLock {
            running = false
            work.signalAll()
        }
        worker?.let { thread ->
            try {
                thread.join(STOP_JOIN_MS)
            } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        // 推理可能还在跑（join 超时）：等它出来再让调用方关闭 dsp/model。
        inferenceLock.withLock { /* 对齐到推理边界 */ }
    }

    private fun releaseEngine() {
        stopWorker()
        val oldDsp = dsp
        val oldModel = model
        dsp = null
        model = null
        oldModel?.let { model -> closeQuietly { model.close() } }
        oldDsp?.let { engine -> closeQuietly { engine.close() } }
    }

    private inline fun closeQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 关闭失败没有补救动作：进程/流结束时会一起回收。
        }
    }

    /** 在推理锁内关闭并清空多声道 mask 阶段（onConfigure 旁路/失败、onReset）。 */
    private fun closeMaskDsp() {
        inferenceLock.withLock {
            val previous = maskDsp
            maskDsp = null
            previous?.let { closeQuietly { it.close() } }
        }
    }

    private fun workerLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        Timber.tag(TAG).i("karaoke worker started")
        while (true) {
            var start = Long.MIN_VALUE
            var blockGeneration = -1L
            var arm = false
            lock.withLock {
                while (running) {
                    if (armRequested) {
                        arm = true
                        break
                    }
                    val available = inWrite - inProcessed
                    val ready = active && stemArmed && dsp != null && model != null &&
                        (channels <= CHANNELS || maskDsp != null)
                    val needsBlock = ready &&
                        (available >= StarryStreamDsp.BLOCK || (endOfStream && stemReadyEnd < inWrite))
                    if (needsBlock) {
                        start = inProcessed
                        blockGeneration = generation
                        inProcessed = start + StarryStreamDsp.BLOCK
                        break
                    }
                    try {
                        work.await()
                    } catch (ignored: InterruptedException) {
                        running = false
                    }
                }
            }
            if (!running) break
            if (arm) {
                armStems()
                continue
            }
            if (start == Long.MIN_VALUE) continue
            if (!runInference(start, blockGeneration)) continue
            lock.withLock {
                if (running && blockGeneration == generation) {
                    writeStemsLocked(start)
                    armBlocks++
                    stemReadyEnd = maxOf(
                        stemReadyEnd,
                        start - StarryStreamDsp.LATENCY_SAMPLES + StarryStreamDsp.BLOCK,
                    )
                    if (!firstStemsLogged && armAtMs != 0L && stemReadyEnd > armRead) {
                        firstStemsLogged = true
                        Timber.tag(TAG).d(
                            "karaoke first stems: armRead=%d stemReady=%d write=%d backlog=%d blocks=%d armToFirstStemsMs=%d",
                            armRead,
                            stemReadyEnd,
                            inWrite,
                            inWrite - outRead,
                            armBlocks,
                            SystemClock.elapsedRealtime() - armAtMs,
                        )
                    }
                    work.signalAll()
                }
            }
        }
        Timber.tag(TAG).i("karaoke worker stopped")
    }

    /**
     * 让模型从**当前读取位置**重新开始，块序列与读取游标严格对齐。
     *
     * 重新打开唱歌、换歌之后都走这里：先把 dsp/model 的循环状态清零（否则上一段音频会以残响
     * 形式漏进来），再令 `inProcessed = stemReadyEnd = outRead`。
     */
    private fun armStems() {
        inferenceLock.withLock {
            closeQuietly { dsp?.reset() }
            closeQuietly { model?.reset() }
            // 多声道 mask 前端也有下混历史/重叠相加尾，重新对齐时一起清掉，避免上一段残留。
            closeQuietly { maskDsp?.reset() }
        }
        lock.withLock {
            if (running) {
                armAtMs = SystemClock.elapsedRealtime()
                armRead = outRead
                armBlocks = 0
                firstStemsLogged = false
                starveSinceMs = 0L
                inProcessed = outRead
                stemReadyEnd = outRead
                armRequested = false
                stemArmed = true
                work.signalAll()
                Timber.tag(TAG).d(
                    "karaoke stems armed at %d (write=%d, backlog=%d, active=%s)",
                    outRead,
                    inWrite,
                    inWrite - outRead,
                    active,
                )
            }
        }
    }

    /** 复制一块输入（不足补零）并跑一次推理。返回 false 表示引擎不可用。 */
    private fun runInference(start: Long, blockGeneration: Long): Boolean {
        val engineDsp = dsp ?: return false
        val engineModel = model ?: return false
        val channelCount = channels
        lock.withLock {
            if (!running || blockGeneration != generation) return false
            val available = ((inWrite - start).coerceAtLeast(0L))
                .coerceAtMost(StarryStreamDsp.BLOCK.toLong()).toInt()
            for (index in 0 until available) {
                val base = index * channelCount
                val slotBase = ringBase(start + index)
                for (channel in 0 until channelCount) {
                    block[base + channel] = inRing[slotBase + channel]
                }
            }
            var index = available * channelCount
            while (index < block.size) {
                block[index] = 0f
                index++
            }
        }
        val startedAt = System.nanoTime()
        try {
            inferenceLock.withLock {
                if (channelCount > CHANNELS) {
                    // 模型只看立体声下混（44.1k）；maskDsp 用同一份下混历史与模型输出对齐到
                    // [start - 6144, start - 4096)，再对每个声道的 STFT 套同一个标量 mask。
                    val mask = maskDsp ?: return false
                    StarryMaskDownmix.block(block, StarryStreamDsp.BLOCK, channelCount, downmix)
                    engineDsp.analyze(downmix, spectralIn)
                    engineModel.process(spectralIn, spectralOut)
                    mask.apply(block, downmix, spectralOut, vocal)
                } else {
                    engineDsp.analyze(block, spectralIn)
                    engineModel.process(spectralIn, spectralOut)
                    engineDsp.synthesize(spectralOut, vocal)
                }
            }
        } catch (error: Throwable) {
            Timber.tag(TAG).e(error, "karaoke inference failed; bypassing")
            engineFailed = true
            active = false
            return false
        }
        val elapsed = System.nanoTime() - startedAt
        inferenceNanos += elapsed
        inferenceBlocks += 1
        var inputEnergy = 0.0
        var vocalEnergy = 0.0
        for (index in block.indices) {
            val sample = block[index]
            inputEnergy += sample.toDouble() * sample
            val estimate = vocal[index]
            vocalEnergy += estimate.toDouble() * estimate
        }
        vocalEnergyAccumulator += vocalEnergy
        inputEnergyAccumulator += inputEnergy
        if (inferenceBlocks % 64L == 0L) {
            val averageMs = inferenceNanos / 1e6 / inferenceBlocks
            val budgetMs = StarryStreamDsp.BLOCK * 1000.0 / StarryStreamDsp.SAMPLE_RATE
            val vocalDb = 10.0 * kotlin.math.log10(
                (vocalEnergyAccumulator / inputEnergyAccumulator.coerceAtLeast(1e-12)).coerceAtLeast(1e-12),
            )
            Timber.tag(TAG).d(
                "karaoke timing: inference=%.1f ms/block (budget %.1f ms), dry=%.0f%%, vocal=%+.1f dB",
                averageMs,
                budgetMs,
                dryFrames * 100.0 / (64.0 * StarryStreamDsp.BLOCK),
                vocalDb,
            )
            vocalEnergyAccumulator = 0.0
            inputEnergyAccumulator = 0.0
            inferenceNanos = 0L
            inferenceBlocks = 0L
            dryFrames = 0L
        }
        return true
    }

    /**
     * 把这一块的人声写进 [stemRing] 的**绝对位置**。
     *
     * StarryStream 的输出块覆盖 `[start - 6144, start - 4096)`：STFT/iSTFT 重叠相加带来 3072 样本
     * 延迟，模型还有 3 帧（3072 样本）前瞻，合计 6144 样本；写入位置减去 [StarryStreamDsp.LATENCY_SAMPLES]。
     */
    private fun writeStemsLocked(start: Long) {
        val first = start - StarryStreamDsp.LATENCY_SAMPLES
        val channelCount = channels
        for (index in 0 until StarryStreamDsp.BLOCK) {
            val position = first + index
            if (position < 0L || position < stemReadyEnd) continue
            val base = index * channelCount
            val slotBase = ringBase(position)
            for (channel in 0 until channelCount) {
                stemRing[slotBase + channel] = vocal[base + channel]
            }
        }
    }

    private fun resetStreamState() {
        flushAtMs = SystemClock.elapsedRealtime()
        outputLogged = false
        lock.withLock {
            generation++
            inWrite = 0L
            inProcessed = 0L
            stemReadyEnd = 0L
            outRead = 0L
            sourceFrames = 0L
            outputFrames = 0L
            engaged = false
            endOfStream = false
            stemArmed = false
            armRequested = false
            starveSinceMs = 0L
            armAtMs = 0L
            armRead = 0L
            armBlocks = 0
            firstStemsLogged = false
            windowBackpressureCalls = 0L
            maxBacklogFrames = 0L
            gain = 1f
            wetFadeStart = Long.MIN_VALUE
            work.signalAll()
        }
        down?.reset()
        up?.reset()
        downMulti?.reset()
        upMulti?.reset()
        // resetStreamState 在 onConfigure 里调用：避免持有 lock 时取推理锁（可能等待旧推理完成）。
        inferenceLock.withLock { closeQuietly { maskDsp?.reset() } }
        eosTail = null
        armMaskIfRequested()
    }

    private companion object {
        const val TAG = "KaraokeProcessor"
        const val CHANNELS = 2
        const val MIN_RATE = 8_000
        const val MAX_RATE = 192_000
        const val SHORT_TO_FLOAT = 1f / 32768f

        /** 多声道上限：Atmos 是 7.1.4 的 12 声道，留一点余量给 16 声道变体。 */
        const val MAX_CHANNELS = 16

        /** ring 容量（帧）：2^18 ≈ 5.9 s @44.1 kHz，够吸收一次上游大块突发。 */
        const val RING_FRAMES = 1 shl 18

        /** 多声道 ring 容量（帧）：2^17 ≈ 2.97 s @44.1 kHz（12 声道两套 ring 约 12.6 MB）。 */
        const val MULTICHANNEL_RING_FRAMES = 1 shl 17

        /** 模型跟不上时，允许 sink 靠存量撑多久才退回原声。一块 ≈ 46 ms，留足余量。 */
        const val STARVE_LIMIT_MS = 250L

        /** arm 后首个分词块就绪前的 starve 宽限（毫秒）：StarryStream 需要 4 块/8192 帧才产出首块人声轨。 */
        const val STARVE_ARM_LIMIT_MS = 500L

        /** 积压超过这个量（44.1 kHz 下 4 秒）就放开快速排空：暂停恢复、seek 之后 ring 里可能堆着好几秒音频。 */
        const val DRAIN_THRESHOLD_FRAMES = 4L * StarryStreamDsp.SAMPLE_RATE

        /** ring 背压水位（44.1 kHz 下 2 秒）：超过它就不再消费输入，等 ring 排出已就绪的输出。 */
        const val BACKPRESSURE_FRAMES = 2L * StarryStreamDsp.SAMPLE_RATE

        /** 接受输入时为 ring 留出的安全余量（帧）：吸收重采样相位取整。 */
        const val ACCEPT_SAFETY_FRAMES = 2_048L

        /** 单次最多输出多少帧：要能一次吃下上游的大块，否则 ring 会积压。 */
        const val MAX_OUT_FRAMES = 32_768

        /** 多声道单次输出上限（帧）：12 声道下避免给 sink 过大缓冲（≈186 ms @44.1k）。 */
        const val MULTICHANNEL_OUT_FRAMES = 8_192

        /** 强度变化与"重新进入分离"的渐变长度（44.1 kHz 下 20 ms）。 */
        const val WET_FADE_FRAMES = 882f

        /** 强度一阶渐变的帧数（44.1 kHz 下 60 ms）：拖动滑块时够平滑，又不会明显跟不上手。 */
        const val GAIN_RAMP_FRAMES = 2_646f

        /** 重采样器尾巴与余量。 */
        const val TAIL_SLACK_FRAMES = 256

        /** 切换遮掩：静音长度与随后的淡入长度（44.1 kHz 下的帧数）。 */
        const val MASK_MS = 300L
        val MASK_FRAMES = MASK_MS * StarryStreamDsp.SAMPLE_RATE / 1000
        const val ENTRY_FADE_MS = 80L
        val ENTRY_FADE_FRAMES = ENTRY_FADE_MS * StarryStreamDsp.SAMPLE_RATE / 1000

        const val EOS_WAIT_MS = 1_500L
        const val STOP_JOIN_MS = 400L
    }
}
