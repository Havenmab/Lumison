package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.scheduler.LaneExpander
import dev.amautomix.automix.scheduler.PlaybackEndState
import dev.amautomix.automix.scheduler.ResolvedRamp
import dev.amautomix.automix.scheduler.StepSchedule
import java.util.TreeSet
import kotlin.math.abs
import kotlin.math.ln

/**
 * Target-style schedule admission for the 26B131 beat-matched planner.
 *
 * Kotlin port of `TahoePlanner27.scheduleRecipe` (stage2/android/src/TahoePlanner27.java:521-553)
 * and `TahoeStepSchedule.alignedBeatSchedule27` (TahoeStepSchedule.java:188-337):
 *
 *   1. numeric gate on the full flex-event beat span (`out.lastBeat - out.firstBeat`):
 *      relationship in 0..2, beat spans > 0, `scaleRatio = mult * inBeats / outBeats` finite and in
 *      `(0, 1 + 1e-9]`, and `abs(scaleRatio - 1) <= 1e-9` for non-HipHop/Pop families other than
 *      style 8 (style 8 and HipHop/Pop are exempt from the equality rule). Pop additionally checks
 *      `outBars == recipeBars` when a positive `recipeBars` is supplied. The candidate-loop bar ratio
 *      (`scaledInBars / outBars >= 0.75` for HipHop/Pop) lives in [numericAdmits] / planner bar gates;
 *   2. resolve both lanes' style ramps (`LaneExpander.resolveRamps` with C27-17 region clamping)
 *      using ONE shared outgoing-derived bpm and delayBeat, and require `TIME_STRETCHING` /
 *      `ts_rate` linear endpoints either unity 1->1 / 1->1 or standard 1->2 / 2->1 on normalized
 *      windows matching within 1e-6;
 *   3. build separate outgoing/incoming BeatRatePlan clocks, right-align the shorter incoming
 *      region at `inTransitionStart = max(0, outDuration - inDuration)` (<=1e-9 snapped to 0),
 *      and generate each lane's exact 0.2 s step grid via [StepSchedule.boundaries] with no epsilon.
 *
 * Data provenance: the catalog is loaded from
 * `app/src/main/assets/automix/TransitionStyles.json`, which is byte-identical to the
 * target `stage2/android/resources/transition_styles_27.json`.
 *
 * Deliberate local soft edge: when the catalog has no definition for a style (for example
 * `StyleCatalog.EMPTY` in unit fixtures) or the candidate cannot be mapped to full event
 * ordinals, [scheduleRecipe] returns [Outcome.UNDECIDED] after the numeric gate so the planner
 * keeps its numeric-only admission. A style definition that is present but has no compatible
 * ramp or schedule is a real target rejection ([Outcome.REJECTED]).
 */
object ScheduleAdmission {
    private const val DEFAULT_STEP_SECONDS = 0.2
    private const val SCHEDULE_CAPACITY = 1024
    private const val EPSILON = 1e-9
    private const val WINDOW_EPSILON = 1e-6

    /** Why a schedule admission stopped; usable as planner/test evidence. */
    enum class Failure {
        NONE,
        NUMERIC_BARS,
        STYLE_DATA_MISSING,
        EVENT_SPAN_MISSING,
        MISSING_TIME_STRETCH_RAMP,
        RATE_ENDPOINT_MISMATCH,
        RATE_CURVE_NOT_LINEAR,
        INVALID_LANE_SPAN,
        RATE_WINDOW_MISALIGNED,
        SCHEDULE_DURATION_OUT_OF_RANGE,
        INVALID_STEP_SCHEDULE
    }

    /**
     * ADMITTED: the target schedule was built.
     * REJECTED: target `scheduleRecipe` would return null.
     * UNDECIDED: data needed for ramp/schedule checks is absent; the caller keeps the
     * numeric gate result (existing behaviour).
     */
    enum class Outcome { ADMITTED, REJECTED, UNDECIDED }

    /** One lane's downbeat/event view needed by the target schedule admission. */
    data class SongView(
        val downbeatTimes: List<Double>,
        val eventOrdinals: List<Long>
    ) {
        /**
         * Target `Candidate.lastBeat() - Candidate.firstBeat()`: exact full flex-event ordinal
         * span when [Candidate.firstBeat]/[Candidate.lastBeat] are present (even off a downbeat);
         * otherwise falls back to the downbeat-indexed [eventOrdinals] diff. Null when neither
         * is available for this view.
         */
        fun beatSpan(candidate: Candidate): Long? {
            if (candidate.firstBeat >= 0 && candidate.lastBeat >= candidate.firstBeat) {
                return (candidate.lastBeat - candidate.firstBeat).toLong()
            }
            val first = eventOrdinals.getOrNull(candidate.firstIndex) ?: return null
            val last = eventOrdinals.getOrNull(candidate.lastIndex) ?: return null
            return last - first
        }
    }

    /** Result of one schedule admission decision. */
    data class Result(
        val outcome: Outcome,
        val failure: Failure = Failure.NONE,
        val outgoingBars: Int = 0,
        val incomingBars: Int = 0,
        val scaledIncomingBars: Int = 0,
        val outgoingRamps: List<ResolvedRamp> = emptyList(),
        val incomingRamps: List<ResolvedRamp> = emptyList(),
        val schedule: AlignedSchedule? = null
    ) {
        /** True unless target's scheduleRecipe would reject the candidate. */
        val admits: Boolean get() = outcome != Outcome.REJECTED
    }

    /** One constant-rate step of the shared schedule, matching TahoeDuration.ScheduleStep. */
    data class Step(
        val songStart: Double,
        val songEnd: Double,
        val stretchedStart: Double,
        val stretchedEnd: Double,
        val transitionStart: Double,
        val transitionEnd: Double
    ) {
        val rate: Double
            get() {
                val stretched = stretchedEnd - stretchedStart
                return if (stretched > 0.0) (songEnd - songStart) / stretched else 0.0
            }
    }

    /** Host model of TahoeDuration.ScheduleProbe's two lanes. */
    data class AlignedSchedule(
        val outgoing: List<Step>,
        val incoming: List<Step>,
        val durationSeconds: Double
    )

    /** `TahoeStepSchedule.downbeatSongTimes`: candidate endpoints plus interior downbeats. */
    fun downbeatSongTimes(candidate: Candidate, downbeatTimes: List<Double>): List<Double> {
        val start = candidate.startSec
        val end = candidate.endSec
        if (!(end > start) || !start.isFinite() || !end.isFinite()) return emptyList()
        val times = ArrayList<Double>()
        times.add(start)
        for (time in downbeatTimes) {
            if (!(time > start + EPSILON && time < end - EPSILON)) continue
            if (time - times[times.size - 1] <= EPSILON) continue
            times.add(time)
        }
        if (end - times[times.size - 1] <= EPSILON) {
            times[times.size - 1] = end
        } else {
            times.add(end)
        }
        return times.toList()
    }

    /**
     * Bar-domain numeric admission aligned with TahoePlanner27's beat scaleRatio rules and
     * candidate bar-ratio gate:
     *  - relationshipIndex in 0..2 and outgoingBars > 0;
     *  - scaleRatio = mult * incomingBars / outgoingBars finite in (0, 1 + 1e-9];
     *  - non-HipHop/Pop families other than styleId 8 require abs(scaleRatio - 1) <= 1e-9;
     *  - HipHop/Pop require scaledInBars / outgoingBars >= 0.75 (scoreStyle27 lines 639/665),
     *    and Pop additionally requires outgoingBars == recipeBars when recipeBars > 0.
     */
    fun numericAdmits(
        family: StrategyFamily,
        outgoingBars: Int,
        incomingBars: Int,
        relationshipIndex: Int,
        styleId: Int = -1,
        recipeBars: Int = 0
    ): Boolean {
        if (relationshipIndex !in 0..2 || outgoingBars <= 0 || incomingBars <= 0) return false
        val mult = when (relationshipIndex) {
            0 -> 0.5
            2 -> 2.0
            else -> 1.0
        }
        val scaleRatio = mult * incomingBars.toDouble() / outgoingBars.toDouble()
        if (!scaleRatio.isFinite() || scaleRatio <= 0.0 || scaleRatio > 1.0 + EPSILON) return false
        val looseFamily = family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
            family == StrategyFamily.BEAT_MATCHED_POP
        if (!looseFamily && styleId != 8 && abs(scaleRatio - 1.0) > EPSILON) return false
        if (looseFamily) {
            val scaledInBars = scaledIncomingBars(incomingBars, relationshipIndex)
            if (scaledInBars <= 0 || scaledInBars.toDouble() / outgoingBars < 0.75) return false
            if (family == StrategyFamily.BEAT_MATCHED_POP && recipeBars > 0 && outgoingBars != recipeBars) {
                return false
            }
        }
        return true
    }

    /**
     * TahoePlanner27.resolveLane: region tempo rounded to a half BPM, then the
     * half-tempo delay-beat rule above 120 BPM, then
     * TahoeStyleCatalog27.resolveLaneRamps (LaneExpander.resolveRamps).
     * When [bpmOverride] / [delayBeatOverride] are supplied (scheduleRecipe shares the outgoing
     * tempo across both lanes), they take precedence over the per-lane computation.
     */
    fun resolveLaneRamps(
        style: StyleDef,
        outgoing: Boolean,
        regionStartSec: Double,
        regionEndSec: Double,
        beatSpan: Long,
        bpmOverride: Double? = null,
        delayBeatOverride: Double? = null
    ): List<ResolvedRamp> {
        val computedBpm = Math.rint(120.0 * beatSpan.toDouble() / (regionEndSec - regionStartSec)) * 0.5
        val bpm = bpmOverride ?: computedBpm
        val delayBeat = delayBeatOverride ?: (60.0 / (if (bpm > 120.0) bpm * 0.5 else bpm))
        return LaneExpander.resolveRamps(style, outgoing, regionStartSec, regionEndSec, bpm, delayBeat)
    }

    /**
     * TahoeStepSchedule.alignedBeatSchedule27, or null when the target would fail to
     * build the shared schedule. [relationshipIndex] defaults to the index derived from
     * [Candidate.relationship] on [incoming] so existing callers compile unchanged.
     */
    fun alignedBeatSchedule27(
        outgoing: Candidate,
        incoming: Candidate,
        outgoingRamps: List<ResolvedRamp>,
        incomingRamps: List<ResolvedRamp>,
        outgoingDownbeats: List<Double>,
        incomingDownbeats: List<Double>,
        outgoingPrevious: PlaybackEndState? = null,
        incomingPrevious: PlaybackEndState? = null,
        relationshipIndex: Int = when {
            incoming.relationship < 1.0 -> 0
            incoming.relationship > 1.0 -> 2
            else -> 1
        },
        @Suppress("UNUSED_PARAMETER") maxIncomingCap: Double = 60.0
    ): AlignedSchedule? = aligned(
        outgoing, incoming, outgoingRamps, incomingRamps,
        outgoingDownbeats, incomingDownbeats, outgoingPrevious, incomingPrevious,
        relationshipIndex, candidateBeatCount(outgoing), candidateBeatCount(incoming)
    ).schedule

    /**
     * Full target admission for one candidate pair. Mirrors
     * TahoePlanner27.scheduleRecipe: numeric gate on beat spans, shared outgoing-bpm
     * lane ramp resolution, ramp compatibility, then aligned schedule construction.
     */
    fun scheduleRecipe(
        family: StrategyFamily,
        style: StyleDef?,
        outgoing: Candidate,
        incoming: Candidate,
        relationshipIndex: Int,
        outgoingSong: SongView,
        incomingSong: SongView,
        outgoingPrevious: PlaybackEndState? = null,
        incomingPrevious: PlaybackEndState? = null,
        recipeBars: Int = 0,
        @Suppress("UNUSED_PARAMETER") maxIncomingCap: Double = 60.0
    ): Result {
        val outgoingDownbeats = downbeatSongTimes(outgoing, outgoingSong.downbeatTimes)
        val incomingDownbeats = downbeatSongTimes(incoming, incomingSong.downbeatTimes)
        val outgoingBars = if (outgoing.firstNonShort >= 0 && outgoing.lastNonShort >= outgoing.firstNonShort) {
            outgoing.lastNonShort - outgoing.firstNonShort
        } else {
            (outgoingDownbeats.size - 1).coerceAtLeast(0)
        }
        val incomingBars = if (incoming.firstNonShort >= 0 && incoming.lastNonShort >= incoming.firstNonShort) {
            incoming.lastNonShort - incoming.firstNonShort
        } else {
            (incomingDownbeats.size - 1).coerceAtLeast(0)
        }
        val scaledInBars = if (relationshipIndex in 0..2) {
            scaledIncomingBars(incomingBars, relationshipIndex)
        } else {
            0
        }
        fun numericResult(outcome: Outcome, failure: Failure) = Result(
            outcome = outcome,
            failure = failure,
            outgoingBars = outgoingBars,
            incomingBars = incomingBars,
            scaledIncomingBars = scaledInBars
        )

        if (relationshipIndex !in 0..2) {
            return numericResult(Outcome.REJECTED, Failure.NUMERIC_BARS)
        }
        val outBeats = outgoingSong.beatSpan(outgoing)
        val inBeats = incomingSong.beatSpan(incoming)
        if (outBeats == null || inBeats == null) {
            return numericResult(Outcome.UNDECIDED, Failure.EVENT_SPAN_MISSING)
        }
        val mult = when (relationshipIndex) {
            0 -> 0.5
            2 -> 2.0
            else -> 1.0
        }
        val scaleRatio = mult * inBeats.toDouble() / outBeats.toDouble()
        val looseFamily = family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
            family == StrategyFamily.BEAT_MATCHED_POP
        val numericOk = outBeats > 0L && inBeats > 0L &&
            scaleRatio.isFinite() && scaleRatio > 0.0 && scaleRatio <= 1.0 + EPSILON &&
            (looseFamily || style?.id == 8 || abs(scaleRatio - 1.0) <= EPSILON) &&
            !(family == StrategyFamily.BEAT_MATCHED_POP && recipeBars > 0 && outgoingBars != recipeBars)
        if (!numericOk) {
            return numericResult(Outcome.REJECTED, Failure.NUMERIC_BARS)
        }
        // Local soft edge: StyleCatalog.EMPTY fixtures keep numeric-only admission.
        if (style == null) {
            return numericResult(Outcome.UNDECIDED, Failure.STYLE_DATA_MISSING)
        }
        val outSpan = outgoing.endSec - outgoing.startSec
        if (!(outSpan > 0.0) || !outSpan.isFinite()) {
            return numericResult(Outcome.REJECTED, Failure.INVALID_LANE_SPAN)
        }
        // 26B131 0x2b5e7d5ac.c:117-120: compute bpm/delayBeat once from OUTGOING for both lanes.
        val computedBpm = Math.rint(120.0 * outBeats.toDouble() / outSpan) * 0.5
        val sharedBpm = if (computedBpm.isFinite() && computedBpm > 0.0) computedBpm else 120.0
        val sharedDelayBeat = 60.0 / (if (sharedBpm > 120.0) sharedBpm * 0.5 else sharedBpm)
        val outgoingRamps = resolveLaneRamps(
            style, true, outgoing.startSec, outgoing.endSec, outBeats, sharedBpm, sharedDelayBeat
        )
        val incomingRamps = resolveLaneRamps(
            style, false, incoming.startSec, incoming.endSec, inBeats, sharedBpm, sharedDelayBeat
        )
        val alignment = aligned(
            outgoing, incoming, outgoingRamps, incomingRamps,
            outgoingDownbeats, incomingDownbeats, outgoingPrevious, incomingPrevious,
            relationshipIndex, outBeats, inBeats
        )
        val schedule = alignment.schedule
        if (schedule == null) {
            return Result(
                outcome = Outcome.REJECTED,
                failure = alignment.failure,
                outgoingBars = outgoingBars,
                incomingBars = incomingBars,
                scaledIncomingBars = scaledInBars,
                outgoingRamps = outgoingRamps,
                incomingRamps = incomingRamps
            )
        }
        return Result(
            outcome = Outcome.ADMITTED,
            failure = Failure.NONE,
            outgoingBars = outgoingBars,
            incomingBars = incomingBars,
            scaledIncomingBars = scaledInBars,
            outgoingRamps = outgoingRamps,
            incomingRamps = incomingRamps,
            schedule = schedule
        )
    }

    private fun candidateBeatCount(candidate: Candidate): Long =
        if (candidate.firstBeat >= 0 && candidate.lastBeat >= candidate.firstBeat) {
            (candidate.lastBeat - candidate.firstBeat).toLong()
        } else {
            (candidate.lastIndex - candidate.firstIndex).toLong() * 4L
        }

    private fun scaledIncomingBars(incomingBars: Int, relationshipIndex: Int): Int = when (relationshipIndex) {
        0 -> incomingBars / 2
        2 -> incomingBars * 2
        else -> incomingBars
    }

    private data class AlignResult(val schedule: AlignedSchedule?, val failure: Failure)

    /** Port of TahoeStepSchedule.alignedBeatSchedule27 (lines 188-337) with an explicit failure reason. */
    private fun aligned(
        outgoing: Candidate,
        incoming: Candidate,
        outgoingRamps: List<ResolvedRamp>,
        incomingRamps: List<ResolvedRamp>,
        outgoingDownbeats: List<Double>,
        incomingDownbeats: List<Double>,
        outgoingPrevious: PlaybackEndState?,
        incomingPrevious: PlaybackEndState?,
        relationshipIndex: Int,
        outBeats: Long,
        inBeats: Long
    ): AlignResult {
        val outSpan = outgoing.endSec - outgoing.startSec
        val inSpan = incoming.endSec - incoming.startSec
        if (!(outSpan > 0.0) || !(inSpan > 0.0) ||
            !outSpan.isFinite() || !inSpan.isFinite()
        ) {
            return AlignResult(null, Failure.INVALID_LANE_SPAN)
        }
        if (relationshipIndex !in 0..2 || outBeats <= 0L || inBeats <= 0L) {
            return AlignResult(null, Failure.NUMERIC_BARS)
        }
        val outRate = LaneExpander.timeStretchRamp(outgoingRamps)
        val inRate = LaneExpander.timeStretchRamp(incomingRamps)
        if (outRate == null || inRate == null) {
            return AlignResult(null, Failure.MISSING_TIME_STRETCH_RAMP)
        }
        if (outRate.curve != Curve.LINEAR || inRate.curve != Curve.LINEAR) {
            return AlignResult(null, Failure.RATE_CURVE_NOT_LINEAR)
        }
        val unityRate = outRate.startValue == 1.0 && outRate.endValue == 1.0 &&
            inRate.startValue == 1.0 && inRate.endValue == 1.0
        val standardRamp = outRate.startValue == 1.0 && outRate.endValue == 2.0 &&
            inRate.startValue == 2.0 && inRate.endValue == 1.0
        if (!unityRate && !standardRamp) {
            return AlignResult(null, Failure.RATE_ENDPOINT_MISMATCH)
        }
        val from = outRate.startSec
        val to = outRate.endSec
        val inFrom = inRate.startSec
        val inTo = inRate.endSec
        if (!(from >= outgoing.startSec && to > from && to <= outgoing.endSec) ||
            !(inFrom >= incoming.startSec && inTo > inFrom && inTo <= incoming.endSec) ||
            abs((from - outgoing.startSec) / outSpan - (inFrom - incoming.startSec) / inSpan) > WINDOW_EPSILON ||
            abs((to - outgoing.startSec) / outSpan - (inTo - incoming.startSec) / inSpan) > WINDOW_EPSILON
        ) {
            return AlignResult(null, Failure.RATE_WINDOW_MISALIGNED)
        }

        val mult = when (relationshipIndex) {
            0 -> 0.5
            2 -> 2.0
            else -> 1.0
        }
        val scaleRatio = mult * inBeats.toDouble() / outBeats.toDouble()
        if (!(scaleRatio > 0.0) || !scaleRatio.isFinite()) {
            return AlignResult(null, Failure.NUMERIC_BARS)
        }
        val scaledInSpan = inSpan / scaleRatio
        val outExitRate = if (unityRate) 1.0 else outSpan / scaledInSpan
        val inStartRate = if (unityRate) 1.0 else scaledInSpan / outSpan
        if (!(outExitRate > 0.0) || !(inStartRate > 0.0) ||
            !outExitRate.isFinite() || !inStartRate.isFinite()
        ) {
            return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
        }

        val outClock = if (unityRate) {
            BeatRatePlan.of(listOf(ScheduleRateRamp(outgoing.startSec, outgoing.endSec, 1.0, 1.0)))
        } else {
            BeatRatePlan.of(
                listOf(
                    ScheduleRateRamp(from, to, 1.0, outExitRate),
                    ScheduleRateRamp(to, outgoing.endSec, outExitRate, outExitRate)
                )
            )
        }
        val inClock = if (unityRate) {
            BeatRatePlan.of(listOf(ScheduleRateRamp(incoming.startSec, incoming.endSec, 1.0, 1.0)))
        } else {
            BeatRatePlan.of(
                listOf(
                    ScheduleRateRamp(inFrom, inTo, inStartRate, 1.0),
                    ScheduleRateRamp(inTo, incoming.endSec, 1.0, 1.0)
                )
            )
        }

        val outDuration = outClock.durationFor(outgoing.startSec, outgoing.endSec)
        val inDuration = inClock.durationFor(incoming.startSec, incoming.endSec)
        if (!outDuration.isFinite() || !inDuration.isFinite() ||
            outDuration < DEFAULT_STEP_SECONDS || inDuration < DEFAULT_STEP_SECONDS ||
            outDuration / DEFAULT_STEP_SECONDS >= SCHEDULE_CAPACITY.toDouble()
        ) {
            return AlignResult(null, Failure.SCHEDULE_DURATION_OUT_OF_RANGE)
        }
        var inTransitionStart = maxOf(0.0, outDuration - inDuration)
        if (inTransitionStart <= EPSILON) inTransitionStart = 0.0

        val outAnchors = TreeSet<Double>()
        outAnchors.add(0.0)
        outAnchors.add(outDuration)
        outAnchors.add(outClock.durationFor(outgoing.startSec, from))
        outAnchors.add(outClock.durationFor(outgoing.startSec, to))
        if (inTransitionStart > 0.0) outAnchors.add(inTransitionStart)
        for (time in outgoingDownbeats) {
            if (time > outgoing.startSec && time < outgoing.endSec) {
                outAnchors.add(outClock.durationFor(outgoing.startSec, time))
            }
        }

        val inAnchors = TreeSet<Double>()
        inAnchors.add(inTransitionStart)
        inAnchors.add(outDuration)
        val inFromT = inTransitionStart + inClock.durationFor(incoming.startSec, inFrom)
        val inToT = inTransitionStart + inClock.durationFor(incoming.startSec, inTo)
        inAnchors.add(inFromT)
        inAnchors.add(inToT)
        for (time in incomingDownbeats) {
            if (time > incoming.startSec && time < incoming.endSec) {
                val t = inTransitionStart + inClock.durationFor(incoming.startSec, time)
                if (t > inTransitionStart && t < outDuration) {
                    inAnchors.add(t)
                    outAnchors.add(t)
                }
            }
        }

        val outStepsGrid = TreeSet<Double>(StepSchedule.boundaries(ArrayList(outAnchors), DEFAULT_STEP_SECONDS))
        outStepsGrid.add(outClock.durationFor(outgoing.startSec, from))
        outStepsGrid.add(outClock.durationFor(outgoing.startSec, to))
        if (inTransitionStart > 0.0) outStepsGrid.add(inTransitionStart)

        val inStepsGrid = TreeSet<Double>(StepSchedule.boundaries(ArrayList(inAnchors), DEFAULT_STEP_SECONDS))
        inStepsGrid.add(inFromT)
        inStepsGrid.add(inToT)

        val outStretched = stretchedOrigin(outgoing.startSec, outgoingPrevious)
        val inStretched = stretchedOrigin(incoming.startSec, incomingPrevious)
        if (!outStretched.isFinite() || !inStretched.isFinite()) {
            return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
        }

        val outgoingSteps = ArrayList<Step>()
        var prevOutTime = 0.0
        var prevOut = outgoing.startSec
        for (time in outStepsGrid) {
            if (time - prevOutTime <= EPSILON) continue
            val songOut = if (abs(time - outDuration) <= EPSILON) {
                outgoing.endSec
            } else {
                outClock.songAtOutput(outgoing.startSec, time)
            }
            if (!(songOut > prevOut)) return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
            val outStep = Step(
                songStart = prevOut,
                songEnd = songOut,
                stretchedStart = outStretched + prevOutTime,
                stretchedEnd = outStretched + time,
                transitionStart = prevOutTime,
                transitionEnd = time
            )
            if (!(outStep.rate > 0.0) || !outStep.rate.isFinite()) {
                return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
            }
            outgoingSteps.add(outStep)
            prevOutTime = time
            prevOut = songOut
        }
        if (abs(prevOutTime - outDuration) > EPSILON || outgoingSteps.size > SCHEDULE_CAPACITY) {
            return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
        }

        val incomingSteps = ArrayList<Step>()
        var prevInTime = inTransitionStart
        var prevIn = incoming.startSec
        for (time in inStepsGrid) {
            if (time - prevInTime <= EPSILON) continue
            val songIn = if (abs(time - outDuration) <= EPSILON) {
                incoming.endSec
            } else {
                inClock.songAtOutput(incoming.startSec, time - inTransitionStart)
            }
            if (!(songIn > prevIn)) return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
            val inStep = Step(
                songStart = prevIn,
                songEnd = songIn,
                stretchedStart = inStretched + (prevInTime - inTransitionStart),
                stretchedEnd = inStretched + (time - inTransitionStart),
                transitionStart = prevInTime,
                transitionEnd = time
            )
            if (!(inStep.rate > 0.0) || !inStep.rate.isFinite()) {
                return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
            }
            incomingSteps.add(inStep)
            prevInTime = time
            prevIn = songIn
        }
        if (abs(prevInTime - outDuration) > EPSILON || incomingSteps.size > SCHEDULE_CAPACITY) {
            return AlignResult(null, Failure.INVALID_STEP_SCHEDULE)
        }
        return AlignResult(
            AlignedSchedule(
                outgoing = outgoingSteps,
                incoming = incomingSteps,
                durationSeconds = outDuration
            ),
            Failure.NONE
        )
    }

    private fun stretchedOrigin(song: Double, previous: PlaybackEndState?): Double =
        if (previous == null) song else song + (previous.stretchedSong - previous.song)
}

/** Target TahoeDuration.RateRamp field order for the schedule clock. */
private data class ScheduleRateRamp(
    val start: Double,
    val end: Double,
    val startRate: Double,
    val endRate: Double
)

/**
 * Minimal port of TahoeBeatRatePlan (stage2/android/src/TahoeBeatRatePlan.java): only
 * the forward duration and inverse song mapping used by alignedBeatSchedule27.
 */
private class BeatRatePlan private constructor(
    private val start: DoubleArray,
    private val end: DoubleArray,
    private val from: DoubleArray,
    private val to: DoubleArray,
    private val stepped: Boolean
) {
    companion object {
        fun of(ramps: List<ScheduleRateRamp>): BeatRatePlan {
            val valid = ramps.filter {
                it.start.isFinite() && it.end.isFinite() &&
                    it.startRate.isFinite() && it.endRate.isFinite() &&
                    it.startRate > 0.0 && it.endRate > 0.0
            }.sortedBy { it.start }
            val n = valid.size
            val start = DoubleArray(n)
            val end = DoubleArray(n)
            val from = DoubleArray(n)
            val to = DoubleArray(n)
            for (index in 0 until n) {
                val ramp = valid[index]
                start[index] = ramp.start
                // Reversed endpoints collapse to their midpoint, matching the resolver.
                end[index] = if (ramp.end >= ramp.start) ramp.end else (ramp.start + ramp.end) / 2.0
                from[index] = ramp.startRate
                to[index] = ramp.endRate
            }
            val constantSteps = n > 0 && (0 until n).all { from[it] == to[it] }
            return BeatRatePlan(start, end, from, to, constantSteps)
        }
    }

    /** Instantaneous rate at a song position; unit outside every ramp window. */
    fun rateAtSong(song: Double): Double {
        if (!song.isFinite() || start.isEmpty()) return 1.0
        val index = segment(song)
        if (index < 0) return 1.0
        val span = end[index] - start[index]
        if (span <= 0.0) return to[index]
        val position = (song - start[index]) / span
        if (position <= 0.0) return from[index]
        if (position >= 1.0) return to[index]
        return from[index] + (to[index] - from[index]) * position
    }

    /** Output seconds consumed by the song span [fromSong, toSong]. */
    fun durationFor(fromSong: Double, toSong: Double): Double {
        if (!fromSong.isFinite() || !toSong.isFinite() || toSong <= fromSong) return 0.0
        if (start.isEmpty()) return toSong - fromSong
        var total = 0.0
        var cursor = fromSong
        var index = 0
        while (index < start.size && cursor < toSong) {
            if (end[index] > cursor) {
                if (start[index] > cursor) {
                    val gapEnd = minOf(start[index], toSong)
                    total += gapEnd - cursor
                    cursor = gapEnd
                    if (cursor >= toSong) break
                }
                val spanEnd = minOf(toSong, end[index])
                if (spanEnd > cursor) {
                    total += integral(cursor, spanEnd, index)
                    cursor = spanEnd
                }
            }
            index++
        }
        if (cursor < toSong) total += toSong - cursor
        return total
    }

    /** Song position after [outputSeconds] of playback starting at [songOrigin]. */
    fun songAtOutput(songOrigin: Double, outputSeconds: Double): Double {
        if (!songOrigin.isFinite() || !outputSeconds.isFinite() || outputSeconds <= 0.0) {
            return songOrigin
        }
        if (start.isEmpty()) return songOrigin + outputSeconds
        if (stepped) {
            var remaining = outputSeconds
            var cursor = songOrigin
            for (index in start.indices) {
                if (end[index] <= cursor) continue
                val spanStart = maxOf(cursor, start[index])
                if (spanStart > cursor) {
                    val gap = spanStart - cursor
                    if (remaining <= gap) return cursor + remaining
                    remaining -= gap
                    cursor = spanStart
                }
                val cost = (end[index] - cursor) / from[index]
                if (remaining <= cost) return cursor + remaining * from[index]
                remaining -= cost
                cursor = end[index]
            }
            return cursor + remaining
        }
        var remaining = outputSeconds
        var cursor = songOrigin
        for (index in start.indices) {
            val spanStart = maxOf(cursor, start[index])
            if (end[index] <= cursor) continue
            if (spanStart > cursor) {
                val gap = spanStart - cursor
                if (remaining <= gap) return cursor + remaining
                remaining -= gap
                cursor = spanStart
            }
            val spanEnd = end[index]
            if (spanEnd <= cursor) continue
            if (remaining <= durationFor(cursor, spanEnd)) {
                var low = cursor
                var high = spanEnd
                repeat(48) {
                    val mid = (low + high) / 2.0
                    if (durationFor(cursor, mid) < remaining) low = mid else high = mid
                }
                return (low + high) / 2.0
            }
            remaining -= integral(cursor, spanEnd, index)
            cursor = spanEnd
        }
        return cursor + remaining
    }

    private fun segment(song: Double): Int {
        var low = 0
        var high = start.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            when {
                song < start[mid] -> high = mid - 1
                song > end[mid] || (song == end[mid] && mid < start.size - 1) -> low = mid + 1
                else -> {
                    found = mid
                    break
                }
            }
        }
        return found
    }

    /** Analytic integral of ds / rate over one linear-rate segment. */
    private fun integral(a: Double, b: Double, index: Int): Double {
        if (from[index] == to[index]) return (b - a) / from[index]
        val span = end[index] - start[index]
        if (span <= 0.0) return (b - a) / to[index]
        val beta = (to[index] - from[index]) / span
        val rateA = rateAtSong(a)
        val rateB = rateAtSong(b)
        if (abs(beta) < 1e-12 || rateA <= 0.0 || rateB <= 0.0) {
            val mean = (rateA + rateB) / 2.0
            return (b - a) / mean
        }
        return ln(rateB / rateA) / beta
    }
}
