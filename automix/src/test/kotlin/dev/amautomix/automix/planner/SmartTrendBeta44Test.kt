package dev.amautomix.automix.planner

import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.TransitionInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Beta44 / beta45 Smart trend and scoring parity tests: ports the numeric vectors of upstream
 * SmartRegionCheck.java and boundary cases for computeTrendTag, isIncomingTrendAccepted,
 * preferredStyleFromTrend, scoreCandidates, -60 dB non-silent prefixes and safety margins.
 */
class SmartTrendBeta44Test {
    private val tolerance = 1e-12

    private fun samples(vararg timeLevel: Pair<Double, Number>): List<LoudnessSample> =
        timeLevel.map { (time, level) -> LoudnessSample(level.toDouble(), time) }

    private fun uniform(start: Double, end: Double, step: Double, level: Double): List<LoudnessSample> {
        val result = ArrayList<LoudnessSample>()
        var time = start
        while (time <= end + 1e-9) {
            result.add(LoudnessSample(level, time))
            time += step
        }
        return result
    }

    @Test
    fun incomingTrendAcceptanceBoundaries() {
        for (tag in intArrayOf(0, 1, 2, 0x3F)) {
            assertTrue(SmartCrossFadePlanner.isIncomingTrendAccepted(tag), "expected accepted: $tag")
        }
        for (tag in intArrayOf(-1, Int.MIN_VALUE, 0x40, 0x41, 0x80, 0xFE, 0xFF, Int.MAX_VALUE)) {
            assertFalse(SmartCrossFadePlanner.isIncomingTrendAccepted(tag), "expected rejected: $tag")
        }
    }

    @Test
    fun pureComputeTrendTagCoversAllResultCodesAndBranchWindows() {
        val planner = SmartCrossFadePlanner

        // Unavailable on non-finite delta.
        assertEquals(0xFE, planner.computeTrendTag(Double.NaN, 5.0, true, -5.0, true))
        assertEquals(0xFE, planner.computeTrendTag(Double.POSITIVE_INFINITY, 5.0, true, -5.0, true))
        assertEquals(0xFE, planner.computeTrendTag(Double.NEGATIVE_INFINITY, 5.0, true, -5.0, true))

        // Neutral band (-6, +6) regardless of slopes/consistency; +6 and -6 are outside the band.
        assertEquals(0x80, planner.computeTrendTag(5.999, 10.0, true, -10.0, true))
        assertEquals(0x80, planner.computeTrendTag(0.0, Double.NaN, false, Double.NaN, false))
        assertEquals(0x80, planner.computeTrendTag(-5.999, 10.0, true, -10.0, true))

        // Rising branch delta >= +6.0 uses FIRST slope/consistency -> 0x00 or 0x01.
        assertEquals(0x00, planner.computeTrendTag(6.0, 1.0, true, -2.0, true))
        assertEquals(0x00, planner.computeTrendTag(12.0, 3.5, true, 0.0, false))
        assertEquals(0x01, planner.computeTrendTag(6.0, 0.999, true, -2.0, true))
        assertEquals(0x01, planner.computeTrendTag(6.0, -2.0, true, -2.0, true))
        assertEquals(0x01, planner.computeTrendTag(6.0, 2.0, false, -2.0, true))
        assertEquals(0x01, planner.computeTrendTag(6.0, Double.NaN, true, -2.0, true))

        // Falling branch delta <= -6.0 uses SECOND slope/consistency -> 0x41 or 0x40.
        assertEquals(0x41, planner.computeTrendTag(-6.0, 5.0, true, -1.0, true))
        assertEquals(0x41, planner.computeTrendTag(-20.0, 0.0, false, -3.0, true))
        assertEquals(0x40, planner.computeTrendTag(-6.0, -5.0, true, -0.999, true))
        assertEquals(0x40, planner.computeTrendTag(-6.0, -5.0, true, 1.0, true))
        assertEquals(0x40, planner.computeTrendTag(-6.0, -5.0, true, -2.0, false))
        assertEquals(0x40, planner.computeTrendTag(-6.0, -5.0, true, Double.NaN, true))
    }

    @Test
    fun sampleRangeComputeTrendTagComputesMeansSlopesAndBounds() {
        val planner = SmartCrossFadePlanner
        // First window indices [0, 4) ramp -36,-34,-32,-30 (mean -33, slope +2); second [4, 8) -20 flat (mean -20).
        val rise = samples(
            0.0 to -36.0, 1.0 to -34.0, 2.0 to -32.0, 3.0 to -30.0,
            4.0 to -20.0, 5.0 to -20.0, 6.0 to -20.0, 7.0 to -20.0
        )
        assertEquals(0x00, planner.computeTrendTag(rise, 0, 4, 4, 8))
        assertEquals(0xFE, planner.computeTrendTag(rise, 4, 4, 4, 8))
        assertEquals(0xFE, planner.computeTrendTag(rise, 0, 4, 8, 8))
        assertEquals(0xFE, planner.computeTrendTag(rise, -1, 4, 4, 8))
        assertEquals(0xFE, planner.computeTrendTag(rise, 0, 4, 4, 9))
        val withNaN = rise.toMutableList()
        withNaN[5] = LoudnessSample(Double.NaN, 5.0)
        assertEquals(0xFE, planner.computeTrendTag(withNaN, 0, 4, 4, 8))
    }

    @Test
    fun upstreamSmartRegionCheckTrendVectors() {
        val planner = SmartCrossFadePlanner
        val outSection = Section(10.0, 20.0)

        // SmartRegionCheck fadeMap (time, level) -> 0x41 outgoing.
        val fadeMap = samples(
            10.0 to -20, 11.0 to -20, 12.0 to -20, 13.0 to -20, 14.0 to -20,
            15.0 to -20, 16.0 to -20, 17.0 to -20, 18.0 to -20, 19.0 to -20, 20.0 to -20,
            21.0 to -22, 22.0 to -24, 23.0 to -26, 24.0 to -28, 25.0 to -30,
            26.0 to -32, 27.0 to -34, 28.0 to -36, 29.0 to -38, 30.0 to -40
        )
        assertEquals(0x41, planner.sectionTrendTag(fadeMap, outSection, true))
        assertTrue(planner.acceptsSectionTrend(fadeMap, outSection, true))

        val slowFadeMap = samples(
            10.0 to -20, 11.0 to -20, 12.0 to -20, 13.0 to -20, 14.0 to -20,
            15.0 to -20, 16.0 to -20, 17.0 to -20, 18.0 to -20, 19.0 to -20, 20.0 to -20,
            21.0 to -28, 22.0 to -28, 23.0 to -28, 24.0 to -28, 25.0 to -28,
            26.0 to -28, 27.0 to -28, 28.0 to -28, 29.0 to -28, 30.0 to -28
        )
        assertEquals(-1, planner.sectionTrendTag(slowFadeMap, outSection, true))

        val nonMonoMap = samples(
            10.0 to -10, 11.0 to -10, 12.0 to -10, 13.0 to -10, 14.0 to -10,
            15.0 to -10, 16.0 to -10, 17.0 to -10, 18.0 to -10, 19.0 to -10, 20.0 to -10,
            21.0 to -25, 22.0 to -20, 23.0 to -30, 24.0 to -22, 25.0 to -35
        )
        assertEquals(-1, planner.sectionTrendTag(nonMonoMap, outSection, true))

        val quietMap = samples(
            10.0 to -35, 11.0 to -35, 12.0 to -35, 13.0 to -35, 14.0 to -35,
            15.0 to -35, 16.0 to -35, 17.0 to -35, 18.0 to -35, 19.0 to -35, 20.0 to -35,
            21.0 to -40, 22.0 to -40, 23.0 to -40, 24.0 to -40, 25.0 to -40
        )
        assertTrue(planner.sectionTrendTag(quietMap, outSection, true) < 0)

        // Incoming section (5, 10) from SmartRegionCheck.
        val incomingSection = Section(5.0, 10.0)
        val risingMap = samples(
            0.0 to -36, 1.0 to -34, 2.0 to -32, 3.0 to -30, 4.0 to -28, 5.0 to -26,
            6.0 to -20, 7.0 to -20, 8.0 to -20, 9.0 to -20, 10.0 to -20
        )
        val risingTag = planner.sectionTrendTag(risingMap, incomingSection, false)
        assertEquals(0, risingTag)
        assertTrue(planner.isIncomingTrendAccepted(risingTag))
        assertEquals(3, planner.preferredStyleFromTrend(risingTag, 10.0))
        assertEquals(33, planner.preferredStyleFromTrend(risingTag, 4.0))

        val flatRise = samples(
            0.0 to -30, 1.0 to -30, 2.0 to -30, 3.0 to -30, 4.0 to -30, 5.0 to -30,
            6.0 to -20, 7.0 to -20, 8.0 to -20, 9.0 to -20, 10.0 to -20
        )
        val flatRiseTag = planner.sectionTrendTag(flatRise, incomingSection, false)
        assertEquals(1, flatRiseTag)
        assertEquals(4, planner.preferredStyleFromTrend(flatRiseTag, 10.0))

        val noisyRise = samples(
            0.0 to -40, 1.0 to -20, 2.0 to -40, 3.0 to -20, 4.0 to -40,
            5.0 to -20, 6.0 to -20, 7.0 to -20, 8.0 to -20, 9.0 to -20, 10.0 to -20
        )
        val noisyTag = planner.sectionTrendTag(noisyRise, incomingSection, false)
        assertEquals(1, noisyTag)
        assertEquals(4, planner.preferredStyleFromTrend(noisyTag, 10.0))

        assertEquals(3, planner.preferredStyleFromTrend(0, 10.0))
        assertEquals(33, planner.preferredStyleFromTrend(0, 4.0))
        assertEquals(4, planner.preferredStyleFromTrend(1, 10.0))
        assertEquals(44, planner.preferredStyleFromTrend(1, 4.0))

        val regions = planner.stylingRegionsFromSections(168.5, 182.5, 0.0, 200.0)
        assertNotNull(regions)
        for (rejected in intArrayOf(0x80, 0xFE, 0x40, 0x41)) {
            assertFalse(planner.isIncomingTrendAccepted(rejected))
            assertEquals(-1, planner.preferredStyleFromTrend(rejected, 10.0))
            assertTrue(planner.scoreCandidates(regions, rejected, 10.0, true).isEmpty())
        }

        assertEquals(0xFE, planner.sectionTrendTag(emptyList(), incomingSection, false))
        assertFalse(planner.acceptsSectionTrend(emptyList(), incomingSection, false))
    }

    @Test
    fun upstreamSmartRegionCheckNonSilentAndCoreScoreVectors() {
        val planner = SmartCrossFadePlanner
        val fastFade = samples(
            10.0 to -20, 11.0 to -20, 12.0 to -20, 13.0 to -20, 14.0 to -28, 15.0 to -36
        )
        assertEquals(2.0, planner.outgoingNonSilentDuration(fastFade, 13.0), tolerance)

        val slowFadeMap = samples(
            10.0 to -20, 11.0 to -20, 12.0 to -20, 13.0 to -20, 14.0 to -20,
            15.0 to -20, 16.0 to -20, 17.0 to -20, 18.0 to -20, 19.0 to -20, 20.0 to -20,
            21.0 to -28, 22.0 to -28, 23.0 to -28, 24.0 to -28, 25.0 to -28,
            26.0 to -28, 27.0 to -28, 28.0 to -28, 29.0 to -28, 30.0 to -28
        )
        assertTrue(planner.outgoingNonSilentDuration(slowFadeMap, 20.0) > 0.0)

        val thresholdTail = samples(10.0 to -45.0, 11.0 to -59.9, 12.0 to -60.0, 13.0 to -10.0)
        assertEquals(1.0, planner.outgoingNonSilentDuration(thresholdTail, 10.0), tolerance)
        assertEquals(0.0, planner.outgoingNonSilentDuration(thresholdTail, 12.0), tolerance)

        // D5-11: Core 26 vs Core 27 Smart base score (3.0 vs 10.0).
        val regions = planner.stylingRegionsFromSections(168.5, 182.5, 0.0, 200.0)!!
        val scores26 = planner.scoreCandidates(regions, 0, 10.0, false, core = PlannerCore.CORE26)
        val scores27 = planner.scoreCandidates(regions, 0, 10.0, false, core = PlannerCore.CORE27)
        assertEquals(3.0, scores26[0].score, tolerance)
        assertEquals(10.0, scores27[0].score, tolerance)
        assertEquals(listOf(3, 33, 4, 44), scores27.map { it.style })
    }

    @Test
    fun outgoingAfterPlacementSafetyMarginMatchesUpstreamVectors() {
        val planner = SmartCrossFadePlanner
        val marginRegions = SmartCrossFadeRegions(50.5, 60.0, 0.0, 9.5)
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.ALLOWED,
            planner.outgoingAfterPlacement(marginRegions, 40.0, 100.0, 10.5)
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.TOO_EARLY,
            planner.outgoingAfterPlacement(SmartCrossFadeRegions(50.49, 60.0, 0.0, 9.51), 40.0, 100.0, 10.5)
        )
        assertEquals(
            SmartCrossFadePlanner.AfterPlacement.INVALID_REQUEST,
            planner.outgoingAfterPlacement(marginRegions, 90.0, 100.0, 10.5)
        )
    }

    @Test
    fun planAndRhythmicStartUsePhraseSnappedSectionIntervalsForFlexEvents() {
        // Outgoing: bars every 1 s at t=0..50, raw section markers at 0, 32, 40 (all on the
        // 4-bar phrase grid) -> snapped songStructure.sections = [0,32], [32,40]; last = [32,40].
        val outMarkers = (0..50).map { t -> FlexMarker(t.toDouble(), if (t in listOf(0, 32, 40)) 3 else 1) }
        // Incoming: bars every 1 s at t=0..60, raw section markers at 4, 10, 24. Marker t=10 snaps
        // onto next phrase-grid bar t=12 (tie -> next), so snapped boundaries are [4, 12, 24]
        // -> snapped sections [4,12], [12,24], whereas raw scale-3 intervals were [4,10], [10,24].
        val inMarkers = (0..60).map { t -> FlexMarker(t.toDouble(), if (t in listOf(4, 10, 24)) 3 else 1) }

        // Deliberately pass RAW intervals in TransitionInfo.sections: Smart must derive the
        // snapped intervals from flexEvents like TahoeFlexEvent.songStructure.
        val outgoingInfo = TransitionInfo(
            sections = listOf(Section(0.0, 32.0, 0), Section(32.0, 40.0, 1)),
            flexEvents = outMarkers,
            expectedStereoDuration = 50.0
        )
        val incomingInfo = TransitionInfo(
            sections = listOf(Section(4.0, 10.0, 0), Section(10.0, 24.0, 1)),
            flexEvents = inMarkers,
            expectedStereoDuration = 60.0
        )

        val outgoingLoudness = uniform(0.0, 39.0, 1.0, -10.0) +
            (0..10).map { i -> LoudnessSample(-14.0 - 2.0 * i, 40.0 + i) }
        // On snapped [4,12]: sectionMean = -24, headMean = -32, head slope +2 -> tag 0.
        // On raw [4,10]: mean = -28 -> delta +4 -> neutral 0x80 (rejected). Proves snapped section use.
        val incomingLoudness = (0..4).map { i -> LoudnessSample(-36.0 + 2.0 * i, i.toDouble()) } +
            uniform(5.0, 10.0, 1.0, -28.0) + uniform(11.0, 12.0, 1.0, -10.0) +
            uniform(13.0, 60.0, 1.0, -20.0)

        assertEquals(0x80, SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(4.0, 10.0), false))
        assertEquals(0, SmartCrossFadePlanner.sectionTrendTag(incomingLoudness, Section(4.0, 12.0), false))
        assertEquals(2.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 10.0), tolerance)
        assertEquals(3.0, SmartCrossFadePlanner.incomingRhythmicStart(incomingInfo, 1.0), tolerance)

        val decision = SmartCrossFadePlanner.plan(
            outgoing = outgoingInfo,
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = 50.0,
            incoming = incomingInfo,
            incomingLoudness = incomingLoudness,
            incomingDurationSeconds = 60.0,
            currentOutgoingPositionSeconds = 0.0
        )
        assertNotNull(decision)
        decision!!
        assertEquals(3, decision.styleId)
        assertEquals(0, decision.incomingTag)
        assertEquals(10.0, decision.outgoingNonSilentSeconds, tolerance)
        assertEquals(SmartCrossFadeRegions(40.0, 50.0, 2.0, 12.0), decision.regions)
        assertEquals(10.038, decision.score, tolerance)

        // CORE26 base score (3.0) vs default CORE27 (10.0) forwarded through plan.
        val decision26 = SmartCrossFadePlanner.plan(
            outgoing = outgoingInfo,
            outgoingLoudness = outgoingLoudness,
            outgoingDurationSeconds = 50.0,
            incoming = incomingInfo,
            incomingLoudness = incomingLoudness,
            incomingDurationSeconds = 60.0,
            currentOutgoingPositionSeconds = 0.0,
            core = PlannerCore.CORE26
        )!!
        assertEquals(3.038, decision26.score, tolerance)

        // Live safety margin forwarded by plan: position 36 s + 10.5 = 46.5 > outgoingStart 40 -> null;
        // position 29.5 s + 10.5 = 40.0 == outgoingStart -> ALLOWED -> non-null.
        assertNull(
            SmartCrossFadePlanner.plan(
                outgoing = outgoingInfo,
                outgoingLoudness = outgoingLoudness,
                outgoingDurationSeconds = 50.0,
                incoming = incomingInfo,
                incomingLoudness = incomingLoudness,
                incomingDurationSeconds = 60.0,
                currentOutgoingPositionSeconds = 36.0,
                safetyMarginSeconds = 10.5
            )
        )
        assertNotNull(
            SmartCrossFadePlanner.plan(
                outgoing = outgoingInfo,
                outgoingLoudness = outgoingLoudness,
                outgoingDurationSeconds = 50.0,
                incoming = incomingInfo,
                incomingLoudness = incomingLoudness,
                incomingDurationSeconds = 60.0,
                currentOutgoingPositionSeconds = 29.5,
                safetyMarginSeconds = 10.5
            )
        )

        // Fewer than two snapped section boundaries (single scale-3 marker) -> no songStructure
        // sections -> Smart declines even when TransitionInfo.sections is non-empty.
        val oneMarkerIncoming = incomingInfo.copy(
            flexEvents = inMarkers.map { if (it.scale == 3 && it.time != 4.0) it.copy(scale = 1) else it }
        )
        assertNull(
            SmartCrossFadePlanner.plan(
                outgoing = outgoingInfo,
                outgoingLoudness = outgoingLoudness,
                outgoingDurationSeconds = 50.0,
                incoming = oneMarkerIncoming,
                incomingLoudness = incomingLoudness,
                incomingDurationSeconds = 60.0,
                currentOutgoingPositionSeconds = 0.0
            )
        )
    }
}
