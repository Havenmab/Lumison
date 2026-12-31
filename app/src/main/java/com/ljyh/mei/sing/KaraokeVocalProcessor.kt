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

/**
 * Karaoke (vocal separation) settings snapshot. level is the "vocal retention
 * ratio": 1 = original, 0 = accompaniment only.
 */
internal data class KaraokeSettings(
    val enabled: Boolean = false,
    val level: Float = DEFAULT_LEVEL,
) {
    companion object {
        const val DEFAULT_LEVEL = 1f

        /** Lowest visual slider position (about 6.4%). The audio side treats "all the way down" as 0, see vocalGainFor. */
        const val MIN_LEVEL = 10f / 156f
    }
}

/**
 * StarryStream v1 real-time vocal separation, resident in the Media3 AudioProcessor
 * chain.
 *
 * The model is 44.1 kHz stereo, 2048 samples per step (2 STFT frames, hop 1024),
 * with 9 explicit recurrent states; native STFT/iSTFT uses kissfft
 * ([StarryStreamDsp]) and inference uses LiteRT/TFLite ([StarryStreamModel]).
 *
 * The processing strategy carries over the constraints of the earlier real-time
 * karaoke pipeline:
 *
 * 1. **Output format always equals input format.** The model consumes 44.1 kHz:
 *    for the stereo path, other sample rates are resampled in both directions
 *    internally by [PolyphaseResampler]; for multichannel (Dolby Atmos, 2..16
 *    channels), [StarryMaskResampler] resamples each channel in both directions, a
 *    BS.775 stereo downmix feeds the model, and the scalar mask computed by
 *    [StarryMaskDsp] is applied to every channel. The output is never reported as
 *    44.1 kHz to Media3 (avoiding the hard stall caused by a sink rebuild).
 * 2. **Inference runs on a dedicated thread.** queueInput only pushes input into
 *    the ring and pulls out frames that are already computed; a 2048-frame block
 *    (46.44 ms) of inference on the playback thread would drop frames.
 * 3. **Blocks are naturally continuous.** [StarryStreamDsp] carries a 3072-sample
 *    analysis history and an overlap-add tail, so adjacent blocks join seamlessly.
 *    Mixing uses `in - (1-level) * vocal`: at level=1 it equals the original sample
 *    for sample, so toggles and level changes are just gain changes.
 * 4. **Only emit frames the vocal stem has already computed.** The read cursor is
 *    capped at `min(written original, vocal stem ready)`; if nothing is ready yet,
 *    give the sink a little less data first, and fall back to the original only when
 *    the model stays behind for [STARVE_LIMIT_MS].
 * 5. **When behind, fade out to the original**, and fade in with [WET_FADE_FRAMES]
 *    when re-entering separation.
 * 6. **Turning off does not revert to pass-through.** Once a stream has been
 *    separated, it keeps the "delay + gain" path (pulling level back to 1 equals the
 *    original sample for sample); only flush (seek / track change / format change)
 *    returns to pass-through.
 * 7. Supports 2..16 channels: 2 channels keep the existing stereo path; more than 2
 *    (Atmos 7.1.4 = 12 channels) use the multichannel mask path. Unsupported format
 *    / channels / sample rate still bypass the whole stage in [onConfigure].
 */
@UnstableApi
internal class KaraokeVocalProcessor(
    private val settings: () -> KaraokeSettings,
    private val modelProvider: () -> File,
) : BaseAudioProcessor() {

    // ---- Configuration: decided by onConfigure ----
    private var encoder = C.ENCODING_PCM_16BIT
    private var inputRate = StarryStreamDsp.SAMPLE_RATE
    private var frameBytes = CHANNELS * Short.SIZE_BYTES

    // ---- Engine state in the model sample-rate (44.1 kHz) domain: all guarded by lock ----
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

    /**
     * Whether the vocal stem has aligned with the read cursor: when false, output the
     * original and wait for the worker to re-align from `outRead`.
     */
    @Volatile private var stemArmed = false
    private var armRequested = false
    private var worker: Thread? = null

    private var dsp: StarryStreamDsp? = null
    private var model: StarryStreamModel? = null
    @Volatile private var engineLoading = false
    @Volatile private var engineFailed = false

    /** Frame count at the device sample rate: as many frames out as in, so long tracks do not drift. */
    private var sourceFrames = 0L
    private var outputFrames = 0L

    // Stereo path (channels == 2): PolyphaseResampler; multichannel path (channels > 2): StarryMaskResampler.
    private var down: PolyphaseResampler? = null
    private var up: PolyphaseResampler? = null
    private var downMulti: StarryMaskResampler? = null
    private var upMulti: StarryMaskResampler? = null

    /** Multichannel mask stage (created when channels > 2; null on the stereo path). */
    private var maskDsp: StarryMaskDsp? = null
    /** Multichannel block -> stereo downmix (44.1 kHz model domain), filled per block by StarryMaskDownmix.block. */
    private var downmix = FloatArray(StarryStreamDsp.BLOCK * 2)

    private var gain = 1f
    private var wetFadeStart = Long.MIN_VALUE

    // ---- Buffers owned exclusively by the playback thread ----
    private var source = FloatArray(0)
    private var bufModel = FloatArray(0)
    private var devMix = FloatArray(0)

    /**
     * Channel count of the current stream: 2 = stereo path straight to the model;
     * >2 = multichannel PCM such as Dolby Atmos (2..MAX_CHANNELS).
     */
    private var channels = CHANNELS

    /**
     * Ring frame capacity and frame mask (ringFrames must be a power of two; the ring
     * is in the 44.1 kHz model domain and indexed in frames).
     */
    private var ringFrames = RING_FRAMES
    private var ringFrameMask = (RING_FRAMES - 1).toLong()

    /**
     * Ring slot base: frame position -> index of that frame's first channel.
     * `(ringFrames*channels-1)` cannot be used as the mask (not a power of two for 12
     * channels; a hazard in the old Atmos implementation).
     */
    private fun ringBase(position: Long): Int = ((position and ringFrameMask) * channels).toInt()

    /**
     * Maximum frames output per call: multichannel uses the smaller
     * [MULTICHANNEL_OUT_FRAMES] to avoid a large 12-channel buffer.
     */
    private fun outCapFrames(): Int = if (channels > CHANNELS) MULTICHANNEL_OUT_FRAMES else MAX_OUT_FRAMES

    /**
     * Threshold for clearing ring backlog: the multichannel ring is 2^17 (2.97 s), so a
     * 4 s threshold is unreachable; use half the ring instead.
     */
    private val drainThreshold: Long get() = if (channels > CHANNELS) ringFrames / 2L else DRAIN_THRESHOLD_FRAMES

    private var mixModel = FloatArray(MAX_OUT_FRAMES * CHANNELS)
    private var block = FloatArray(StarryStreamDsp.BLOCK * CHANNELS)
    private var vocal = FloatArray(StarryStreamDsp.BLOCK * CHANNELS)
    private val spectralIn = FloatArray(StarryStreamDsp.INPUT_SIZE)
    private val spectralOut = FloatArray(StarryStreamDsp.OUTPUT_SIZE)

    private var eosTail: ByteBuffer? = null

    /**
     * Start time of waiting for the vocal stem (guarded by lock): fall back to the
     * original only after [STARVE_LIMIT_MS].
     */
    private var starveSinceMs = 0L

    /**
     * Time / read position / block count of the most recent arm: grants a wider starve
     * grace before the first stem block is ready, and is used for timing logs.
     */
    private var armAtMs = 0L
    private var armRead = 0L
    private var armBlocks = 0
    private var firstStemsLogged = false

    /** Time of the last flush/configure, used to measure "how long until output resumes" (diagnoses toggle latency). */
    private var flushAtMs = 0L
    private var outputLogged = true

    /**
     * Switch mask: toggling flushes audio already queued in AudioTrack, and after a seek
     * the decoder often restarts from an earlier sync/segment position, so that short
     * stretch is replayed. A silent stretch covers it here, followed by a fade-in, so
     * it sounds like "a very short pause" instead of "the same sentence said twice".
     */
    @Volatile private var maskRequested = false
    private var maskFrames = 0L
    private var entryFadeFrames = 0L

    // ---- Diagnostics ----
    @Volatile private var inferenceNanos = 0L
    @Volatile private var inferenceBlocks = 0L
    @Volatile private var dryFrames = 0L

    /**
     * Accumulated energy of the vocal estimate and the input, used to compute "how
     * much vocal the model found in this material".
     */
    @Volatile private var vocalEnergyAccumulator = 0.0
    @Volatile private var inputEnergyAccumulator = 0.0

    // ---- Output continuity diagnostics: locate which step causes "occasional hitch + pop" ----
    @Volatile private var emptyOutputCalls = 0L
    @Volatile private var trimmedCalls = 0L
    @Volatile private var dryReentries = 0L
    @Volatile private var minReadableFrames = Long.MAX_VALUE
    @Volatile private var flowWindowStartMs = 0L

    // ---- Flow-control/backpressure diagnostics: determine whether "speedup/catch-up"
    // comes from ring overflow drops or starve fallback ----
    @Volatile private var ringDropCalls = 0L
    @Volatile private var ringDropFrames = 0L
    @Volatile private var starveFires = 0L
    @Volatile private var backpressureCalls = 0L
    private var windowBackpressureCalls = 0L
    private var maxBacklogFrames = 0L

    /**
     * Preload the model: call once when toggling on so asset copy + LiteRT session
     * creation happen before the user starts listening, avoiding a long silence on
     * first enable.
     */
    fun preload() {
        ensureEngineAsync()
    }

    /**
     * Request one switch mask: the playback service calls this before seek when
     * toggling; after flush it emits [MASK_MS] ms of silence, then [ENTRY_FADE_MS] ms
     * fade-in, covering the short replay caused by seek re-decoding.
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
            // Only bypass the whole stage for unsupported encoding/sample rate or channel
            // count outside 2..MAX_CHANNELS; multichannel (Atmos) is supported.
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
        // Format or track changed: allow another attempt to load the model.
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
            // Multichannel mask stage: create the new instance outside the lock, then
            // swap it in and release the old one under the inference lock (the worker
            // uses maskDsp only under the inference lock).
            val newMask = if (multichannel) StarryMaskDsp(channels) else null
            inferenceLock.withLock {
                val previousMask = maskDsp
                maskDsp = newMask
                previousMask?.let { closeQuietly { it.close() } }
            }
            resetStreamState()
        } catch (error: Throwable) {
            // A throw from onConfigure makes ExoPlayer report a playback error directly:
            // karaoke must never take playback down.
            Timber.tag(TAG).e(error, "karaoke configure failed; bypassing")
            closeMaskDsp()
            down = null
            up = null
            downMulti = null
            upMulti = null
            releaseEngine()
            return AudioProcessor.AudioFormat.NOT_SET
        }
        // Key: return the input format unchanged, so the sink never needs a rebuild for karaoke.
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
            // Same reasoning: this is the playback thread, and an escaping exception means
            // playback failure. Degrade to pass-through and log once.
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
            // Request re-alignment when the vocal stem is not aligned: first playback,
            // re-enable, and track change all take this path.
            lock.withLock {
                if (!stemArmed && !armRequested) {
                    armRequested = true
                    work.signalAll()
                }
                // On re-enable, fade in from the original instead of jumping straight to the target wet level.
                if (!wasActive) {
                    gain = 1f
                    flushAtMs = SystemClock.elapsedRealtime()
                    outputLogged = false
                }
            }
        } else if (wasActive) {
            // After inference is turned off, the model state is out of sync with the audio
            // timeline: re-enable must re-align.
            lock.withLock { stemArmed = false }
        }
        if (active != wasActive) {
            Timber.tag(TAG).d(
                "karaoke: enabled=%s engaged=%s read=%d write=%d stem=%d",
                active, engaged, outRead, inWrite, stemReadyEnd,
            )
        }
        if (!engaged && maskFrames <= 0L && entryFadeFrames <= 0L) {
            // Karaoke has never been on for this stream: byte-for-byte pass-through, format and length untouched.
            copyThrough(inputBuffer)
            return
        }
        // While masking we must produce silent frames ourselves, so take the ring path
        // (when off, it equals pass-through).
        engaged = true

        val ringUsedNow = inWrite - outRead
        val ringRoomNow = (ringFrames - ringUsedNow).coerceAtLeast(0L)
        // Stereo uses PolyphaseResampler, multichannel uses StarryMaskResampler; both
        // estimate model frames when inputRate != 44.1k.
        val resamplingDown = down != null || downMulti != null
        val nominalModelFrames = if (!resamplingDown) {
            framesIn.toLong()
        } else {
            (framesIn.toLong() * StarryStreamDsp.SAMPLE_RATE / inputRate).coerceAtLeast(1L)
        }
        // Backpressure: once ring backlog reaches the watermark, stop consuming input
        // (keep inputBuffer.remaining so Media3 retries on the next call) while still
        // draining ready vocal-stem frames from the ring below until the backlog clears.
        // This keeps Media3's sink from flooding the ring with decoder output during
        // output-less windows, avoiding pushInputLocked frame drops (drops = skipped
        // content / perceived speedup).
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
            // Do not consume input this call (ring full / at watermark, or too few frames to
            // resample); output is read from the existing ring only.
            pushPcm = null
        }

        val framesOutModel: Int
        lock.withLock {
            if (framesModel > 0 && pushPcm != null) {
                pushInputLocked(pushPcm, framesModel)
            }
            // Only emit frames the **vocal stem has already computed**. The stem is
            // computed in whole 2048-frame blocks every 46 ms, while the sink asks for
            // data roughly every 20-50 ms; draining everything available at once leaves
            // nothing for the next call, which sounds like "jumping + a pop on recovery".
            // So each call emits only 1.5x the amount just pushed, letting ring backlog
            // absorb block boundaries; only above 4 s of backlog (after pause/resume or
            // seek) do we open up fast draining.
            val limit = if (!active || !stemArmed) inWrite else minOf(inWrite, stemReadyEnd)
            var readable = limit - outRead
            if (readable <= 0L && active) {
                // The model really cannot keep up (a normal block is ~29 ms; 250 ms margin):
                // fall back to the original rather than starving the sink.
                val now = SystemClock.elapsedRealtime()
                if (starveSinceMs == 0L) starveSinceMs = now
                val waited = now - starveSinceMs
                // The first stem block after arm needs at least 4 blocks of 2048 (8192
                // frames) before vocal stems are produced; during this grace period do not
                // fall back at 250 ms, or a cold-started engine reliably triggers starve
                // (missed original + empty output).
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
            // Emit at most what this call can actually write to the sink, so extra
            // processing results after resampling high-resolution tracks are not dropped
            // and the output cursor stays consistent with the resampler state.
            val budgetDev = (sourceFrames - outputFrames).coerceAtLeast(0L)
            val budgetModel = if (down == null && up == null && downMulti == null && upMulti == null) {
                budgetDev
            } else {
                budgetDev * StarryStreamDsp.SAMPLE_RATE / inputRate
            }
            val backlog = inWrite - outRead
            if (backlog > maxBacklogFrames) maxBacklogFrames = backlog
            // Under backpressure framesModel may be 0 or partial: base it on the input due
            // this call so the backlog can still drain.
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
        // One line per second, only when empty output / trimming / fallback to original
        // actually occurred, to locate "hitch + pop".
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
            // No vocal stem available to output this call (accumulating the first block,
            // or the model has not finished yet): give the sink no data for now. Queued
            // audio in AudioTrack covers these tens of milliseconds, far better than
            // stuffing in the original.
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
        // Output frame count never exceeds consumed source frames: no cumulative drift,
        // and no extra output at the end of a segment.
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
        // The model has 6144 samples of latency; wrap-up must let it finish the last few
        // blocks or the segment tail gets cut off.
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
        // This is the only place that races inference on dsp/model/maskDsp state; align under the inference lock.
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
    // Mixing and IO
    // ------------------------------------------------------------------

    /**
     * Render [frames] frames of model-rate (44.1 kHz) output starting at [outRead].
     *
     * `out = in - (1 - level) * vocal`: at level=1 it equals the original sample for
     * sample, so level and toggle changes are just gain changes.
     * Positions the model has not computed yet output the original; re-entering
     * separation from "original" fades in with [WET_FADE_FRAMES].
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
                // Not computed yet (or disabled): original. Re-entering separation must fade in again.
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
     * Slider position -> effective vocal retention ratio.
     *
     * The slider leaves a little visual margin (the bottom is
     * [KaraokeSettings.MIN_LEVEL], about 6.4%), but the audio side treats "all the
     * way down" as 0.
     */
    private fun vocalGainFor(level: Float): Float {
        val bounded = level.coerceIn(0f, 1f)
        return if (bounded <= KaraokeSettings.MIN_LEVEL + 1e-4f) 0f else bounded
    }

    /**
     * Replace this short stretch at the switch with silence + fade-in.
     *
     * Effective only for the single request after flush/configure; length is
     * determined by [MASK_MS].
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
     * Maximum device frames of input to consume this call: returning 0 keeps
     * inputBuffer.remaining so Media3's sink applies backpressure.
     *
     * Media3's sink does not stop feeding while the processor "swallows input but
     * produces no output" (handleBuffer returns true as soon as input is consumed), so
     * during an output-less window with the vocal stem not ready the decoder can pour
     * seconds of audio into the ring; once full, the only option is dropping frames,
     * which sounds like fast-forwarded content / skipped sections. Here ring backlog is
     * clamped to [BACKPRESSURE_FRAMES]: when the ring is empty a whole block may enter
     * (so a single block larger than the watermark is never stuck), when non-empty only
     * headroom up to the watermark is admitted, and [ACCEPT_SAFETY_FRAMES] leaves
     * margin for resampler phase rounding. Draining output does not depend on
     * consuming input, so backlog draining never blocks.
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
        // Whenever either stereo or multichannel resamplers exist, convert the model-frame budget to device frames.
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
        // Long arithmetic: at 96/192 kHz, framesIn (e.g. 32768 from buildTail) times the sample rate overflows Int.
        val needed = (framesIn.toLong() * StarryStreamDsp.SAMPLE_RATE / inputRate + TAIL_SLACK_FRAMES).toInt()
        if (bufModel.size < needed * channels) bufModel = FloatArray(needed * channels)
    }

    private fun ensureDevMix(framesModel: Int) {
        // Long arithmetic: 32768 * 96000 overflows Int; if devMix did not grow, up.process
        // would be truncated by the old capacity.
        val needed = (framesModel.toLong() * inputRate / StarryStreamDsp.SAMPLE_RATE + TAIL_SLACK_FRAMES).toInt()
        if (devMix.size < needed * channels) devMix = FloatArray(needed * channels)
    }

    /**
     * At end of stream, squeeze out all remaining frames in the ring (including
     * resampler tails) so the track tail is not short by tens of milliseconds.
     */
    private fun buildTail(): ByteBuffer? {
        // 1. Downsampler tail: stereo uses PolyphaseResampler, multichannel uses StarryMaskResampler (per channel).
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
        // Output buffer is sized in device frames: on the resampling path, `remaining`
        // (model frames) becomes remaining * inputRate / 44100 frames after `up`;
        // previously allocating remaining + 512 caused BufferOverflow at EOS when
        // 48/96/192 kHz still had backlog.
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
        // 2. Upsampler tail: likewise branch between stereo and multichannel for finish.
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
    // Inference thread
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
        // Inference may still be running (join timed out): wait for it to exit before
        // letting the caller close dsp/model.
        inferenceLock.withLock { /* Align to the inference boundary */ }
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
            // A failed close has no remedy: the process/stream shutdown reclaims everything anyway.
        }
    }

    /** Close and clear the multichannel mask stage under the inference lock (onConfigure bypass/failure, onReset). */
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
     * Restart the model from the **current read position**, keeping the block
     * sequence strictly aligned with the read cursor.
     *
     * Re-enabling karaoke and changing tracks both take this path: first clear the
     * dsp/model recurrent state (otherwise audio from the previous segment would leak
     * in as a residual tail), then set `inProcessed = stemReadyEnd = outRead`.
     */
    private fun armStems() {
        inferenceLock.withLock {
            closeQuietly { dsp?.reset() }
            closeQuietly { model?.reset() }
            // The multichannel mask frontend also has downmix history / overlap-add tail;
            // clear it on re-alignment too to avoid residue from the previous segment.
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

    /**
     * Copy one block of input (zero-padding if short) and run one inference pass.
     * Returns false when the engine is unavailable.
     */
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
                    // The model only sees the stereo downmix (44.1k); maskDsp uses the same
                    // downmix history aligned with model output to [start - 6144, start - 4096),
                    // then applies the same scalar mask to each channel's STFT.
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
     * Write this block's vocal into [stemRing] at its **absolute position**.
     *
     * StarryStream's output block covers `[start - 6144, start - 4096)`: STFT/iSTFT
     * overlap-add contributes 3072 samples of delay and the model adds 3 frames (3072
     * samples) of lookahead, 6144 samples total; the write position is `start` minus
     * [StarryStreamDsp.LATENCY_SAMPLES].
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
        // resetStreamState is called from onConfigure: avoid acquiring the inference lock
        // while holding lock (it may wait for old inference to finish).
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

        /** Multichannel limit: Atmos is 12 channels (7.1.4); leave some headroom for 16-channel variants. */
        const val MAX_CHANNELS = 16

        /** Ring capacity (frames): 2^18 ~ 5.9 s at 44.1 kHz, enough to absorb one large upstream burst. */
        const val RING_FRAMES = 1 shl 18

        /** Multichannel ring capacity (frames): 2^17 ~ 2.97 s at 44.1 kHz (two rings for 12 channels, about 12.6 MB). */
        const val MULTICHANNEL_RING_FRAMES = 1 shl 17

        /**
         * How long the sink may coast on queued audio before falling back to the original
         * when the model cannot keep up. One block ~ 46 ms; ample margin.
         */
        const val STARVE_LIMIT_MS = 250L

        /**
         * Starve grace (ms) before the first stem block is ready after arm: StarryStream
         * needs 4 blocks / 8192 frames to produce the first vocal stem.
         */
        const val STARVE_ARM_LIMIT_MS = 500L

        /** Backlog above this (4 s at 44.1 kHz) enables fast draining: after pause/resume and seek the ring may hold several seconds of audio. */
        const val DRAIN_THRESHOLD_FRAMES = 4L * StarryStreamDsp.SAMPLE_RATE

        /** Ring backpressure watermark (2 s at 44.1 kHz): above it no more input is consumed, waiting for the ring to drain ready output. */
        const val BACKPRESSURE_FRAMES = 2L * StarryStreamDsp.SAMPLE_RATE

        /** Safety margin (frames) reserved in the ring when accepting input: absorbs resampler phase rounding. */
        const val ACCEPT_SAFETY_FRAMES = 2_048L

        /** Maximum frames output per call: must swallow a large upstream block at once, otherwise the ring would build backlog. */
        const val MAX_OUT_FRAMES = 32_768

        /** Multichannel per-call output cap (frames): avoids an oversized sink buffer with 12 channels (~186 ms at 44.1k). */
        const val MULTICHANNEL_OUT_FRAMES = 8_192

        /** Fade length for level changes and "re-entering separation" (20 ms at 44.1 kHz). */
        const val WET_FADE_FRAMES = 882f

        /**
         * Frames for the first-order level ramp (60 ms at 44.1 kHz): smooth enough while
         * dragging the slider, yet responsive enough to track the hand.
         */
        const val GAIN_RAMP_FRAMES = 2_646f

        /** Resampler tail and margin. */
        const val TAIL_SLACK_FRAMES = 256

        /** Switch mask: silence length and the following fade-in length (frames at 44.1 kHz). */
        const val MASK_MS = 300L
        val MASK_FRAMES = MASK_MS * StarryStreamDsp.SAMPLE_RATE / 1000
        const val ENTRY_FADE_MS = 80L
        val ENTRY_FADE_FRAMES = ENTRY_FADE_MS * StarryStreamDsp.SAMPLE_RATE / 1000

        const val EOS_WAIT_MS = 1_500L
        const val STOP_JOIN_MS = 400L
    }
}
