package dev.amautomix.automix.planner

import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.planner.SmartCrossFadePlanner.AfterPlacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Smart Cross-Fade styles 3/33/4/44, ported from And-Mix TahoeSmartCrossFade and the Smart
 * candidate branch of TransitionDiagnostics.probeLoudnessRegions (25G83).
 *
 * Synthetic defaults: outgoing last section [30, 40] at -10 dB with a tail after 40 s; incoming
 * first section [0, 10] (or [5, 15] for tagZeroIncoming). Outgoing needs delta <= -6 dB AND a
 * consistent tail slope <= -1 dB/s (tag 0x41). Incoming accepts only tags 0x00..0x3F: tag 0 needs
 * head delta >= +6 dB and a consistent head slope >= +1 dB/s; tag 1 is a strong rise with a flat
 * or inconsistent head slope. Neutral 0x80 and falling 0x40/0x41 are rejected incoming.
 */
class SmartCrossFadePlannerTest {
    private val tolerance = 1e-12

    private fun uniform(
        start: Double,
        end: Double,
        step: Double,
        level: Double
    ): List<LoudnessSample> {
        val result = ArrayList<LoudnessSample>()
        var time = start
        while (time <= end + 1e-9) {
            result.add(LoudnessSample(level, time))
            time += step
        }
        return result
    }

    private fun samples(vararg points: Pair<Double, Double>): List<LoudnessSample> =
        points.map { (time, level) -> LoudnessSample(level, time) }

    private fun track(
        duration: Double,
        sections: List<Pair<Double, Double>>,
        downbeats: List<Double> = emptyList(),
        beats: List<Double> = emptyList()
    ): TransitionInfo = TransitionInfo(
        beats = beats.mapIndexed { index, time -> Beat(time = time, index = index) },
        downbeats = downbeats.mapIndexed { index, time -> Downbeat(time = time, barIndex = index) },
        sections = sections.mapIndexed { index, (start, end) -> Section(start, end, index) },
        expectedStereoDuration = duration
    )

    private fun outgoingTrack(duration: Double = 50.0): TransitionInfo =
        track(duration, listOf(0.0 to 30.0, 30.0 to 40.0))

    private fun incomingTrack(duration: Double = 20.0): TransitionInfo =
        track(duration, listOf(0.0 to 10.0, 10.0 to 20.0))

    /**
     * Target providerComplete requires a known current position: catalogProjection is UNKNOWN
     * without outgoingUs and only an ALLOWED projection arms Smart (stage2 5345-5349, 5367,
     * 5412). Tests that exercise region/score logic therefore pass a current position of 0 s
     * (the target's natural late-to-early placement); placement tests override it explicitly.
     */
    private fun planForTest(
        outgoing: TransitionInfo,
        outgoingLoudness: List<LoudnessSample>,
        outgoingDurationSeconds: Double,
        incoming: TransitionInfo,
        incomingLoudness: List<LoudnessSample>,
        incomingDurationSeconds: Double,
        currentOutgoingPositionSeconds: Double? = 0.0,
        lateToEarly: Boolean = true,
        observedOutgoingDurationSeconds: Double? = null,
        observedIncomingDurationSeconds: Double? = null,
        core: PlannerCore = PlannerCore.CORE27,
        safetyMarginSeconds: Double = 0.0,
    ): SmartCrossFadeDecision? = SmartCrossFadePlanner.plan(
        outgoing = outgoing,
        outgoingLoudness = outgoingLoudness,
        outgoingDurationSeconds = outgoingDurationSeconds,
        incoming = incoming,
        incomingLoudness = incomingLoudness,
        incomingDurationSeconds = incomingDurationSeconds,
        currentOutgoingPositionSeconds = currentOutgoingPositionSeconds,
        lateToEarly = lateToEarly,
        observedOutgoingDurationSeconds = observedOutgoingDurationSeconds,
        observedIncomingDurationSeconds = observedIncomingDurationSeconds,
        core = core,
        safetyMarginSeconds = safetyMarginSeconds,
    )

    /**
     * 50 s outgoing with a 10 s non-silent tail falling at -2 dB/s from -14 to -34 dB:
     * delta <= -6 and consistent tail slope <= -1 -> outgoing tag 0x41, 10 s run, stable 0 s.
     */
    private fun longTailOutgoing(): List<LoudnessSample> =
        uniform(0.0, 39.0, 1.0, -10.0) +
            (0..10).map { i -> LoudnessSample(-14.0 - 2.0 * i, 40.0 + i) }

    /**
     * 50 s outgoing: 4 s of -20 dB tail then -60 dB -> 4 s non-silent run and a 4 s stable prefix
     * (the smoothed tail starts fading at 44 s, which moves the Smart region to [44, 50]).
     */
    private fun shortTailOutgoing(): List<LoudnessSample> =
        uniform(0.0, 39.0, 1.0, -10.0) +
            uniform(40.0, 44.0, 1.0, -20.0) +
            uniform(45.0, 50.0, 1.0, -60.0)

    /**
     * Track whose first incoming section is [5, 15] with a head before 5 s (needed for tag 0,
     * since a section starting at 0 has a zero-time-variance head window and yields 0x01).
     */
    private fun tagZeroIncomingTrack(): TransitionInfo =
        track(20.0, listOf(5.0 to 15.0, 15.0 to 20.0))

    /**
     * Incoming curve for [tagZeroIncomingTrack]: head 0..5 ramps -36..-26 (slope +2 dB/s,
     * consistent), section 5..15 means -20.545 vs head mean -31 -> delta > +6 dB -> tag 0x00.
     * Non-silent start is 0.0 and rhythmic start is NaN -> incoming region starts at 0.0.
     */
    private fun tagZeroIncoming(): List<LoudnessSample> =
        (0..5).map { i -> LoudnessSample(-36.0 + 2.0 * i, i.toDouble()) } +
            uniform(6.0, 20.0, 1.0, -20.0)

    /**
     * On [0, 10] the head window is only the sample at t=0 (zero time variance -> slope NaN), so
     * the +13.6 dB section rise classifies the head as flat/undefined -> incoming tag 0x01.
     * Accepted by isIncomingTrendAccepted; selects 4/44 via the non-zero tag branch.
     */
    private fun risingIncoming(): List<LoudnessSample> =
        listOf(LoudnessSample(-20.0, 0.0)) + uniform(1.0, 20.0, 1.0, -5.0)

    /** Flat -20 dB incoming curve -> neutral tag 0x80 (rejected by incoming trend gate). */
    private fun neutralIncoming(): List<LoudnessSample> = uniform(0.0, 20.0, 1.0, -20.0)

    /** Strong incoming drop -> 0x40 falling tag (slope -0.2 after single step -> flat class 1), rejected. */
    private fun fallingIncoming(): List<LoudnessSample> =
        listOf(LoudnessSample(-10.0, 0.0)) + uniform(1.0, 20.0, 1.0, -30.0)

    @Test
    fun constantsMatchTheTarget() {
        assertEquals(1.0, SmartCrossFadePlanner.WINDOW_SECONDS, tolerance)
        assertEquals(-30.0, SmartCrossFadePlanner.MIN_AVG_LOUDNESS, tolerance)
        assertEquals(1.0, SmartCrossFadePlanner.MAX_FADE_RATE, tolerance)
        assertEquals(6.0, SmartCrossFadePlanner.TREND_DELTA_DB, tolerance)
        assertEquals(1.0, SmartCrossFadePlanner.TREND_DEADBAND_DB, tolerance)
        assertEquals(0x80, SmartCrossFadePlanner.TREND_NEUTRAL)
        assertEquals(0xFE, SmartCrossFadePlanner.TREND_UNAVAILABLE)
        assertEquals(5.0, SmartCrossFadePlanner.MAX_OUTGOING_SECONDS, tolerance)
        assertEquals(5.0, SmartCrossFadePlanner.LONG_TAIL_SECONDS, tolerance)
        assertEquals(2.0, SmartCrossFadePlanner.MIN_TRUNCATED_SECONDS, tolerance)
        assertEquals(3.0, SmartCrossFadePlanner.BASE_STYLE_SCORE, tolerance)
        assertEquals(10.0, SmartCrossFadePlanner.BASE_STYLE_SCORE_27, tolerance)
        assertEquals(-60.0, SmartCrossFadePlanner.NON_SILENT_THRESHOLD_DB, tolerance)
        assertEquals(10.5, SmartCrossFadePlanner.DEFAULT_SAFETY_MARGIN_SECONDS, tolerance)
        assertEquals(0.001, SmartCrossFadePlanner.END_TIME_SCORE_WEIGHT, tolerance)
    }

    // ---- style choice: 3 vs 33 (tail length), 3/33 vs 4/44 (incoming tag) ----

    @Test
    fun aLongOutgoingTailAndIncomingTagZeroSelectStyle3() {
        val decision = planForTest(
            outgoing = outgoingTrack(),
            outgoingLoudness = longTailOutgoing(),
            outgoingDurationSeconds = 50.0,
            incoming = tagZeroIncomingTrack(),
            incomingLoudness = tagZeroIncoming(),
            incomingDurationSeconds = 20.0
        )
        assertNotNull(decision)
        decision!!
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(10.04, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)
    }

    @Test
    fun aShortOutgoingTailSelectsStyle33EvenWhenTheTrendStillFalls() {
        val decision = planForTest(
            outgoingTrack(), shortTailOutgoing(), 50.0,
            tagZeroIncomingTrack(), tagZeroIncoming(), 20.0
        )!!
        assertEquals(33, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(4.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(10.044, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(44.0, 50.0, 0.0, 6.0), decision.regions)
        assertEquals(
            0x41,
            SmartCrossFadePlanner.sectionTrendTag(shortTailOutgoing(), Section(30.0, 40.0), true)
        )
    }

    @Test
    fun aNonZeroAcceptedIncomingTrendSelectsStyle4Or44AndRejectedTagsDecline() {
        // Tag 1 (0x01, strong rise with flat/1-sample head slope) is accepted and non-zero -> 4/44.
        val long = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        assertEquals(4, long.styleId)
        assertEquals(1, long.incomingTag)
        assertEquals(10.04, long.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), long.regions)

        val short = planForTest(
            outgoingTrack(), shortTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        assertEquals(44, short.styleId)
        assertEquals(1, short.incomingTag)
        assertEquals(10.044, short.score, tolerance)
        assertEquals(SmartCrossFadeRegions(44.0, 50.0, 0.0, 6.0), short.regions)

        // Neutral 0x80 and falling 0x40 are outside 0x00..0x3F -> rejected before scoring.
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingTrack(), neutralIncoming(), 20.0
            )
        )
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingTrack(), fallingIncoming(), 20.0
            )
        )
        assertEquals(0x80, SmartCrossFadePlanner.sectionTrendTag(neutralIncoming(), Section(0.0, 10.0), false))
        assertEquals(0x40, SmartCrossFadePlanner.sectionTrendTag(fallingIncoming(), Section(0.0, 10.0), false))
    }

    @Test
    fun anExactlyFiveSecondNonSilentRunIsALongTail() {
        // Raw tail: 6 s at -20 dB (40..45 s) then -60 dB. The smoothed tail starts fading at
        // 45 s -> stable 5 s, region [45, 50]; the 5.0 s non-silent run uses the inclusive >= 5 s
        // threshold -> style 3 rather than 33.
        val outgoingLoudness = uniform(0.0, 39.0, 1.0, -10.0) +
            uniform(40.0, 45.0, 1.0, -20.0) +
            uniform(46.0, 50.0, 1.0, -60.0)
        val decision = planForTest(
            outgoingTrack(), outgoingLoudness, 50.0,
            tagZeroIncomingTrack(), tagZeroIncoming(), 20.0
        )!!
        assertEquals(5.0, SmartCrossFadePlanner.outgoingNonSilentDuration(outgoingLoudness, 40.0), tolerance)
        assertEquals(
            5.0,
            SmartCrossFadePlanner.outgoingStableDuration(outgoingLoudness, Section(30.0, 40.0)),
            tolerance
        )
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(5.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(45.0, 50.0, 0.0, 5.0), decision.regions)
        assertEquals(10.045, decision.score, tolerance)
    }

    @Test
    fun preferredStyleFollowsTheIncomingTrendCodeAndOutgoingTailLength() {
        assertEquals(3, SmartCrossFadePlanner.preferredStyleFromTrend(0, 5.0))
        assertEquals(33, SmartCrossFadePlanner.preferredStyleFromTrend(0, 4.999))
        assertEquals(33, SmartCrossFadePlanner.preferredStyleFromTrend(0, 0.0))
        // Accepted non-zero tags (0x01..0x3F) select 4/44.
        for (tag in listOf(1, 2, 0x3F)) {
            assertEquals(4, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 5.0))
            assertEquals(44, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 4.999))
        }
        // Rejected codes (neutral, unavailable, falling, negative, >0x3F) return -1.
        for (tag in listOf(
            SmartCrossFadePlanner.TREND_NEUTRAL,
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            0x40,
            0x41,
            0x42,
            0x80,
            -1
        )) {
            assertEquals(-1, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 5.0))
            assertEquals(-1, SmartCrossFadePlanner.preferredStyleFromTrend(tag, 4.999))
        }
    }

    @Test
    fun lateToEarlyFlagOnlyControlsTheEndpointTerm() {
        val withEndpoint = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            tagZeroIncomingTrack(), tagZeroIncoming(), 20.0
        )!!
        val withoutEndpoint = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            tagZeroIncomingTrack(), tagZeroIncoming(), 20.0,
            lateToEarly = false
        )!!
        assertEquals(3, withoutEndpoint.styleId)
        assertEquals(10.0, withoutEndpoint.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), withoutEndpoint.regions)
        assertEquals(10.04, withEndpoint.score, tolerance)
    }

    @Test
    fun planSortsLoudnessSamplesBySongTime() {
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing().reversed(), 50.0,
            tagZeroIncomingTrack(), tagZeroIncoming().reversed(), 20.0
        )!!
        assertEquals(3, decision.styleId)
        assertEquals(10.04, decision.score, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
    }

    // ---- section trend tags and consistency bit ----

    @Test
    fun incomingTrendCodesAndConsistencyBitMatchTheReference() {
        val section = Section(10.0, 20.0)

        // Consistent strong rise: head 0..10 ramps -40..-20 (slope +2, mean -30), section mean ~-10.9.
        val consistentRise = (0..10).map { i -> LoudnessSample(-40.0 + 2.0 * i, i.toDouble()) } +
            uniform(11.0, 20.0, 1.0, -10.0)
        assertEquals(0, SmartCrossFadePlanner.sectionTrendTag(consistentRise, section, false))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(consistentRise, section, false))

        // Strong rise with alternating head: inconsistent head slope -> tag 0x01 (accepted).
        val inconsistentRise = samples(
            0.0 to -40.0, 1.0 to -10.0, 2.0 to -40.0, 3.0 to -10.0, 4.0 to -40.0, 5.0 to -10.0,
            6.0 to -40.0, 7.0 to -10.0, 8.0 to -40.0, 9.0 to -10.0, 10.0 to -40.0
        ) + uniform(11.0, 20.0, 1.0, -10.0)
        assertEquals(1, SmartCrossFadePlanner.sectionTrendTag(inconsistentRise, section, false))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(inconsistentRise, section, false))

        // Flat -20 dB -> neutral 0x80 (not accepted).
        assertEquals(
            SmartCrossFadePlanner.TREND_NEUTRAL,
            SmartCrossFadePlanner.sectionTrendTag(uniform(0.0, 20.0, 1.0, -20.0), section, false)
        )
        assertFalse(
            SmartCrossFadePlanner.acceptsSectionTrend(
                uniform(0.0, 20.0, 1.0, -20.0), section, false
            )
        )

        // Strong incoming falls use the SECTION window's slope/consistency:
        // section ramp 10..20 from -12 at -2 dB/s (consistent slope <= -1) -> 0x41, and 0x41 is
        // NOT an accepted incoming tag (only 0x00..0x3F pass). Section slope -0.5 -> 0x40.
        val fallingSlopeSection = uniform(0.0, 9.0, 1.0, -5.0) +
            (0..10).map { i -> LoudnessSample(-12.0 - 2.0 * i, 10.0 + i) }
        assertEquals(0x41, SmartCrossFadePlanner.sectionTrendTag(fallingSlopeSection, section, false))
        assertFalse(SmartCrossFadePlanner.acceptsSectionTrend(fallingSlopeSection, section, false))
        val shallowSlopeSection = uniform(0.0, 9.0, 1.0, -5.0) +
            (0..10).map { i -> LoudnessSample(-20.0 - 0.5 * i, 10.0 + i) }
        assertEquals(0x40, SmartCrossFadePlanner.sectionTrendTag(shallowSlopeSection, section, false))
        assertFalse(SmartCrossFadePlanner.acceptsSectionTrend(shallowSlopeSection, section, false))

        // 0xFE paths: empty map, no section samples, and no head sample (section starts at 0 but
        // the first loudness sample is at 1 s).
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(emptyList(), section, false)
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(0.0, 30.0, 1.0, -20.0), Section(40.0, 50.0), false
            )
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(1.0, 20.0, 1.0, -20.0), Section(0.0, 10.0), false
            )
        )

        // 1 dB deadband: inside it the bit is 1 regardless of sign and consistency.
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-0.5, consistent = true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(0.5, consistent = false))
        // Consistent signs: fall -> 2, rise -> 0; inconsistent outside the deadband -> 1.
        assertEquals(2, SmartCrossFadePlanner.consistencyBit(-6.0, consistent = true))
        assertEquals(2, SmartCrossFadePlanner.consistencyBit(-1.0, consistent = true))
        assertEquals(0, SmartCrossFadePlanner.consistencyBit(6.0, consistent = true))
        assertEquals(0, SmartCrossFadePlanner.consistencyBit(1.0, consistent = true))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(-6.0, consistent = false))
        assertEquals(1, SmartCrossFadePlanner.consistencyBit(6.0, consistent = false))
    }

    @Test
    fun outgoingSectionTrendRequiresConsistentFallingTailSlope() {
        val section = Section(30.0, 40.0)
        // Section -10 dB, tail ramping -14..-34 at -2 dB/s: delta -14, consistent slope <= -1 -> 0x41.
        val falling = uniform(30.0, 39.0, 1.0, -10.0) +
            (0..10).map { i -> LoudnessSample(-14.0 - 2.0 * i, 40.0 + i) }
        assertEquals(0x41, SmartCrossFadePlanner.sectionTrendTag(falling, section, true))
        assertTrue(SmartCrossFadePlanner.acceptsSectionTrend(falling, section, true))

        // Flat -16 dB tail (delta -6.0) has slope 0 -> computeTrendTag 0x40, and the outgoing
        // sectionTrendTag fading mask rejects 0x40 (only 0x41 survives) -> -1.
        val flatTail = uniform(30.0, 39.0, 1.0, -10.0) + uniform(40.0, 50.0, 1.0, -16.0)
        assertEquals(0x40, SmartCrossFadePlanner.computeTrendTag(flatTail, 0, 10, 10, 21))
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(flatTail, section, true))
        assertFalse(SmartCrossFadePlanner.acceptsSectionTrend(flatTail, section, true))

        // Non-monotonic tail with two direction changes is inconsistent -> tag 0x40 -> -1.
        val nonMonoTail = uniform(30.0, 39.0, 1.0, -10.0) + samples(
            40.0 to -25.0, 41.0 to -20.0, 42.0 to -30.0, 43.0 to -22.0, 44.0 to -35.0
        )
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(nonMonoTail, section, true))
        assertFalse(SmartCrossFadePlanner.acceptsSectionTrend(nonMonoTail, section, true))

        // Without a tail sample there is no fall (tailStart == count -> -1).
        assertFalse(
            SmartCrossFadePlanner.acceptsSectionTrend(
                uniform(30.0, 39.0, 1.0, -10.0), section, true
            )
        )
        assertEquals(
            -1,
            SmartCrossFadePlanner.sectionTrendTag(
                uniform(30.0, 39.0, 1.0, -10.0) + listOf(LoudnessSample(-60.0, 40.0)),
                section,
                true
            )
        )

        // Rising tail is not accepted even with a positive slope.
        val rising = uniform(30.0, 39.0, 1.0, -20.0) + uniform(40.0, 50.0, 1.0, -10.0)
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(rising, section, true))

        // The -6 dB delta threshold is inclusive, combined with tail slope <= -1:
        // tail at 40.5..49.5 (mean time 45, mean level -16) falling at -2 dB/s -> delta exactly -6.
        val sectionOnly = uniform(30.0, 39.0, 1.0, -10.0)
        val exactSix = sectionOnly + (0..9).map {
            val t = 40.5 + it
            LoudnessSample(-16.0 - 2.0 * (t - 45.0), t)
        }
        assertEquals(0x41, SmartCrossFadePlanner.sectionTrendTag(exactSix, section, true))
        val justAboveSix = sectionOnly + (0..9).map {
            val t = 40.5 + it
            LoudnessSample(-15.999 - 2.0 * (t - 45.0), t)
        }
        assertEquals(-1, SmartCrossFadePlanner.sectionTrendTag(justAboveSix, section, true))
    }

    // ---- regions, truncation and placement ----

    @Test
    fun stylingRegionsTakeTheOutgoingDurationAndRequireIncomingRoom() {
        // Incoming side aligns to the outgoing span; a 20 s incoming track is ample.
        assertEquals(
            SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, 20.0)
        )
        // Exactly 2 s is accepted (the minimum); the incoming start shifts the aligned end.
        assertEquals(
            SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 42.0, 0.0, 2.0)
        )
        assertEquals(
            SmartCrossFadeRegions(40.0, 50.0, 5.0, 15.0),
            SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 5.0, 15.0)
        )

        // Shorter than 2 s, ending at/behind the start, negative starts, non-positive track, or
        // an incoming remainder shorter than the span all decline.
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 41.999, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 40.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 30.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(-1.0, 50.0, 0.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, -1.0, 20.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, 0.0))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 5.0, 14.999))
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(Double.NaN, 50.0, 0.0, 20.0))
        assertNull(
            SmartCrossFadePlanner.stylingRegionsFromSections(
                40.0, Double.POSITIVE_INFINITY, 0.0, 20.0
            )
        )
        assertNull(SmartCrossFadePlanner.stylingRegionsFromSections(40.0, 50.0, 0.0, Double.NaN))
    }

    @Test
    fun truncateClampsTheOutgoingEndAndKeepsTheIncomingSideAligned() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        assertEquals(
            SmartCrossFadeRegions(40.0, 46.0, 0.0, 6.0),
            SmartCrossFadePlanner.truncateStylingRegions(regions, 46.0)
        )
        assertEquals(
            SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0),
            SmartCrossFadePlanner.truncateStylingRegions(regions, 42.0)
        )
        // The incoming start is preserved and the incoming end shrinks with the clamped duration.
        assertEquals(
            SmartCrossFadeRegions(40.0, 47.0, 5.0, 12.0),
            SmartCrossFadePlanner.truncateStylingRegions(
                SmartCrossFadeRegions(40.0, 50.0, 5.0, 15.0), 47.0
            )
        )
        // A clamp shorter than 2 s, a start at/after the track, null input and a NaN track decline.
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 41.5))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 40.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, 39.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(null, 46.0))
        assertNull(SmartCrossFadePlanner.truncateStylingRegions(regions, Double.NaN))
    }

    @Test
    fun outgoingAfterPlacementValidatesTheRequestBeforeTheRegion() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        assertEquals(
            AfterPlacement.UNKNOWN,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, null, 50.0)
        )
        assertEquals(
            AfterPlacement.UNKNOWN,
            SmartCrossFadePlanner.outgoingAfterPlacement(null, null, 50.0)
        )

        // Out-of-track positions are invalid requests even when the regions are missing.
        for (position in listOf(-0.001, 50.001, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(
                AfterPlacement.INVALID_REQUEST,
                SmartCrossFadePlanner.outgoingAfterPlacement(regions, position, 50.0)
            )
            assertEquals(
                AfterPlacement.INVALID_REQUEST,
                SmartCrossFadePlanner.outgoingAfterPlacement(null, position, 50.0)
            )
        }
        assertEquals(
            AfterPlacement.NO_REGIONS,
            SmartCrossFadePlanner.outgoingAfterPlacement(null, 30.0, 50.0)
        )

        // The region is allowed only while the song has not passed its outgoing start.
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 0.0, 50.0)
        )
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 39.9, 50.0)
        )
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 40.0, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 40.1, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 49.9, 50.0)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(regions, 50.0, 50.0)
        )

        // safetyMarginSeconds (SmartRegionCheck + DEFAULT_SAFETY_MARGIN_SECONDS = 10.5):
        val marginRegions = SmartCrossFadeRegions(50.5, 60.0, 0.0, 9.5)
        assertEquals(
            AfterPlacement.ALLOWED,
            SmartCrossFadePlanner.outgoingAfterPlacement(marginRegions, 40.0, 100.0, 10.5)
        )
        assertEquals(
            AfterPlacement.TOO_EARLY,
            SmartCrossFadePlanner.outgoingAfterPlacement(
                SmartCrossFadeRegions(50.49, 60.0, 0.0, 9.51), 40.0, 100.0, 10.5
            )
        )
        assertEquals(
            AfterPlacement.INVALID_REQUEST,
            SmartCrossFadePlanner.outgoingAfterPlacement(marginRegions, 90.0, 100.0, 10.5)
        )
        // Invalid margins are INVALID_REQUEST, but null position still returns UNKNOWN first.
        for (badMargin in listOf(-0.1, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(
                AfterPlacement.INVALID_REQUEST,
                SmartCrossFadePlanner.outgoingAfterPlacement(regions, 0.0, 50.0, badMargin)
            )
            assertEquals(
                AfterPlacement.UNKNOWN,
                SmartCrossFadePlanner.outgoingAfterPlacement(regions, null, 50.0, badMargin)
            )
        }
    }

    @Test
    fun planRequiresAllowedPlacementWhenTheOutgoingPositionIsKnown() {
        fun decide(position: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            currentOutgoingPositionSeconds = position,
            observedOutgoingDurationSeconds = 50.0
        )?.styleId

        // A known asset duration with an unknown position is UNKNOWN, not ALLOWED.
        assertNull(decide(null))
        assertEquals(4, decide(0.0))
        assertEquals(4, decide(39.0))
        assertEquals(4, decide(40.0))
        assertNull(decide(40.5))
        assertNull(decide(49.9))
        assertNull(decide(50.0))
        assertNull(decide(50.001))
        assertNull(decide(-0.001))
        assertNull(decide(Double.NaN))
    }

    @Test
    fun planFallsBackToCatalogDurationWhenTheObservedAssetIsMissing() {
        // Target assetProjection = assetDurationUs == null ? catalogProjection : asset projection
        // (TransitionDiagnostics 5345-5349); Smart is armed only when that projection is ALLOWED
        // (5412). Region here is outgoing [40, 50], incoming [0, 10].
        fun decide(position: Double?, observedAsset: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            currentOutgoingPositionSeconds = position,
            observedOutgoingDurationSeconds = observedAsset
        )?.styleId

        // No observed asset: the catalog duration (50 s) is the projection.
        assertEquals(4, decide(0.0, null))
        assertEquals(4, decide(39.0, null))
        assertEquals(4, decide(40.0, null))
        assertNull(decide(40.5, null))
        assertNull(decide(null, null))

        // An observed asset shorter than the catalog duration is the projection and caps the
        // request validation: current 39.5 s is inside the catalog (50 s) but past the asset (39 s).
        assertEquals(4, decide(39.0, 39.0))
        assertNull(decide(39.1, 39.0))
        // A known asset with an unknown current position is UNKNOWN, not ALLOWED.
        assertNull(decide(null, 50.0))
    }

    @Test
    fun planRequiresIncomingEndInsideTheObservedIncomingAsset() {
        // Target TahoePolicyRequest.candidateBounds -> incomingInSong: incomingEnd <=
        // incomingAssetDuration. The region's incoming end is 10 s.
        fun decide(observedIncoming: Double?): Int? = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 20.0,
            observedIncomingDurationSeconds = observedIncoming
        )?.styleId

        assertEquals(4, decide(null))
        assertEquals(4, decide(10.0))
        assertNull(decide(9.99))
    }

    // ---- stable duration, non-silent start and rhythmic start ----

    @Test
    fun outgoingStableDurationSmoothsTheTailBeforeAFadeOut() {
        // Tail values: 40..42.5 s at -20 dB, then 43 s -21, 43.5 s -24, 44 s -27, ... The raw
        // 42..43 s window would already fall by 1 dB/s, but the 0.5/0.5 recursive average makes
        // the 1 s slope at 42 s only -0.5 dB/s; the first fade-out window starts at 42.5 s,
        // giving stable = 42.5 - 40 = 2.5 s.
        val outgoingLoudness = uniform(30.0, 39.5, 0.5, -10.0) + listOf(
            LoudnessSample(-20.0, 40.0),
            LoudnessSample(-20.0, 40.5),
            LoudnessSample(-20.0, 41.0),
            LoudnessSample(-20.0, 41.5),
            LoudnessSample(-20.0, 42.0),
            LoudnessSample(-20.0, 42.5),
            LoudnessSample(-21.0, 43.0),
            LoudnessSample(-24.0, 43.5),
            LoudnessSample(-27.0, 44.0),
            LoudnessSample(-30.0, 44.5),
            LoudnessSample(-33.0, 45.0),
            LoudnessSample(-36.0, 45.5)
        )
        assertEquals(
            2.5,
            SmartCrossFadePlanner.outgoingStableDuration(
                outgoingLoudness, Section(30.0, 40.0)
            ),
            tolerance
        )

        // The stable prefix shifts the outgoing region start to 42.5 s; under the -60 dB raw
        // non-silent rule the whole tail down to -36 dB is non-silent -> 5.5 s run (long tail).
        // Tag-0 incoming selects style 3 and CORE27 base 10.0 gives score 10.0425.
        val decision = planForTest(
            outgoing = manyStableOutgoingTrack(),
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = 45.5,
            incoming = tagZeroIncomingTrack(),
            incomingLoudness = tagZeroIncoming(),
            incomingDurationSeconds = 20.0
        )!!
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(5.5, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(42.5, 45.5, 0.0, 3.0), decision.regions)
        assertEquals(10.0425, decision.score, tolerance)
    }

    private fun manyStableOutgoingTrack(): TransitionInfo =
        track(45.5, listOf(0.0 to 30.0, 30.0 to 40.0))

    @Test
    fun outgoingStableDurationIsUnavailableWithoutATailOrSectionSample() {
        val section = Section(30.0, 40.0)
        assertTrue(SmartCrossFadePlanner.outgoingStableDuration(emptyList(), section).isNaN())
        // No sample at/after the section end -> NaN (firstTailSample == count in the target).
        assertTrue(
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0), section
            ).isNaN()
        )
        // The first sample at/after the section start is already past the section end.
        assertTrue(
            SmartCrossFadePlanner.outgoingStableDuration(
                samples(40.5 to -20.0, 41.0 to -20.0), section
            ).isNaN()
        )
        // A flat tail has no fade-out -> 0 s; one tail sample cannot fill a 1 s window -> 0 s.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0) + uniform(40.0, 50.0, 0.5, -20.0), section
            ),
            tolerance
        )
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingStableDuration(
                uniform(30.0, 39.5, 0.5, -10.0) + listOf(LoudnessSample(-20.0, 40.0)),
                section
            ),
            tolerance
        )
    }

    @Test
    fun outgoingNonSilentDurationUsesRawMinus60PrefixWithoutMeanOrFadeGate() {
        assertEquals(
            10.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(longTailOutgoing(), 40.0),
            tolerance
        )
        assertEquals(
            4.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(shortTailOutgoing(), 40.0),
            tolerance
        )

        // SmartRegionCheck fastFade: steep fade (-4 dB/s from 13 to 14 s) has NO Smart fade-rate gate.
        val fastFade = samples(
            10.0 to -20.0, 11.0 to -20.0, 12.0 to -20.0, 13.0 to -20.0, 14.0 to -28.0, 15.0 to -36.0
        )
        assertEquals(2.0, SmartCrossFadePlanner.outgoingNonSilentDuration(fastFade, 13.0), tolerance)
        val twoDb = samples(
            40.0 to -20.0, 41.0 to -22.0, 42.0 to -24.0, 43.0 to -26.0, 44.0 to -28.0,
            45.0 to -60.0
        )
        assertEquals(4.0, SmartCrossFadePlanner.outgoingNonSilentDuration(twoDb, 40.0), tolerance)

        // SmartRegionCheck thresholdTail: -59.9 is non-silent, -60.0 is silent.
        val thresholdTail = samples(10.0 to -45.0, 11.0 to -59.9, 12.0 to -60.0, 13.0 to -10.0)
        assertEquals(1.0, SmartCrossFadePlanner.outgoingNonSilentDuration(thresholdTail, 10.0), tolerance)
        assertEquals(0.0, SmartCrossFadePlanner.outgoingNonSilentDuration(thresholdTail, 12.0), tolerance)

        // A single-sample run yields end-start = 0.0 s; -30 dB is above -60 so still non-silent.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(40.0 to -20.0, 41.0 to -60.0), 40.0
            ),
            tolerance
        )
        assertEquals(
            1.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(39.0 to -20.0, 40.0 to -30.0, 41.0 to -20.0), 40.0
            ),
            tolerance
        )

        // No sample at/after the section end -> 0 s; a later start measures from its first sample.
        assertEquals(
            0.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(0.0 to -20.0, 39.0 to -20.0), 40.0
            ),
            tolerance
        )
        assertEquals(
            1.0,
            SmartCrossFadePlanner.outgoingNonSilentDuration(
                samples(41.0 to -20.0, 42.0 to -20.0, 43.0 to -60.0), 40.0
            ),
            tolerance
        )

        // A missing map is NaN in the reference; an empty list maps to that path here.
        assertTrue(SmartCrossFadePlanner.outgoingNonSilentDuration(emptyList(), 40.0).isNaN())
        assertTrue(
            SmartCrossFadePlanner.outgoingNonSilentDuration(longTailOutgoing(), Double.NaN).isNaN()
        )
    }

    @Test
    fun incomingNonSilentStartScansBackAboveMinus60Db() {
        val section = Section(10.0, 20.0)
        assertEquals(
            9.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(
                    8.0 to -65.0, 9.0 to -20.0, 9.5 to -20.0, 10.0 to -20.0, 11.0 to -20.0
                ),
                section
            ),
            tolerance
        )
        // A sample exactly at the section start is the anchor; -60 dB or below stops the run,
        // while -30 dB is now above the -60 dB threshold and therefore non-silent.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 10.0 to -60.0), section
            ).isNaN()
        )
        assertEquals(
            9.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 10.0 to -30.0), section
            ),
            tolerance
        )
        // No sample at the start: the last sample before the start anchors the backward scan.
        assertEquals(
            9.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 9.5 to -20.0, 11.0 to -20.0), section
            ),
            tolerance
        )
        // The first sample at/after the section start lies past the section end -> NaN.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -20.0, 13.0 to -20.0), Section(10.0, 12.0)
            ).isNaN()
        )
        // Silent (<= -60 dB) before/at the start, even with a loud sample inside the section -> NaN.
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(9.0 to -60.0, 11.0 to -20.0), section
            ).isNaN()
        )
        // The run stops at the first sample at/below -60 dB.
        assertEquals(
            8.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(7.0 to -60.5, 8.0 to -20.0, 9.0 to -20.0, 10.0 to -20.0), section
            ),
            tolerance
        )
        // Upstream SmartRegionCheck quietHead (4.0) and quietContinuous (1.0) vectors on [5, 8].
        assertEquals(
            4.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(0.0 to -65.0, 1.0 to -55.0, 2.0 to -40.0, 3.0 to -60.0,
                    4.0 to -20.0, 5.0 to -20.0, 6.0 to -20.0),
                Section(5.0, 8.0)
            ),
            tolerance
        )
        assertEquals(
            1.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(0.0 to -65.0, 1.0 to -55.0, 2.0 to -40.0, 3.0 to -35.0,
                    4.0 to -32.0, 5.0 to -20.0, 6.0 to -20.0),
                Section(5.0, 8.0)
            ),
            tolerance
        )
        assertEquals(
            0.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                samples(0.0 to -20.0), Section(0.0, 10.0)
            ),
            tolerance
        )
        assertTrue(SmartCrossFadePlanner.incomingNonSilentStart(emptyList(), section).isNaN())
    }

    @Test
    fun incomingRhythmicStartUsesTheLastTwoPrecedingNonBeatEvents() {
        val info = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        // Section start 20: preceding non-beat events are 15 then 18; the earlier one is tried first.
        assertEquals(15.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 5.0), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 4.9), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(info, 2.0), tolerance)
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(info, 1.999).isNaN())

        // Only one preceding downbeat: previous is NaN, so latest (18 s) is the fallback.
        val oneDownbeat = track(40.0, listOf(20.0 to 30.0), downbeats = listOf(18.0))
        assertEquals(
            18.0,
            SmartCrossFadePlanner.incomingRhythmicStart(oneDownbeat, 2.0),
            tolerance
        )
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(oneDownbeat, 1.9).isNaN())

        // A downbeat at the section boundary is excluded by the >= sectionStart break.
        val boundaryDownbeat = track(
            40.0, listOf(20.0 to 30.0), downbeats = listOf(18.0, 20.0)
        )
        assertEquals(
            18.0,
            SmartCrossFadePlanner.incomingRhythmicStart(boundaryDownbeat, 5.0),
            tolerance
        )

        // First section starts at 0: no preceding events -> NaN.
        val atZero = track(40.0, listOf(0.0 to 10.0), downbeats = listOf(0.0, 2.0))
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(atZero, 10.0).isNaN())

        // No scale-3 section boundary -> NaN even with downbeats.
        assertTrue(
            SmartCrossFadePlanner.incomingRhythmicStart(
                track(40.0, emptyList(), downbeats = listOf(15.0, 18.0)), 10.0
            ).isNaN()
        )

        // A scale-2 tempo-segment boundary before the first section participates in the
        // previous/latest scan and can become the rhythmic anchor even without a bar there.
        val segmentBoundary = track(
            40.0, listOf(20.0 to 30.0), downbeats = listOf(12.0, 16.0)
        ).copy(tempoSegments = listOf(
            dev.amautomix.automix.model.TempoSegment(0.0, 18.0, 120.0),
            dev.amautomix.automix.model.TempoSegment(18.0, 40.0, 120.0),
        ))
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(segmentBoundary, 2.0), tolerance)

        // The first boundary is the earlier section start, not the later end marker.
        val twoSections = track(
            40.0, listOf(10.0 to 20.0, 20.0 to 30.0), downbeats = listOf(4.0, 8.0)
        )
        assertEquals(4.0, SmartCrossFadePlanner.incomingRhythmicStart(twoSections, 6.0), tolerance)
        assertEquals(8.0, SmartCrossFadePlanner.incomingRhythmicStart(twoSections, 2.0), tolerance)
    }

    @Test
    fun planUsesTheUnclampedOutgoingSpanForTheRhythmicStart() {
        // Tail ramps -16..-24 at -2 dB/s -> outgoing 0x41, non-silent run 4.0 s, stable 0 s.
        val outgoingLoudness = uniform(0.0, 39.0, 1.0, -10.0) +
            (0..4).map { i -> LoudnessSample(-16.0 - 2.0 * i, 40.0 + i) }
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        // Flat head at -28 (0..20) vs section ~-20.7 (21..40) -> incoming tag 1 (accepted).
        val incomingLoudness = uniform(0.0, 20.0, 1.0, -28.0) + uniform(21.0, 40.0, 1.0, -20.0)
        val decision = planForTest(
            outgoingTrack(44.0), outgoingLoudness, 44.0,
            incomingInfo, incomingLoudness, 40.0
        )!!
        // The region is [40, 44] (4 s), but the reference searches max(track, start + 5) = 5 s
        // for the rhythmic anchor, so the downbeat 5 s before the section start (15 s) wins.
        assertEquals(15.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 5.0), tolerance)
        assertEquals(18.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 4.0), tolerance)
        assertEquals(44, decision.styleId)
        assertEquals(1, decision.incomingTag)
        assertEquals(4.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 44.0, 15.0, 19.0), decision.regions)
        assertEquals(10.025, decision.score, tolerance)
    }

    @Test
    fun planUsesTheLaterOfTheNonSilentAndRhythmicStarts() {
        // F10 (resolved): the policy path TransitionDiagnostics.probeLoudnessRegions takes
        // incomingStart = max(nonSilentStart, rhythmicStart) when both are finite (stage2
        // TransitionDiagnostics.java:5285-5305); beta34 JADX fallback confirms the same max and emits
        // incomingStartSeconds = Math.max(nonSilentStart, rhythmicStart)
        // (TransitionDiagnostics.java:25932-26018). TahoeSmartCrossFade.stylingRegionsAt only falls
        // back to rhythmic when nonSilent is NaN because its caller supplies the precomputed start;
        // it is the timeline/diagnostic helper, not the policy input. Do not change this max.
        // -65 dB is below the -60 dB non-silent threshold (use -65, not -40, to form a silent head).
        val incomingLoudness =
            uniform(0.0, 16.0, 1.0, -65.0) + uniform(17.0, 40.0, 1.0, -20.0)
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 30.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingInfo, incomingLoudness, 40.0
        )!!
        // Non-silent start 17 s vs rhythmic 15 s: the module takes max -> 17 s.
        assertEquals(
            17.0,
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(20.0, 30.0)
            ),
            tolerance
        )
        assertEquals(
            15.0,
            SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0),
            tolerance
        )
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 17.0, 27.0), decision.regions)
        assertEquals(10.023, decision.score, tolerance)
    }

    // ---- null / decline paths ----

    @Test
    fun planDeclinesWhenSectionsLoudnessOrDurationsAreMissing() {
        val baseOutgoing = outgoingTrack()
        val baseIncoming = incomingTrack()
        val outLoud = longTailOutgoing()
        val inLoud = risingIncoming()

        assertNull(
            planForTest(
                track(50.0, emptyList()), outLoud, 50.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, track(20.0, emptyList()), inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, emptyList(), 50.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, emptyList(), 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 0.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, -1.0, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, Double.NaN, baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, inLoud, 0.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0, baseIncoming, inLoud, Double.POSITIVE_INFINITY
            )
        )

        // Non-finite loudness is rejected as an unavailable map (TahoeDuration.loudnessMap).
        assertNull(
            planForTest(
                baseOutgoing, outLoud + LoudnessSample(Double.NaN, 49.0), 50.0,
                baseIncoming, inLoud, 20.0
            )
        )
        assertNull(
            planForTest(
                baseOutgoing, outLoud, 50.0,
                baseIncoming, inLoud + LoudnessSample(-20.0, Double.POSITIVE_INFINITY), 20.0
            )
        )

        // A reversed last outgoing section is malformed external metadata.
        assertNull(
            planForTest(
                track(50.0, listOf(0.0 to 30.0, 40.0 to 30.0)), outLoud, 50.0,
                baseIncoming, inLoud, 20.0
            )
        )
    }

    @Test
    fun planDeclinesWithoutAFallingOutgoingTrend() {
        // Flat outgoing: no 6 dB fall from the last section to its tail.
        assertNull(
            planForTest(
                outgoingTrack(), uniform(0.0, 50.0, 1.0, -10.0), 50.0,
                incomingTrack(), risingIncoming(), 20.0
            )
        )
        // A 5 dB fall is in the neutral band (the 6 dB threshold is exclusive on the quiet side).
        val shallowFall =
            uniform(0.0, 39.0, 1.0, -10.0) + uniform(40.0, 50.0, 1.0, -15.0)
        assertNull(
            planForTest(
                outgoingTrack(), shallowFall, 50.0,
                incomingTrack(), risingIncoming(), 20.0
            )
        )
        assertEquals(
            -1,
            SmartCrossFadePlanner.sectionTrendTag(shallowFall, Section(30.0, 40.0), true)
        )
    }

    @Test
    fun planDeclinesWhenTheIncomingStartCannotBeDerived() {
        // The first section starts at 0, but the loudness map starts at 1 s: the incoming tag is
        // 0xFE and neither the non-silent nor the rhythmic start exists.
        val incomingLoudness = uniform(1.0, 20.0, 1.0, -20.0)
        val incomingInfo = incomingTrack()
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(0.0, 10.0), false)
        )
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(0.0, 10.0)
            ).isNaN()
        )
        assertTrue(SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0).isNaN())
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingInfo, incomingLoudness, 20.0
            )
        )
    }

    @Test
    fun planEnforcesTheTwoSecondRegionMinimum() {
        // Tail <= -60 dB (nonSilent 0) and falling at -4 dB/s (tag 0x41); incoming tag 1 -> style 44.
        val sectionOutgoing = uniform(0.0, 39.5, 0.5, -10.0)
        val twoSeconds = sectionOutgoing + (0..4).map {
            val t = 40.0 + it * 0.5
            LoudnessSample(-62.0 - 4.0 * (t - 40.0), t)
        }
        val decision = planForTest(
            outgoingTrack(42.0), twoSeconds, 42.0,
            incomingTrack(), risingIncoming(), 20.0
        )!!
        assertEquals(44, decision.styleId)
        assertEquals(0.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 42.0, 0.0, 2.0), decision.regions)
        assertEquals(10.04, decision.score, tolerance)

        val tooShort = sectionOutgoing + (0..3).map {
            val t = 40.0 + it * 0.5
            LoudnessSample(-62.0 - 4.0 * (t - 40.0), t)
        }
        assertNull(
            planForTest(
                outgoingTrack(41.5), tooShort, 41.5,
                incomingTrack(), risingIncoming(), 20.0
            )
        )
    }

    @Test
    fun planRequiresTheIncomingTrackToCoverTheOutgoingSpan() {
        // The outgoing span is 10 s from incoming start 0: exactly 10 s of incoming audio fits.
        val decision = planForTest(
            outgoingTrack(), longTailOutgoing(), 50.0,
            incomingTrack(), risingIncoming(), 10.0
        )!!
        assertEquals(4, decision.styleId)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0), decision.regions)

        // 8 s of incoming audio cannot cover the 10 s outgoing span.
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingTrack(), risingIncoming(), 8.0
            )
        )
    }

    @Test
    fun unavailableIncomingTrendCodeIsRejectedAndDeclinesSmart() {
        // A zero-length incoming section [20, 20] with no sample at 20 has tag TREND_UNAVAILABLE
        // (0xFE). Even though rhythmic start (15 s) is derivable, 0xFE is outside 0x00..0x3F and
        // fails isIncomingTrendAccepted, so plan declines and scoring/style return empty/-1.
        val incomingLoudness =
            uniform(0.0, 19.0, 1.0, -20.0) + uniform(21.0, 40.0, 1.0, -20.0)
        val incomingInfo = track(
            40.0,
            listOf(20.0 to 20.0),
            downbeats = listOf(15.0, 18.0),
            beats = listOf(17.0, 19.0)
        )
        assertEquals(
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(20.0, 20.0), false)
        )
        assertFalse(
            SmartCrossFadePlanner.acceptsSectionTrend(incomingLoudness, Section(20.0, 20.0), false)
        )
        assertTrue(
            SmartCrossFadePlanner.incomingNonSilentStart(
                incomingLoudness, Section(20.0, 20.0)
            ).isNaN()
        )
        assertEquals(
            15.0,
            SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0),
            tolerance
        )
        assertNull(
            planForTest(
                outgoingTrack(), longTailOutgoing(), 50.0,
                incomingInfo, incomingLoudness, 40.0
            )
        )
    }

    @Test
    fun planDeclinesWhenEveryCandidateScoreIsNonPositive() {
        // Outgoing region [40, 42] (tail -62/-66/-70 -> tag 0x41, nonSilent 0). Incoming section
        // [20002, 20012] has non-silent start 20000 and tag 1 -> style 44 region [20000, 20002].
        // Endpoint term = 42 - 20002 = -19960 -> score < 0 on BOTH cores (base 3.0 and 10.0).
        val outgoingLoudness = uniform(0.0, 39.0, 1.0, -10.0) +
            samples(40.0 to -62.0, 41.0 to -66.0, 42.0 to -70.0)
        val incomingLoudness = listOf(
            LoudnessSample(-28.0, 0.0),
            LoudnessSample(-60.0, 19999.0),
            LoudnessSample(-28.0, 20000.0),
            LoudnessSample(-28.0, 20001.0)
        ) + uniform(20002.0, 20012.0, 1.0, -20.0)
        val incomingInfo = track(20012.0, listOf(20002.0 to 20012.0))
        assertNull(
            planForTest(
                outgoingTrack(42.0), outgoingLoudness, 42.0,
                incomingInfo, incomingLoudness, 20012.0
            )
        )
        assertNull(
            planForTest(
                outgoingTrack(42.0), outgoingLoudness, 42.0,
                incomingInfo, incomingLoudness, 20012.0, core = PlannerCore.CORE26
            )
        )

        // Exact endpoint-term score check with CORE26 base 3.0 and CORE27 base 10.0.
        val regions = SmartCrossFadeRegions(40.0, 42.0, 5000.0, 5002.0)
        val scores26 = SmartCrossFadePlanner.scoreCandidates(
            regions, 0, 0.0, lateToEarly = true, core = PlannerCore.CORE26
        )
        assertEquals(33, scores26.single { it.score != 0.0 }.style)
        assertEquals(-1.96, scores26.single { it.score != 0.0 }.score, tolerance)
        val scores27 = SmartCrossFadePlanner.scoreCandidates(regions, 0, 0.0, lateToEarly = true)
        assertEquals(5.04, scores27.single { it.score != 0.0 }.score, tolerance)
    }

    // ---- scoring ----

    @Test
    fun scoreCandidatesScoresOnlyThePreferredStyleAndAddsTheEndpointTerm() {
        val regions = SmartCrossFadeRegions(40.0, 50.0, 0.0, 10.0)
        // Default core is CORE27 -> base 10.0; CORE26 -> base 3.0.
        val scores = SmartCrossFadePlanner.scoreCandidates(regions, 0, 10.0, lateToEarly = true)
        assertEquals(listOf(3, 33, 4, 44), scores.map { it.style })
        assertEquals(10.04, scores[0].score, tolerance)
        assertEquals(0.0, scores[1].score, tolerance)
        assertEquals(0.0, scores[2].score, tolerance)
        assertEquals(0.0, scores[3].score, tolerance)

        val scores26 = SmartCrossFadePlanner.scoreCandidates(
            regions, 0, 10.0, lateToEarly = true, core = PlannerCore.CORE26
        )
        assertEquals(3.04, scores26[0].score, tolerance)

        // Accepted non-zero tag 1 scores style 4; rejected tags (neutral, unavailable, fall) empty.
        val tagOne = SmartCrossFadePlanner.scoreCandidates(regions, 1, 10.0, lateToEarly = true)
        assertEquals(10.04, tagOne[2].score, tolerance)
        assertEquals(0.0, tagOne[0].score, tolerance)
        for (rejected in listOf(
            SmartCrossFadePlanner.TREND_NEUTRAL,
            SmartCrossFadePlanner.TREND_UNAVAILABLE,
            0x40, 0x41, -1, 0x42
        )) {
            assertTrue(
                SmartCrossFadePlanner.scoreCandidates(regions, rejected, 10.0, lateToEarly = true).isEmpty()
            )
        }

        val shortTail = SmartCrossFadePlanner.scoreCandidates(regions, 0, 4.999, lateToEarly = true)
        assertEquals(10.04, shortTail[1].score, tolerance)

        // lateToEarly=false removes the endpoint term; a negative term overwhelms the base when < 0.
        val withoutEndpoint = SmartCrossFadePlanner.scoreCandidates(regions, 0, 10.0, false)
        assertEquals(10.0, withoutEndpoint[0].score, tolerance)
        val negativeTerm = SmartCrossFadePlanner.scoreCandidates(
            SmartCrossFadeRegions(0.0, 2.0, 10.0, 12.0), 0, 10.0, lateToEarly = true
        )
        assertEquals(9.99, negativeTerm[0].score, tolerance)
        val negativeTerm26 = SmartCrossFadePlanner.scoreCandidates(
            SmartCrossFadeRegions(0.0, 2.0, 10.0, 12.0), 0, 10.0, lateToEarly = true,
            core = PlannerCore.CORE26
        )
        assertEquals(2.99, negativeTerm26[0].score, tolerance)

        assertTrue(SmartCrossFadePlanner.scoreCandidates(null, 0, 10.0, true).isEmpty())
        assertTrue(SmartCrossFadePlanner.scoreCandidates(regions, -1, 10.0, true).isEmpty())
    }
}
