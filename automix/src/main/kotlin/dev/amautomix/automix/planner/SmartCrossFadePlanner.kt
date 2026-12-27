package dev.amautomix.automix.planner

import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.snappedFlexDownbeats
import kotlin.math.abs

/**
 * Outgoing/incoming song-time regions of a Smart Cross-Fade candidate.
 * Mirrors `TahoeSmartCrossFade.StylingRegions`.
 */
data class SmartCrossFadeRegions(
    val outgoingStart: Double,
    val outgoingEnd: Double,
    val incomingStart: Double,
    val incomingEnd: Double
)

/**
 * The Smart Cross-Fade decision for one outgoing/incoming pair.
 *
 * [styleId] is one of the target Smart styles 3 / 33 / 4 / 44: 3/33 keep the incoming lane at
 * unity over the overlap while 4/44 ring it in over its first 2 s; the 3-vs-4 split is the
 * incoming section trend tag (accepted tags are 0x00..0x3F; tag 0 selects 3/33 and non-zero accepted
 * tags select 4/44), and the 33-vs-3 / 44-vs-4 split is `outgoingNonSilentSeconds >= 5 s`
 * (short tail -> 33/44).
 *
 * [regions] are the final, truncated styling regions; [score] is the positive candidate score
 * (`base + 0.001 * (outgoingEnd - incomingEnd)` for the late-to-early placement, where base is
 * 10.0 on CORE27 and 3.0 on CORE26);
 * [incomingTag] is the first incoming section's trend code and [outgoingNonSilentSeconds] is the
 * contiguous non-silent run at the last outgoing section's end.
 */
data class SmartCrossFadeDecision(
    val styleId: Int,
    val score: Double,
    val regions: SmartCrossFadeRegions,
    val incomingTag: Int,
    val outgoingNonSilentSeconds: Double
)

/**
 * Pure-Kotlin port of And-Mix `TahoeSmartCrossFade` and the Smart-candidate branch of
 * `TransitionDiagnostics.probeLoudnessRegions` (25G83, reference lines 5253-5395).
 *
 * The module decision is:
 *   1. outgoing: last outgoing song section + stable tail; the tail must show a consistent falling
 *      slope (outgoing tag 0x41);
 *   2. incoming: first incoming song section, its non-silent/rhythmic start and its trend tag;
 *   3. regions from [stylingRegionsFromSections], truncated to the outgoing track;
 *   4. placement check when a live outgoing position is supplied;
 *   5. outgoing non-silent duration and scores for styles 3/33/4/44; the highest strictly positive
 *      score wins.
 *
 * Not ported because the module path does not use them: `stylingRegionsAt` / `stylingRegions`
 * and the no-duration `incomingRhythmicStart(events)` overload (local diagnostic timeline path),
 * `TransitionTiming`, and `evaluateOutgoingLoudnessGate` (already ported as
 * [dev.amautomix.automix.model.LoudnessModel.outgoingLoudnessGate]).
 *
 * Input-model and policy notes:
 *  - The 0.5/0.5 tail smoothing (25G83 0x27ecaf48c) and the direction-change consistency test
 *    (25G83 0x27ecaf190) match the traced reference helpers.
 *  - Smart sections and the `incomingRhythmicStart` section anchor come from the phrase-grid-snapped
 *    `sectionBoundary` downbeats of `TahoeFlexEvent.songStructure` when
 *    [TransitionInfo.flexEvents] is present; tracks without flexml data fall back to
 *    [TransitionInfo.sections] and the reconstructed event stream (see [incomingRhythmicStart]).
 *  - Regions and side durations use the catalog/planning durations (target leadMs/followMs).
 *    Placement uses the observed outgoing asset duration when known and falls back to the catalog
 *    duration otherwise, matching target `assetProjection = assetDurationUs == null ?
 *    catalogProjection : outgoingAfterPlacement(..., assetDurationUs)` (TransitionDiagnostics
 *    5345-5349). When an observed incoming asset duration is supplied, `incomingEnd` must also fit
 *    inside it (target `TahoePolicyRequest.incomingInSong`).
 *  - `incomingStart` is `max(nonSilentStart, rhythmicStart)` when both are finite, matching both
 *    the policy path in `TransitionDiagnostics.probeLoudnessRegions` and the updated
 *    `TahoeSmartCrossFade.stylingRegionsAt` (which now also combines the two via max).
 */
object SmartCrossFadePlanner {
    /** Slope window used by [stableDurationBeforeFadeOut] (TahoeSmartCrossFade.WINDOW_SECONDS). */
    const val WINDOW_SECONDS: Double = 1.0

    /** Beat outgoing candidate average loudness gate threshold (TahoeSmartCrossFade.MIN_AVG_LOUDNESS). */
    const val MIN_AVG_LOUDNESS: Double = -30.0

    /** Smart non-silent prefix threshold in dB (TahoeSmartCrossFade.NON_SILENT_THRESHOLD_DB). */
    const val NON_SILENT_THRESHOLD_DB: Double = -60.0

    /** Fade-rate threshold in dB/s (TahoeSmartCrossFade.MAX_FADE_RATE). */
    const val MAX_FADE_RATE: Double = 1.0

    /** Strong trend delta in dB (TahoeSmartCrossFade.TREND_DELTA_DB). */
    const val TREND_DELTA_DB: Double = 6.0

    /** Trend deadband in dB for the consistency bit (TahoeSmartCrossFade.TREND_DEADBAND_DB). */
    const val TREND_DEADBAND_DB: Double = 1.0

    /** Neutral incoming trend code (TahoeSmartCrossFade.TREND_NEUTRAL). */
    const val TREND_NEUTRAL: Int = 0x80

    /** Unavailable incoming trend code (TahoeSmartCrossFade.TREND_UNAVAILABLE). */
    const val TREND_UNAVAILABLE: Int = 0xFE

    /**
     * Maximum outgoing span used for the rhythmic-start look-ahead
     * (TahoeSmartCrossFade.MAX_OUTGOING_SECONDS and the literal 5.0 in TransitionDiagnostics).
     */
    const val MAX_OUTGOING_SECONDS: Double = 5.0

    /** `outgoingNonSilentSeconds >= 5` selects styles 3/4; shorter tails select 33/44. */
    const val LONG_TAIL_SECONDS: Double = 5.0

    /** Minimum Smart region duration (TahoeSmartCrossFade.MIN_TRUNCATED_SECONDS). */
    const val MIN_TRUNCATED_SECONDS: Double = 2.0

    /** Core 26 (25G83) base Smart candidate score (TahoeSmartCrossFade.BASE_STYLE_SCORE). */
    const val BASE_STYLE_SCORE: Double = 3.0

    /** Core 27 (26B131) base Smart candidate score (TahoeSmartCrossFade.BASE_STYLE_SCORE_27). */
    const val BASE_STYLE_SCORE_27: Double = 10.0

    /** Endpoint weight on `outgoingEnd - incomingEnd` (TahoeSmartCrossFade.END_TIME_SCORE_WEIGHT). */
    const val END_TIME_SCORE_WEIGHT: Double = 0.001

    /** Default Smart placement safety margin in seconds (TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS). */
    const val DEFAULT_SAFETY_MARGIN_SECONDS: Double = 10.5

    private const val BEAT_SCALE: Int = 0
    private const val BAR_SCALE: Int = 1
    private const val SEGMENT_SCALE: Int = 2
    private const val SECTION_SCALE: Int = 3

    /** One scored Smart style; mirrors `TahoeSmartCrossFade.CandidateScore`. */
    data class CandidateScore(val style: Int, val score: Double)

    /** `TahoeSmartCrossFade.AfterPlacement`: outcome of the live outgoing-position check. */
    enum class AfterPlacement { UNKNOWN, INVALID_REQUEST, NO_REGIONS, TOO_EARLY, ALLOWED }

    /**
     * Runs the target Smart candidate decision for one outgoing/incoming pair.
     *
     * Returns null whenever the target would not publish Smart: missing/empty or non-finite
     * loudness, no sections, no falling outgoing trend, a region shorter than 2 s or longer than
     * the incoming remainder, invalid/too-late placement, or no positive score.
     *
     * Durations are the caller's planning/catalog durations (the reference's leadMs/followMs),
     * used for region clamping and scoring. Placement mirrors the target arming gate:
     * `assetProjection = assetDurationUs == null ? catalogProjection : outgoingAfterPlacement(...,
     * assetDurationUs)` (stage2 TransitionDiagnostics 5345-5349), and Smart is armed only when that
     * projection is ALLOWED (5424-5429, plus `SmartRequest.withCandidate`). A known current
     * position is therefore validated against the observed asset duration when known and against
     * the catalog duration otherwise. A missing current position is UNKNOWN (catalogProjection is
     * UNKNOWN without an outgoingUs), and target providerComplete requires an ALLOWED projection
     * (stage2 5367, 5412), so it rejects the candidate even when no observed asset duration is
     * known. [observedIncomingDurationSeconds], when supplied, also requires
     * `incomingEnd <= observed incoming duration` (target `TahoePolicyRequest.incomingInSong`).
     * [lateToEarly] and [core] are forwarded to [scoreCandidates]. [safetyMarginSeconds] defaults
     * to 0.0 for fixture compatibility; live placement should pass
     * [DEFAULT_SAFETY_MARGIN_SECONDS] (upstream TransitionDiagnostics passes 10.5 s).
     */
    fun plan(
        outgoing: TransitionInfo,
        outgoingLoudness: List<LoudnessSample>,
        outgoingDurationSeconds: Double,
        incoming: TransitionInfo,
        incomingLoudness: List<LoudnessSample>,
        incomingDurationSeconds: Double,
        currentOutgoingPositionSeconds: Double? = null,
        lateToEarly: Boolean = true,
        observedOutgoingDurationSeconds: Double? = null,
        observedIncomingDurationSeconds: Double? = null,
        core: PlannerCore = PlannerCore.CORE27,
        safetyMarginSeconds: Double = 0.0
    ): SmartCrossFadeDecision? {
        // probeLoudnessRegions rejects a pair without catalog durations before reading any map.
        if (!outgoingDurationSeconds.isFinite() || !(outgoingDurationSeconds > 0.0)) return null
        if (!incomingDurationSeconds.isFinite() || !(incomingDurationSeconds > 0.0)) return null
        if (outgoingLoudness.isEmpty() || incomingLoudness.isEmpty()) return null
        // TahoeDuration.loudnessMap returns null when any level is non-finite; the module then has
        // no lead/follow map and cannot publish Smart.
        if (hasNonFiniteSample(outgoingLoudness) || hasNonFiniteSample(incomingLoudness)) return null

        // Target TahoeFlexEvent.songStructure.sections are intervals between consecutive
        // phrase-grid-snapped sectionBoundary downbeats (not raw scale-3 markers). Use that
        // snapped view whenever flexEvents are supplied; otherwise fall back to TransitionInfo.sections.
        val outgoingSections = smartSections(outgoing)
        val incomingSections = smartSections(incoming)
        if (outgoingSections.isEmpty() || incomingSections.isEmpty()) return null
        val lastSection = outgoingSections.last()
        val firstSection = incomingSections.first()
        if (!isUsableSection(lastSection) || !isUsableSection(firstSection)) return null

        // Target loudness maps are time-ordered; sort once so every scan below sees ascending time.
        val outgoingSamples = outgoingLoudness.sortedBy { it.songTime }
        val incomingSamples = incomingLoudness.sortedBy { it.songTime }

        // ---- Outgoing: last section end + stable tail (TransitionDiagnostics 5253-5279). ----
        val lastSectionEnd = lastSection.endTime
        val stableSeconds = outgoingStableDurationOrdered(
            outgoingSamples,
            lastSection.startTime,
            lastSectionEnd
        )
        val outgoingTrend = sectionTrendTagOrdered(
            outgoingSamples,
            lastSection.startTime,
            lastSectionEnd,
            outgoing = true
        ) >= 0
        val stable = if (stableSeconds.isFinite()) maxOf(0.0, stableSeconds) else 0.0
        val outgoingSectionStart = lastSectionEnd + stable
        // The diagnostic computes outgoingSectionEnd = max(trackSeconds, start + 5s) and then
        // outgoingEnd = min(outgoingSectionEnd, trackSeconds). The clamp makes outgoingEnd the
        // track end, while the unclamped 5 s span is still what the incoming rhythmic search below
        // uses. Keep both values so the two roles stay distinct (the target behaves this way).
        val outgoingSectionEnd = maxOf(
            outgoingDurationSeconds,
            outgoingSectionStart + MAX_OUTGOING_SECONDS
        )
        val outgoingEnd = minOf(outgoingSectionEnd, outgoingDurationSeconds)
        val sectionMissing = !outgoingSectionStart.isFinite() ||
            !outgoingEnd.isFinite() ||
            !(outgoingEnd > outgoingSectionStart)

        // ---- Incoming: non-silent / rhythmic start and trend tag (5281-5312). ----
        val nonSilentStart = incomingNonSilentStartOrdered(
            incomingSamples,
            firstSection.startTime,
            firstSection.endTime
        )
        val outgoingSpan = outgoingSectionEnd - outgoingSectionStart
        val rhythmicStart = if (outgoingSpan.isFinite() && outgoingSpan > 0.0) {
            incomingRhythmicStart(incoming, outgoingSpan)
        } else {
            Double.NaN
        }
        val incomingStart = when {
            nonSilentStart.isFinite() && rhythmicStart.isFinite() ->
                maxOf(nonSilentStart, rhythmicStart)
            nonSilentStart.isFinite() -> nonSilentStart
            rhythmicStart.isFinite() -> rhythmicStart
            else -> Double.NaN
        }
        val incomingTag = sectionTrendTagOrdered(
            incomingSamples,
            firstSection.startTime,
            firstSection.endTime,
            outgoing = false
        )
        // Target: incomingTrend = isIncomingTrendAccepted(incomingTag), which accepts only
        // 0x00..0x3F (rejects neutral 0x80, falling 0x40/0x41 and unavailable 0xFE). Outgoing
        // sectionTrendTag returns 0x41 only for an accepted fading tail, else -1.
        val incomingTrend = isIncomingTrendAccepted(incomingTag)

        // ---- Styling regions, truncation, placement and score (5313-5384). ----
        if (sectionMissing || !outgoingTrend || !incomingTrend) return null

        val styling = stylingRegionsFromSections(
            outgoingStart = outgoingSectionStart,
            outgoingEnd = outgoingEnd,
            incomingStart = incomingStart,
            incomingTrackSeconds = incomingDurationSeconds
        ) ?: return null
        // The module path already clamps outgoingEnd to the track, so this re-clamp is defensive;
        // the target still runs truncateStylingRegions before placement and scoring.
        val truncated = truncateStylingRegions(styling, outgoingDurationSeconds) ?: return null

        val outgoingNonSilentSeconds = outgoingNonSilentDurationOrdered(
            outgoingSamples,
            lastSectionEnd
        )

        // Target arming projection: assetProjection = assetDurationUs == null ? catalogProjection
        // : outgoingAfterPlacement(..., assetDurationUs) (TransitionDiagnostics 5345-5349), and
        // only ALLOWED arms Smart (5412). catalogProjection is UNKNOWN when outgoingUs is absent,
        // and providerComplete requires assetProjection != UNKNOWN (5367); a missing current
        // position therefore rejects the candidate whether or not an observed asset is known.
        // A known position uses the observed asset duration when known, catalog otherwise.
        if (currentOutgoingPositionSeconds == null) return null
        val placementDuration = observedOutgoingDurationSeconds ?: outgoingDurationSeconds
        if (outgoingAfterPlacement(
                truncated, currentOutgoingPositionSeconds, placementDuration, safetyMarginSeconds
            ) != AfterPlacement.ALLOWED
        ) {
            return null
        }
        // Target TahoePolicyRequest.candidateBounds -> incomingInSong: the incoming region end must
        // fit inside the observed asset duration. A missing observed incoming duration is UNKNOWN
        // in the policy ledger; pure fixtures without asset information leave it unconstrained.
        if (observedIncomingDurationSeconds != null &&
            !(truncated.incomingEnd <= observedIncomingDurationSeconds)
        ) {
            return null
        }

        val scores = scoreCandidates(
            truncated,
            incomingTag,
            outgoingNonSilentSeconds,
            lateToEarly,
            core = core
        )
        var bestStyle = -1
        var bestScore = 0.0
        for (candidate in scores) {
            if (candidate.score.isFinite() && candidate.score > bestScore) {
                bestScore = candidate.score
                bestStyle = candidate.style
            }
        }
        if (bestStyle < 0) return null

        return SmartCrossFadeDecision(
            styleId = bestStyle,
            score = bestScore,
            regions = truncated,
            incomingTag = incomingTag,
            outgoingNonSilentSeconds = outgoingNonSilentSeconds
        )
    }

    /**
     * Section loudness trend tag (TahoeSmartCrossFade.sectionTrendTag, 25G83 0x27ecaed14 /
     * 0x27ecd6f20 and 26B131 0x2b5e83c18 / 0x2b5ebef80). [samples] are sorted by song time here.
     *
     * Outgoing: compares the mean of the section [start, end] with the mean of the tail
     * (samples exactly at `end` belong to the tail). Delegates to [computeTrendTag] with
     * (section, tail) windows and returns only a fading tag (0x41); everything else returns -1.
     *
     * Incoming: compares the section mean with the mean of the head [0, headEnd) (samples from
     * the map start through samples exactly at `start`) via [computeTrendTag] with
     * (head, section) windows. Possible codes are 0x00, 0x01, 0x40, 0x41, 0x80 or [TREND_UNAVAILABLE];
     * only 0x00/0x01 (0x00..0x3F) pass [isIncomingTrendAccepted].
     */
    fun sectionTrendTag(
        samples: List<LoudnessSample>,
        section: Section,
        outgoing: Boolean
    ): Int = sectionTrendTagOrdered(
        samples.sortedBy { it.songTime },
        section.startTime,
        section.endTime,
        outgoing
    )

    /**
     * TahoeSmartCrossFade.acceptsSectionTrend: outgoing accepts tag >= 0 (the fading 0x41 tag);
     * incoming accepts only [isIncomingTrendAccepted] (0x00..0x3F).
     */
    fun acceptsSectionTrend(
        samples: List<LoudnessSample>,
        section: Section,
        outgoing: Boolean
    ): Boolean {
        val tag = sectionTrendTag(samples, section, outgoing)
        return if (outgoing) tag >= 0 else isIncomingTrendAccepted(tag)
    }

    /**
     * 25G83 0x27ecd6f20:324-326 / 26B131 0x2b5ebef80:583-585: incoming trend accepts only
     * 0x00..0x3F (neutral 0x80, falling 0x40/0x41 and unavailable 0xFE are rejected).
     */
    fun isIncomingTrendAccepted(tag: Int): Boolean = tag >= 0 && tag <= 0x3F

    /**
     * Legacy delta/consistency bit retained for existing external callers. New trend tags use
     * OLS slope + consistency via [computeTrendTag] / classifySlope instead of this delta bit.
     */
    fun consistencyBit(delta: Double, consistent: Boolean): Int {
        if (abs(delta) < TREND_DEADBAND_DB) return 1
        if (!consistent) return 1
        return if (delta < 0.0) 2 else 0
    }

    /**
     * 25G83 0x27ecaed14 / 0x27ecaee08 / 0x27ecaee80; 26B131 0x2b5e83c18 / 0x2b5e83d14 / 0x2b5e83d8c
     * (TahoeSmartCrossFade.computeTrendTag) over index ranges [firstStart, firstEnd) and
     * [secondStart, secondEnd) in [samples] (sorted by song time).
     *
     * delta = mean(second) - mean(first); non-finite delta or empty ranges return
     * [TREND_UNAVAILABLE]. For delta >= +6 dB, slope and consistency come from the FIRST window
     * (0x00 when consistently rising, else 0x01). For delta in (-6, +6), returns [TREND_NEUTRAL].
     * For delta <= -6 dB (inclusive -6), slope and consistency come from the SECOND window
     * (0x41 when consistently falling, else 0x40).
     */
    fun computeTrendTag(
        samples: List<LoudnessSample>,
        firstStart: Int,
        firstEnd: Int,
        secondStart: Int,
        secondEnd: Int
    ): Int {
        if (firstStart < 0 || secondStart < 0 ||
            firstStart >= firstEnd || secondStart >= secondEnd ||
            firstEnd > samples.size || secondEnd > samples.size
        ) {
            return TREND_UNAVAILABLE
        }
        val delta = meanLevel(samples, secondStart, secondEnd) - meanLevel(samples, firstStart, firstEnd)
        if (!delta.isFinite()) return TREND_UNAVAILABLE
        return computeTrendTag(
            delta = delta,
            firstSlope = loudnessSlope(samples, firstStart, firstEnd, Double.POSITIVE_INFINITY),
            firstConsistent = hasConsistentTrend(samples, firstStart, firstEnd),
            secondSlope = loudnessSlope(samples, secondStart, secondEnd, Double.POSITIVE_INFINITY),
            secondConsistent = hasConsistentTrend(samples, secondStart, secondEnd)
        )
    }

    /**
     * Pure formula overload of [computeTrendTag] taking explicit delta and per-window OLS slope /
     * consistency inputs (slope of the first window for delta >= +6, slope of the second window
     * for delta <= -6). Kept separate from sample indexing for direct unit tests.
     */
    fun computeTrendTag(
        delta: Double,
        firstSlope: Double,
        firstConsistent: Boolean,
        secondSlope: Double,
        secondConsistent: Boolean
    ): Int {
        if (!delta.isFinite()) return TREND_UNAVAILABLE
        if (delta >= TREND_DELTA_DB) {
            return if (classifySlope(firstSlope, firstConsistent) == 0) 0x00 else 0x01
        }
        if (delta > -TREND_DELTA_DB) return TREND_NEUTRAL
        return 0x40 or (if (classifySlope(secondSlope, secondConsistent) == 2) 1 else 0)
    }

    /** 25G83 0x27ecaf460 / 26B131 0x2b5e84430: 0 = consistent rising slope (slope >= 1.0), 2 = consistent falling slope (slope <= -1.0), 1 = flat/inconsistent/NaN. */
    private fun classifySlope(slope: Double, consistent: Boolean): Int {
        if (!slope.isFinite() || abs(slope) < TREND_DEADBAND_DB || !consistent) return 1
        return if (slope < 0.0) 2 else 0
    }

    /**
     * 25G83 0x27ecd9860 / 26B131 0x2b5ec1b34: only accepted incoming tags (0x00..0x3F) select a
     * style; all rejected codes (0x40, 0x41, 0x80 neutral, 0xFE unavailable, negative) return -1.
     * Among accepted tags, tag 0 selects 3/33 and non-zero tags (0x01..0x3F) select 4/44; a
     * non-silent outgoing run of at least 5 s selects 3/4, a shorter run selects 33/44.
     */
    fun preferredStyleFromTrend(incomingTag: Int, outgoingNonSilentSeconds: Double): Int {
        if (!isIncomingTrendAccepted(incomingTag)) return -1
        val longTail = outgoingNonSilentSeconds >= LONG_TAIL_SECONDS
        if ((incomingTag and 0xFF) == 0) return if (longTail) 3 else 33
        return if (longTail) 4 else 44
    }

    /**
     * TahoeSmartCrossFade.scoreCandidates: returns an empty list when [regions] is null or
     * [incomingTag] fails [isIncomingTrendAccepted]. Otherwise returns one positive candidate
     * score for the preferred style and 0.0 for the other three. With [lateToEarly] the score
     * carries the placement endpoint term `0.001 * (outgoingEnd - incomingEnd)`. Base score is
     * 10.0 for [PlannerCore.CORE27] (26B131) and 3.0 for [PlannerCore.CORE26] (25G83).
     */
    fun scoreCandidates(
        regions: SmartCrossFadeRegions?,
        incomingTag: Int,
        outgoingNonSilentSeconds: Double,
        lateToEarly: Boolean,
        core: PlannerCore = PlannerCore.CORE27
    ): List<CandidateScore> {
        if (regions == null || !isIncomingTrendAccepted(incomingTag)) return emptyList()
        val preferredStyle = preferredStyleFromTrend(incomingTag, outgoingNonSilentSeconds)
        val endTimeTerm = if (lateToEarly) regions.outgoingEnd - regions.incomingEnd else 0.0
        val base = if (core == PlannerCore.CORE27) BASE_STYLE_SCORE_27 else BASE_STYLE_SCORE
        val score = base + END_TIME_SCORE_WEIGHT * endTimeTerm
        return listOf(
            CandidateScore(3, if (preferredStyle == 3) score else 0.0),
            CandidateScore(33, if (preferredStyle == 33) score else 0.0),
            CandidateScore(4, if (preferredStyle == 4) score else 0.0),
            CandidateScore(44, if (preferredStyle == 44) score else 0.0)
        )
    }

    /**
     * Native Smart region builder (TahoeSmartCrossFade.stylingRegionsFromSections). The outgoing
     * span supplies the transition duration; the incoming region starts at [incomingStart] and is
     * aligned to the same duration. The outgoing end is not shortened to the incoming section
     * length and there is no 60 s cap; only the 2 s minimum and the incoming remainder apply.
     */
    fun stylingRegionsFromSections(
        outgoingStart: Double,
        outgoingEnd: Double,
        incomingStart: Double,
        incomingTrackSeconds: Double
    ): SmartCrossFadeRegions? {
        if (!outgoingStart.isFinite() || !outgoingEnd.isFinite() ||
            !incomingStart.isFinite() || !incomingTrackSeconds.isFinite() ||
            outgoingStart < 0.0 || outgoingEnd <= outgoingStart ||
            incomingStart < 0.0 || incomingTrackSeconds <= 0.0
        ) {
            return null
        }
        val duration = outgoingEnd - outgoingStart
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null
        if (incomingTrackSeconds - incomingStart < duration) return null
        return SmartCrossFadeRegions(
            outgoingStart = outgoingStart,
            outgoingEnd = outgoingEnd,
            incomingStart = incomingStart,
            incomingEnd = incomingStart + duration
        )
    }

    /**
     * TahoeSmartCrossFade.truncateStylingRegions: clamps the outgoing end to the track and keeps
     * the incoming side aligned to the resulting duration. Returns null when the outgoing start
     * is at/after the track end or the kept span is shorter than 2 s.
     */
    fun truncateStylingRegions(
        regions: SmartCrossFadeRegions?,
        outgoingTrackSeconds: Double
    ): SmartCrossFadeRegions? {
        if (regions == null || regions.outgoingStart >= outgoingTrackSeconds) return null
        val outgoingEnd = minOf(regions.outgoingEnd, outgoingTrackSeconds)
        val duration = outgoingEnd - regions.outgoingStart
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null
        return SmartCrossFadeRegions(
            outgoingStart = regions.outgoingStart,
            outgoingEnd = outgoingEnd,
            incomingStart = regions.incomingStart,
            incomingEnd = regions.incomingStart + duration
        )
    }

    /**
     * TahoeSmartCrossFade.outgoingAfterPlacement (25G83 0x27ec5754c / 0x2721dd674). A missing
     * position is UNKNOWN (checked first). A negative or non-finite [safetyMarginSeconds], or a
     * position outside [0, outgoingDurationSeconds] after adding the margin, is INVALID_REQUEST
     * and is validated before the region check. Smart is ALLOWED only while
     * `outgoingStart >= current + safetyMarginSeconds && outgoingEnd >= current + safetyMarginSeconds`,
     * hence TOO_EARLY for a position too close to or past the region start.
     */
    fun outgoingAfterPlacement(
        regions: SmartCrossFadeRegions?,
        currentOutgoingPositionSeconds: Double?,
        outgoingDurationSeconds: Double,
        safetyMarginSeconds: Double = 0.0
    ): AfterPlacement {
        if (currentOutgoingPositionSeconds == null) return AfterPlacement.UNKNOWN
        if (!safetyMarginSeconds.isFinite() || safetyMarginSeconds < 0.0) {
            return AfterPlacement.INVALID_REQUEST
        }
        val currentSeconds = currentOutgoingPositionSeconds
        val effectiveAfter = currentSeconds + safetyMarginSeconds
        if (!(currentSeconds >= 0.0 && effectiveAfter <= outgoingDurationSeconds)) {
            return AfterPlacement.INVALID_REQUEST
        }
        if (regions == null) return AfterPlacement.NO_REGIONS
        return if (regions.outgoingStart >= effectiveAfter && regions.outgoingEnd >= effectiveAfter) {
            AfterPlacement.ALLOWED
        } else {
            AfterPlacement.TOO_EARLY
        }
    }

    /**
     * TahoeSmartCrossFade.outgoingStableDuration: length of the stable prefix of the tail at and
     * after [section]'s end before a fade-out starts. The tail is smoothed with a 0.5/0.5
     * recursive average (the first smoothed value equals the first raw sample); the scan returns
     * the first time whose 1 s least-squares slope is <= -1 dB/s over a consistent trend.
     *
     * The 0.5/0.5 exponential tail smoothing is traced to 25G83 0x27ecaf48c / 26B131 0x2b5e8445c.
     *
     * Returns NaN when there is no tail sample, no sample inside [section.startTime,
     * section.endTime], or the first sample at/after the section start is already past the
     * section end (the reference's missing-map / missing-sample paths).
     */
    fun outgoingStableDuration(samples: List<LoudnessSample>, section: Section): Double =
        outgoingStableDurationOrdered(
            samples.sortedBy { it.songTime },
            section.startTime,
            section.endTime
        )

    /**
     * TahoeSmartCrossFade.outgoingNonSilentDuration (25G83 0x27ecd9694 / 0x27ecaf5e8, 26B131
     * 0x2b5ec1938 / 0x2b5e845a0): duration of the raw contiguous run of samples with level
     * > -60 dB ([NON_SILENT_THRESHOLD_DB]) starting at the first sample at/after [lastSectionEnd].
     * There is NO -30 dB mean or fade-rate gate on this Smart prefix (that gate belongs only to
     * Beat's LoudnessModel.outgoingLoudnessGate). A run with no qualifying sample (or a single
     * sample, whose end time equals its start time) yields 0.0. Empty samples / a non-finite end
     * map to the reference's null-map NaN.
     */
    fun outgoingNonSilentDuration(
        samples: List<LoudnessSample>,
        lastSectionEnd: Double
    ): Double = outgoingNonSilentDurationOrdered(
        samples.sortedBy { it.songTime },
        lastSectionEnd
    )

    /**
     * TahoeSmartCrossFade.incomingNonSilentStart: earliest time of the contiguous >
     * [NON_SILENT_THRESHOLD_DB] (-60 dB) run ending at the last sample before/at the first
     * section's start. A sample exactly at the section start replaces that anchor; an anchor at
     * or below -60 dB returns NaN. The scan only requires the first sample at/after the section
     * start to be no later than the section end.
     */
    fun incomingNonSilentStart(samples: List<LoudnessSample>, firstSection: Section): Double =
        incomingNonSilentStartOrdered(
            samples.sortedBy { it.songTime },
            firstSection.startTime,
            firstSection.endTime
        )

    /**
     * TahoeSmartCrossFade.incomingRhythmicStart(events, outgoingDuration): the rhythmic anchor
     * for the incoming start section. The reference searches the last two non-beat events before
     * the first phrase-grid-snapped `sectionBoundary` downbeat (from `TahoeFlexEvent.downbeats`),
     * in their original order: the earlier one is returned if it is within
     * [outgoingDurationSeconds] of the boundary, otherwise the later one, otherwise NaN. Beats
     * (scale 0) are skipped; a missing section boundary returns NaN.
     *
     * TransitionInfo mapping: when [TransitionInfo.flexEvents] is present, sectionStart is the
     * first snapped sectionBoundary downbeat time (via snappedFlexDownbeats) and preceding
     * non-beat events come from the real flexml stream. Without flexEvents, sectionStart falls
     * back to the first reconstructed scale-3 section boundary and non-beat events to the
     * section/downbeat/tempo-segment reconstruction (scale 2 segment markers are an approximation).
     */
    fun incomingRhythmicStart(incoming: TransitionInfo, outgoingDurationSeconds: Double): Double {
        val events = structureEvents(incoming)
        val sectionStart: Double = if (incoming.flexEvents.isNotEmpty()) {
            snappedFlexDownbeats(incoming.flexEvents).firstOrNull { it.sectionBoundary }?.time
                ?: return Double.NaN
        } else {
            var rawStart = Double.NaN
            for (event in events) {
                if (event.scale == SECTION_SCALE) {
                    rawStart = event.time
                    break
                }
            }
            rawStart
        }
        if (sectionStart.isNaN()) return Double.NaN

        var previous = Double.NaN
        var latest = Double.NaN
        for (event in events) {
            if (event.time >= sectionStart) break
            if (event.scale == BEAT_SCALE) continue
            previous = latest
            latest = event.time
        }
        // The reference checks the last two preceding non-beat events in their original order.
        if (sectionStart - previous <= outgoingDurationSeconds) return previous
        if (sectionStart - latest <= outgoingDurationSeconds) return latest
        return Double.NaN
    }

    // ---- internals ----

    /**
     * Target TahoeFlexEvent.songStructure.sections: intervals between consecutive
     * phrase-grid-snapped sectionBoundary downbeats when [TransitionInfo.flexEvents] is present
     * (note: needs >= 2 snapped section boundaries, so fewer yields an empty list). Falls back to
     * [TransitionInfo.sections] only for callers without flexEvents.
     */
    private fun smartSections(info: TransitionInfo): List<Section> {
        if (info.flexEvents.isNotEmpty()) {
            val boundaries = snappedFlexDownbeats(info.flexEvents).filter { it.sectionBoundary }
            return boundaries.zipWithNext().mapIndexed { index, (start, end) ->
                Section(start.time, end.time, index)
            }
        }
        return info.sections.sortedBy { it.startTime }
    }

    private data class StructureEvent(val time: Double, val scale: Int)

    /**
     * Reconstructs the FlexTempo event stream from TransitionInfo (see
     * [incomingRhythmicStart] for the scale mapping and the scale-2 approximation). The reference
     * event for a section boundary is a single scale-3 event, so a downbeat at a section boundary
     * is not added twice.
     */
    private fun structureEvents(info: TransitionInfo): List<StructureEvent> {
        if (info.flexEvents.isNotEmpty()) {
            // Real Apple videoEvents: scale 2 segment and scale 3 section markers are exact.
            return info.flexEvents.sortedBy { it.time }.map { StructureEvent(it.time, it.scale) }
        }
        val events = ArrayList<StructureEvent>()
        val sectionBoundaries = HashSet<Double>()
        for (section in info.sections) {
            sectionBoundaries.add(section.startTime)
            sectionBoundaries.add(section.endTime)
        }
        // Target tempo segments start on non-short events; the bridge's TempoSegment boundaries
        // are our available scale-2 approximation. Section markers take precedence at the same
        // time, and a segment marker replaces the bar marker at that time (one event per time).
        val segmentBoundaries = HashSet<Double>()
        for (index in 1 until info.tempoSegments.size) {
            segmentBoundaries.add(info.tempoSegments[index].startTime)
        }
        for (beat in info.beats) {
            if (beat.time !in sectionBoundaries && beat.time !in segmentBoundaries) {
                events.add(StructureEvent(beat.time, BEAT_SCALE))
            }
        }
        for (time in segmentBoundaries) {
            if (time !in sectionBoundaries) events.add(StructureEvent(time, SEGMENT_SCALE))
        }
        for (downbeat in info.downbeatList) {
            if (downbeat.time !in sectionBoundaries && downbeat.time !in segmentBoundaries) {
                events.add(StructureEvent(downbeat.time, BAR_SCALE))
            }
        }
        for (time in sectionBoundaries) events.add(StructureEvent(time, SECTION_SCALE))
        events.sortWith(compareBy<StructureEvent> { it.time }.thenBy { it.scale })
        return events
    }

    private fun sectionTrendTagOrdered(
        samples: List<LoudnessSample>,
        start: Double,
        end: Double,
        outgoing: Boolean
    ): Int {
        if (samples.isEmpty() || !start.isFinite() || !end.isFinite()) {
            return if (outgoing) -1 else TREND_UNAVAILABLE
        }
        val count = samples.size
        var sectionStart = 0
        while (sectionStart < count && samples[sectionStart].songTime < start) sectionStart++
        var sectionEnd = sectionStart
        while (sectionEnd < count && samples[sectionEnd].songTime <= end) sectionEnd++
        if (sectionStart == sectionEnd) return if (outgoing) -1 else TREND_UNAVAILABLE

        if (outgoing) {
            // Samples exactly at the section end belong to the tail.
            var tailStart = sectionEnd
            while (tailStart > sectionStart && samples[tailStart - 1].songTime == end) tailStart--
            if (tailStart == count) return -1
            val tag = computeTrendTag(samples, sectionStart, sectionEnd, tailStart, count)
            // 25G83 0x27ecd6f20:309-311 / 26B131 0x2b5ebef80:564-566:
            // tag <= 0xFD && (tag & 0xC0) == 0x40 && (tag & 0x3F) != 0 (accepts only 0x41).
            val fading = tag <= 0xFD && (tag and 0xC0) == 0x40 && (tag and 0x3F) != 0
            return if (fading) tag else -1
        }

        // headEnd is the first sample of the section after the section start.
        var headEnd = sectionStart
        while (headEnd < sectionEnd && samples[headEnd].songTime == start) headEnd++
        if (headEnd == 0) return TREND_UNAVAILABLE
        return computeTrendTag(samples, 0, headEnd, sectionStart, sectionEnd)
    }

    private fun outgoingStableDurationOrdered(
        samples: List<LoudnessSample>,
        sectionStart: Double,
        sectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !sectionStart.isFinite() || !sectionEnd.isFinite()) {
            return Double.NaN
        }
        val count = samples.size
        var firstSectionSample = 0
        while (firstSectionSample < count && samples[firstSectionSample].songTime < sectionStart) {
            firstSectionSample++
        }
        var firstTailSample = firstSectionSample
        while (firstTailSample < count && samples[firstTailSample].songTime < sectionEnd) {
            firstTailSample++
        }
        if (firstTailSample == count ||
            firstSectionSample == count ||
            samples[firstSectionSample].songTime > sectionEnd
        ) {
            return Double.NaN
        }
        // 0.5/0.5 tail smoothing; the first iteration averages the first raw sample with itself.
        val smoothed = ArrayList<LoudnessSample>(count - firstTailSample)
        var level = samples[firstTailSample].value
        for (index in firstTailSample until count) {
            val sample = samples[index]
            level = level * 0.5 + sample.value * 0.5
            smoothed.add(LoudnessSample(level, sample.songTime))
        }
        return stableDurationBeforeFadeOut(smoothed, 0, smoothed.size)
    }

    private fun stableDurationBeforeFadeOut(
        samples: List<LoudnessSample>,
        firstSample: Int,
        endSample: Int
    ): Double {
        if (firstSample >= endSample) return 0.0
        val start = samples[firstSample].songTime
        val lastStart = samples[endSample - 1].songTime - WINDOW_SECONDS
        for (index in firstSample until endSample) {
            val time = samples[index].songTime
            if (time > lastStart) break
            val slope = loudnessSlope(samples, index, endSample, time + WINDOW_SECONDS)
            if (slope <= -MAX_FADE_RATE && hasConsistentTrend(samples, index, endSample)) {
                return time - start
            }
        }
        return 0.0
    }

    private fun outgoingNonSilentDurationOrdered(
        samples: List<LoudnessSample>,
        lastSectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !lastSectionEnd.isFinite()) return Double.NaN
        val count = samples.size
        var first = 0
        while (first < count && samples[first].songTime < lastSectionEnd) first++
        var end = first
        while (end < count && samples[end].value > NON_SILENT_THRESHOLD_DB) end++
        if (end == first) return 0.0
        return samples[end - 1].songTime - samples[first].songTime
    }

    private fun incomingNonSilentStartOrdered(
        samples: List<LoudnessSample>,
        sectionStart: Double,
        sectionEnd: Double
    ): Double {
        if (samples.isEmpty() || !sectionStart.isFinite() || !sectionEnd.isFinite()) {
            return Double.NaN
        }
        val sampleCount = samples.size
        var index = 0
        var lastBeforeOrAtStart = -1
        while (index < sampleCount && samples[index].songTime < sectionStart) {
            lastBeforeOrAtStart = index
            index++
        }
        if (index == sampleCount || samples[index].songTime > sectionEnd) return Double.NaN
        if (samples[index].songTime == sectionStart) lastBeforeOrAtStart = index
        var start = Double.NaN
        var sample = lastBeforeOrAtStart
        while (sample >= 0) {
            if (samples[sample].value <= NON_SILENT_THRESHOLD_DB) break
            start = samples[sample].songTime
            sample--
        }
        return start
    }

    private fun meanLevel(samples: List<LoudnessSample>, start: Int, end: Int): Double {
        var sum = 0.0
        for (index in start until end) sum += samples[index].value
        return sum / (end - start)
    }

    /**
     * Least-squares slope in dB/s over samples [start, end) whose songTime is <= [lastTime];
     * NaN when the time variance is zero (TahoeSmartCrossFade.loudnessSlope).
     */
    private fun loudnessSlope(
        samples: List<LoudnessSample>,
        start: Int,
        end: Int,
        lastTime: Double
    ): Double {
        var sumTime = 0.0
        var sumLevel = 0.0
        var sumTimeSquared = 0.0
        var sumTimeLevel = 0.0
        var count = 0
        for (index in start until end) {
            val time = samples[index].songTime
            if (time > lastTime) break
            val level = samples[index].value
            sumTime += time
            sumLevel += level
            sumTimeSquared += time * time
            sumTimeLevel += time * level
            count++
        }
        val denominator = count * sumTimeSquared - sumTime * sumTime
        return if (denominator == 0.0) {
            Double.NaN
        } else {
            (count * sumTimeLevel - sumTime * sumLevel) / denominator
        }
    }

    /**
     * 25G83 0x27ecaf190 / 26B131 0x2b5e84170: direction-change counting over [start, end).
     * Fewer than four samples are consistent by definition; zero differences are skipped and
     * the second change of direction makes the span inconsistent.
     */
    private fun hasConsistentTrend(samples: List<LoudnessSample>, start: Int, end: Int): Boolean {
        if (end - start < 4) return true
        var hasDirection = false
        var rising = false
        var changes = 0
        for (index in start + 1 until end) {
            val difference = samples[index].value - samples[index - 1].value
            if (difference == 0.0) continue
            val nextRising = difference > 0.0
            if (hasDirection && rising != nextRising && ++changes == 2) return false
            rising = nextRising
            hasDirection = true
        }
        return true
    }

    private fun hasNonFiniteSample(samples: List<LoudnessSample>): Boolean =
        samples.any { !it.value.isFinite() || !it.songTime.isFinite() }

    /**
     * TransitionInfo is external metadata; a non-finite or reversed section cannot come from the
     * target's songStructure (consecutive ordered scale-3 markers). Decline rather than mirror
     * undefined native behaviour.
     */
    private fun isUsableSection(section: Section): Boolean =
        section.startTime.isFinite() &&
            section.endTime.isFinite() &&
            section.endTime >= section.startTime
}
