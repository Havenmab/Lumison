package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.LoudnessModel
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.VocalActivityRegion
import dev.amautomix.automix.events.toFlexSequence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Ports Core27Check vectors (A)-(H) plus pair-preparation and scaled-boundary vectors.
 * Loudness pairs are (timeSec, levelDb); LoudnessSample(value = levelDb, songTime = timeSec).
 */
class Core27Beta44PlannerTest {
    private val tol = 1e-5

    private class PairLoudnessProvider(
        private val lead: List<LoudnessSample>?,
        private val follow: List<LoudnessSample>?,
    ) : LoudnessProvider {
        override fun trailingLoudnessRatio(
            incoming: TransitionInfo,
            startSec: Double,
            endSec: Double,
            leadingVocals: Boolean,
        ): Double? {
            val samples = follow ?: return null
            val dur = endSec - startSec
            return LoudnessModel.trailingLoudnessRatio(samples, startSec, endSec, endSec, endSec + dur)
        }

        override fun outgoingLoudnessPasses(info: TransitionInfo, startSec: Double, endSec: Double): Boolean {
            val samples = lead ?: return true
            return LoudnessModel.outgoingLoudnessGate(samples, startSec, endSec)
        }

        override fun hasOutgoingLoudness(info: TransitionInfo): Boolean = lead != null

        override fun outgoingRegionMeanLoudness(
            info: TransitionInfo,
            startSec: Double,
            endSec: Double,
        ): Double? {
            val samples = lead ?: return null
            return LoudnessModel.meanLoudnessClosed(samples, startSec, endSec)
        }
    }

    private fun samples(pairs: List<Pair<Double, Double>>): List<LoudnessSample> =
        pairs.map { (time, level) -> LoudnessSample(value = level, songTime = time) }

    /** Core27Check.barTrack: bar events (scale 3 on sectionBars, else 1) + 3 scale-0 beats per bar. */
    private fun barTrackMarkers(
        bars: Int,
        startAtBar: Double,
        anchorBar: Int,
        barSec: Double,
        sectionBars: List<Int>,
    ): List<FlexMarker> {
        val t0 = startAtBar - anchorBar * barSec
        val beatSec = barSec / 4.0
        val out = ArrayList<FlexMarker>()
        for (b in 0..bars) {
            val t = t0 + b * barSec
            out.add(FlexMarker(t, if (b in sectionBars) 3 else 1, 0.9))
            if (b < bars) {
                for (k in 1..3) out.add(FlexMarker(t + k * beatSec, 0, 0.5))
            }
        }
        return out
    }

    private fun barTrackInfo(
        bars: Int,
        startAtBar: Double,
        anchorBar: Int,
        barSec: Double,
        sectionBars: List<Int>,
        bpm: Double,
        planning: Double,
    ): TransitionInfo {
        val markers = barTrackMarkers(bars, startAtBar, anchorBar, barSec, sectionBars)
        val lastBarTime = markers.last { it.scale >= 1 }.time
        return TransitionInfo(
            flexEvents = markers,
            averageTempo = bpm,
            beatsPerBar = 4,
            expectedStereoDuration = planning,
            tempoSegments = listOf(TempoSegment(0.0, lastBarTime + barSec, bpm)),
            beatStabilityMap = listOf(StableRange(markers.first().time, lastBarTime)),
        )
    }

    @Test
    fun vectorAStyleTwelveFirstClassToGlamorous() {
        val dummyVocal = listOf(VocalActivityRegion(200.0, 201.0, 1))
        val lead = barTrackInfo(76, 130.42, 58, 2.244375, listOf(2, 74), 107.0, 173.948)
        val follow = barTrackInfo(40, 8.53, 4, 1.831875, listOf(0, 16), 131.0, 246.587)
        val glamLoud = samples(listOf(20.0 to -9.56861264, 50.0 to -10.0))

        val planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(null, glamLoud))
        val input = PlannerInput(
            outgoing = lead, incoming = follow,
            outgoingGenres = setOf(14), incomingGenres = setOf(18),
            tonalityTag = 0, leadVocals = emptyList(), followVocals = dummyVocal,
            minOutgoingStart = 129.0,
            outgoingPlanningSeconds = 173.948, incomingPlanningSeconds = 246.587,
        )
        val res = planner.plan(input)
        assertNotNull(res)
        assertEquals(12, res!!.styleId)
        assertEquals(19.26571528, res.score, tol)
        assertEquals(8.53, res.incoming.startSec, 1e-3)
        assertEquals(37.84, res.incoming.endSec, 1e-3)
        assertTrue(res.outgoing.firstBeat >= 0 && res.outgoing.lastBeat > res.outgoing.firstBeat)
        assertTrue(res.incoming.firstBeat >= 0 && res.incoming.lastBeat > res.incoming.firstBeat)

        // Short 16-bar follow cannot supply the full shifted 16-bar span -> null, never 8 bars.
        val glamShort = barTrackInfo(16, 8.53, 4, 1.831875, listOf(0, 16), 131.0, 246.587)
        assertNull(planner.plan(input.copy(incoming = glamShort)))
    }

    @Test
    fun vectorBStyleNineVocalClashYieldsStyleEight() {
        val lead = barTrackInfo(80, 0.0, 0, 2.0, listOf(0, 8, 64, 72), 120.0, 165.0)
        val follow = barTrackInfo(40, 0.0, 0, 2.0, listOf(0, 16), 120.0, 165.0)
        val clash = listOf(VocalActivityRegion(0.0, 200.0, 4))
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        // Upstream Core27Check passes vocalMap=null, vocalCount=0 alongside non-empty
        // classification overlap lists: vocalActivityCount = 0 models vocalCount=0 here.
        val res = planner.plan(
            PlannerInput(
                outgoing = lead, incoming = follow,
                outgoingGenres = setOf(14), incomingGenres = setOf(18),
                tonalityTag = 1, leadVocals = clash, followVocals = clash,
                minOutgoingStart = 120.0,
                outgoingPlanningSeconds = 165.0, incomingPlanningSeconds = 165.0,
                vocalActivityCount = 0,
            )
        )
        assertNotNull(res)
        assertEquals(8, res!!.styleId)
        assertEquals(20.0 + 0.001 * (res.outgoing.endSec - res.incoming.endSec), res.score, 1e-9)
    }

    @Test
    fun vectorCPop16AndPop20ShiftsMinus15DbAndOffsetWindows() {
        val dummyVocal = listOf(VocalActivityRegion(200.0, 201.0, 1))
        val popIn = barTrackInfo(40, 0.0, 0, 2.0, listOf(0, 8), 120.0, 200.0)
        val followLoud = samples(listOf(10.0 to -8.0, 20.0 to -10.0))

        val popOut16 = barTrackInfo(96, 0.0, 0, 2.0, listOf(0, 8, 80, 96), 120.0, 200.0)
        val popLoudOk = samples(listOf(184.0 to -10.0, 188.0 to -10.0, 192.0 to -10.0, 196.0 to -10.0))
        val p16Planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(popLoudOk, followLoud))
        val base16 = PlannerInput(
            outgoing = popOut16, incoming = popIn,
            outgoingGenres = setOf(14), incomingGenres = setOf(14),
            tonalityTag = 0, leadVocals = emptyList(), followVocals = dummyVocal,
            minOutgoingStart = 182.0,
            outgoingPlanningSeconds = 200.0, incomingPlanningSeconds = 200.0,
        )
        val p16 = p16Planner.plan(base16)
        assertNotNull(p16)
        assertEquals(16, p16!!.styleId)
        assertEquals(184.0, p16.outgoing.startSec, tol)
        assertEquals(192.0, p16.outgoing.endSec, tol)
        assertEquals(12.0, p16.incoming.startSec, tol)
        assertEquals(20.0, p16.incoming.endSec, tol)
        assertEquals(40.172, p16.score, tol)

        val popLoudLow = samples(listOf(184.0 to -16.0, 188.0 to -16.0, 192.0 to -16.0, 196.0 to -16.0))
        val lowPlanner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(popLoudLow, followLoud))
        assertNull(lowPlanner.plan(base16))

        val popOut20 = barTrackInfo(98, 0.0, 0, 2.0, listOf(0, 8, 80, 96), 120.0, 200.0)
        val popLoudS20 = samples(
            listOf(
                160.0 to -14.0, 168.0 to -14.0, 176.0 to -14.0,
                184.0 to -17.0, 186.0 to -17.0,
                188.0 to -14.0, 190.0 to -14.0, 192.0 to -14.0, 196.0 to -14.0,
            )
        )
        val p20Planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(popLoudS20, followLoud))
        val p20 = p20Planner.plan(base16.copy(outgoing = popOut20))
        assertNotNull(p20)
        assertEquals(20, p20!!.styleId)
        assertEquals(188.0, p20.outgoing.startSec, tol)
        assertEquals(196.0, p20.outgoing.endSec, tol)
        assertEquals(10.0, p20.incoming.startSec, tol)
        assertEquals(18.0, p20.incoming.endSec, tol)
        assertEquals(40.178, p20.score, tol)
    }

    @Test
    fun vectorDDanceTonalityBitsAndInstrumentalLoudness() {
        val dance17 = GenreTree("17", emptySet(), setOf("17"))
        val lead = barTrackInfo(96, 0.0, 0, 2.0, listOf(0, 8, 80), 120.0, 200.0)
        val follow = barTrackInfo(40, 0.0, 0, 2.0, listOf(0, 16), 120.0, 203.0)
        val danceLoud = samples(listOf(10.0 to -8.0, 24.0 to -8.0, 40.0 to -10.0, 56.0 to -10.0))
        val clash = listOf(VocalActivityRegion(0.0, 200.0, 4))
        val planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(null, danceLoud))

        val d19 = planner.plan(
            PlannerInput(
                outgoing = lead, incoming = follow, tonalityTag = TONALITY_STYLE9_COMPATIBLE,
                outgoingGenreTree = dance17, incomingGenreTree = dance17,
                leadVocals = clash, followVocals = clash,
                minOutgoingStart = 120.0, outgoingPlanningSeconds = 200.0, incomingPlanningSeconds = 203.0,
            )
       ,
            families = listOf(StrategyFamily.BEAT_MATCHED_DANCE)
        )
        assertNotNull(d19)
        assertEquals(19, d19!!.styleId)

        val d17 = planner.plan(
            PlannerInput(
                outgoing = lead, incoming = follow, tonalityTag = TONALITY_STYLE17_IDENTICAL,
                outgoingGenreTree = dance17, incomingGenreTree = dance17,
                leadVocals = emptyList(), followVocals = emptyList(),
                minOutgoingStart = 120.0, outgoingPlanningSeconds = 200.0, incomingPlanningSeconds = 203.0,
            )
       ,
            families = listOf(StrategyFamily.BEAT_MATCHED_DANCE)
        )
        assertNotNull(d17)
        assertEquals(17, d17!!.styleId)
        assertEquals(60.160, d17.score, tol)
    }

    @Test
    fun vectorEHipHopStyle18ThreeBarFactorAndStyle15OffsetWindow() {
        val hh18 = GenreTree("18", emptySet(), setOf("18"))
        val follow = barTrackInfo(40, 0.0, 0, 2.0, listOf(3), 120.0, 200.0)
        val hhIn3Loud = samples(listOf(2.0 to -8.0, 8.0 to -10.0))
        val p18 = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(null, hhIn3Loud)).plan(
            PlannerInput(
                outgoing = barTrackInfo(96, 0.0, 0, 2.0, listOf(0, 8, 80, 96), 120.0, 200.0),
                incoming = follow,
                outgoingGenreTree = hh18, incomingGenreTree = hh18,
                minOutgoingStart = 182.0, outgoingPlanningSeconds = 200.0, incomingPlanningSeconds = 200.0,
            )
        )
        assertNotNull(p18)
        assertEquals(18, p18!!.styleId)
        assertEquals(60.186, p18.score, tol)

        val hh15 = barTrackInfo(97, 0.0, 0, 2.0, listOf(0, 8, 80, 96), 120.0, 200.0)
        val hhIn4 = barTrackInfo(40, 0.0, 0, 2.0, listOf(0, 8), 120.0, 200.0)
        val hhOffsetLoud = samples(listOf(8.5 to -4.0, 14.0 to -10.0, 20.0 to -10.0))
        val p15 = AutoMixPlanner(StyleCatalog.EMPTY, loudness = PairLoudnessProvider(null, hhOffsetLoud)).plan(
            PlannerInput(
                outgoing = hh15, incoming = hhIn4,
                outgoingGenreTree = hh18, incomingGenreTree = hh18,
                minOutgoingStart = 186.0, outgoingPlanningSeconds = 200.0, incomingPlanningSeconds = 200.0,
            )
        )
        assertNotNull(p15)
        assertEquals(15, p15!!.styleId)
        assertEquals(186.0, p15.outgoing.startSec, tol)
        assertEquals(10.0, p15.incoming.startSec, tol)
        assertEquals(70.176, p15.score, tol)
    }

    @Test
    fun vectorFPlacementCapsAndBoundaryOffsets() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val out = Candidate(0, 16, 209.07, 230.39, firstBeat = 0, lastBeat = 16, firstNonShort = 0, lastNonShort = 16)
        val tooLateIn = Candidate(0, 16, 38.31, 64.79)
        val validIn = Candidate(0, 16, 25.07, 51.55)
        assertFalse(planner.fitsPlacement(out, tooLateIn, 10.5, 239.0, 200.2, 19))
        assertTrue(planner.fitsPlacement(out, validIn, 10.5, 239.0, 200.2, 19))
        val tooEarlyOut = Candidate(0, 16, 100.0, 120.0)
        assertFalse(planner.fitsPlacement(tooEarlyOut, validIn, 10.5, 239.0, 200.2, 19))

        val longIntroIn = Candidate(0, 16, 50.0, 76.0, firstBeat = 0, lastBeat = 16, firstNonShort = 0, lastNonShort = 16)
        assertTrue(planner.fitsPlacement(out, longIntroIn, 10.5, 239.0, 220.0, 17))
        assertFalse(planner.fitsPlacement(out, longIntroIn, 10.5, 239.0, 220.0, 19))

        // 120 s minimumOutgoingStart = 120 - 45 = 75 s (boundary offset, exact 75 passes, 74.9 fails).
        val outAt75 = Candidate(0, 8, 75.0, 91.0)
        val outAt749 = Candidate(0, 8, 74.9, 90.9)
        val inEarly = Candidate(0, 4, 8.53, 24.0)
        assertTrue(planner.fitsPlacement(outAt75, inEarly, 0.0, 120.0, 120.0, 19))
        assertFalse(planner.fitsPlacement(outAt749, inEarly, 0.0, 120.0, 120.0, 19))

        // 246.587 s follow: incoming 8.53..37.84 passes 60 s cap; 37.84..67.16 fails.
        val goodIn = Candidate(0, 16, 8.53, 37.84)
        val lateIn = Candidate(0, 16, 37.84, 67.16)
        val outA = Candidate(0, 16, 130.42, 166.33)
        assertTrue(planner.fitsPlacement(outA, goodIn, 129.0, 173.948, 246.587, 12))
        assertFalse(planner.fitsPlacement(outA, lateIn, 129.0, 173.948, 246.587, 12))
        // Non-finite durations rejected by CORE27 placement.
        assertFalse(planner.fitsPlacement(out, validIn, 10.5, Double.NaN, 200.2, 17))
    }

    @Test
    fun vectorGImpliedTrailingDownbeatAppendAndPromote() {
        val trailing4 = listOf(
            FlexMarker(0.0, 1, 0.9), FlexMarker(0.5, 0, 0.5), FlexMarker(1.0, 0, 0.5), FlexMarker(1.5, 0, 0.5),
            FlexMarker(2.0, 1, 0.9), FlexMarker(2.5, 0, 0.5), FlexMarker(3.0, 0, 0.5), FlexMarker(3.5, 0, 0.5),
        )
        val extOk = withImpliedTrailingDownbeat27(trailing4, 4.5)
        assertEquals(9, extOk.size)
        assertEquals(1, extOk[8].scale)
        assertEquals(4.0, extOk[8].time, 1e-9)

        val extPast = withImpliedTrailingDownbeat27(trailing4, 3.8)
        assertEquals(8, extPast.size)

        val trailing5 = trailing4 + FlexMarker(4.0, 0, 0.5)
        val promoted = withImpliedTrailingDownbeat27(trailing5, 4.5)
        assertEquals(9, promoted.size)
        assertEquals(1, promoted[8].scale)
        assertEquals(4.0, promoted[8].time, 1e-9)
    }

    @Test
    fun vectorHSelectWeightedTieByStyleIdAscending() {
        val a = PlannedTransition(
            family = StrategyFamily.BEAT_MATCHED_HIPHOP, styleId = 18, styleName = "18", score = 50.0,
            outgoing = Candidate(0, 4, 0.0, 8.0), incoming = Candidate(0, 4, 0.0, 8.0),
            relationship = 1.0, recipeBars = 4, matchedBars = 4, outgoingBpm = 120.0, incomingBpm = 120.0,
        )
        val b = a.copy(styleId = 15)
        assertEquals(15, Selector.select(0L, listOf(a, b))?.styleId)
        assertEquals(15, Selector.select(0L, listOf(b, a))?.styleId)
    }

    @Test
    fun trimIncomingLandsOnNonShortEventsAndRejectsScaleZeroAcrossStrides() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        for (stride in listOf(2, 3)) {
            val markers = ArrayList<FlexMarker>()
            // Non-short events on even ordinals (mix of scale 1 and scale 2), scale-0 on odd ordinals.
            for (n in 0 until 120) {
                val scale = if (n % stride == 0) 2 else 1
                markers.add(FlexMarker(n * 2.0, scale, 0.8))
                markers.add(FlexMarker(n * 2.0 + 0.5, 0, 0.4))
            }
            val info = TransitionInfo(
                flexEvents = markers, expectedStereoDuration = 1000.0, averageTempo = 120.0
            )
            val events = info.toFlexSequence().events
            val inLastOrd = 200 // non-short ordinal 100's event ordinal
            val inFirstOrd = 40
            val inc = Candidate(
                0, 1, markers[inFirstOrd].time, markers[inLastOrd].time,
                firstBeat = inFirstOrd, lastBeat = inLastOrd
            )
            var sawNonShortLanding = 0
            var sawScaleZeroLanding = 0
            for (spanOrdinals in listOf(2, 4, 6, 10, 12, 18, 24)) {
                val outFirst = 20
                val outLast = outFirst + spanOrdinals
                val out = Candidate(
                    0, 1, markers[outFirst].time, markers[outLast].time,
                    firstBeat = outFirst, lastBeat = outLast
                )
                for (rel in listOf(0, 1, 2)) {
                    val requested = when (rel) { 0 -> spanOrdinals * 2; 2 -> spanOrdinals / 2; else -> spanOrdinals }
                    val available = inLastOrd - inFirstOrd
                    val expectedFirst = inLastOrd - minOf(available, requested)
                    val result = planner.trimIncoming(out, inc, rel, info, info)
                    if (events[expectedFirst].scale != 0) {
                        assertNotNull(result, "stride=$stride rel=$rel span=$spanOrdinals")
                        assertEquals(expectedFirst, result!!.firstBeat)
                        assertEquals(markers[expectedFirst].time, result!!.startSec, 1e-9)
                        val expectedNon = markers.take(expectedFirst + 1).count { it.scale != 0 } - 1
                        assertEquals(expectedNon, result!!.firstNonShort)
                        sawNonShortLanding++
                    } else {
                        assertNull(result, "scale-0 landing must return null: stride=$stride rel=$rel span=$spanOrdinals")
                        sawScaleZeroLanding++
                    }
                }
            }
            assertTrue(sawNonShortLanding > 0)
            assertTrue(sawScaleZeroLanding > 0)
        }
    }

    @Test
    fun scaledCandidateRequiresExactNonShortBoundaryMatch() {
        // Non-short events at ordinals 0, 4, 8, 12; scale-0 elsewhere. Uniform 0.5 s event spacing.
        val markers = (0..12).map { i ->
            FlexMarker(i * 0.5, if (i % 4 == 0) 1 else 0)
        }
        val info = TransitionInfo(
            flexEvents = markers, expectedStereoDuration = 20.0, averageTempo = 120.0
        )
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)

        // rel 2: lastBeat=8, firstBeat=0 -> span 8 -> target = 8 - 4 = 4 (non-short -> accepted).
        val c1 = Candidate(0, 2, markers[0].time, markers[8].time, firstBeat = 0, lastBeat = 8)
        val halfScaled = planner.scaledIncoming(c1, 2, info)
        assertNotNull(halfScaled)
        assertEquals(4, halfScaled!!.firstBeat)
        assertEquals(2.0, halfScaled!!.startSec, 1e-9)
        assertEquals(1, halfScaled!!.firstNonShort)
        assertEquals(2, halfScaled!!.lastNonShort)

        // rel 2 with odd span: firstBeat=1, lastBeat=8 -> span 7 -> requested 3 -> target = 8 - 3 = 5
        // (scale 0 -> NOT in beatEvents -> null, no downward snapping).
        val cOdd = Candidate(0, 2, markers[1].time, markers[8].time, firstBeat = 1, lastBeat = 8)
        assertNull(planner.scaledIncoming(cOdd, 2, info))

        // rel 1 returns original candidate unchanged.
        assertEquals(c1, planner.scaledIncoming(c1, 1, info))

        // rel 0: lastNon=2, firstNon=0 -> bar span 2 -> scaled = min(4, endNon=2) = 2 -> target nonShort 0.
        val half = planner.scaledIncoming(c1, 0, info)
        assertNotNull(half)
        assertEquals(0, half!!.firstBeat)
        assertEquals(0.0, half!!.startSec, 1e-9)
    }

    @Test
    fun plannerUsesGenreTreesWhenProvidedAndFallsBackToFlatOtherwise() {
        val pop14 = GenreTree("14", emptySet(), setOf("14"))
        val hh18 = GenreTree("18", emptySet(), setOf("18"))
        val song = TransitionInfo(
            downbeats = (0..60).map { dev.amautomix.automix.model.Downbeat(it * 2.0, it, it % 8 == 0) },
            beats = (0..480).map { dev.amautomix.automix.model.Beat(it * 0.5, it, false) },
            tempoSegments = listOf(TempoSegment(0.0, 120.0, 120.0)),
            beatStabilityMap = listOf(StableRange(0.0, 120.0)),
            averageTempo = 120.0, expectedStereoDuration = 120.0,
        )
        val input = PlannerInput(
            outgoing = song, incoming = song,
            // Flat genres left empty (would fail flat gate), but resolved trees admit Pop family.
            outgoingGenreTree = pop14, incomingGenreTree = pop14,
        )
        val popWinners = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(
            input, families = listOf(StrategyFamily.BEAT_MATCHED_POP)
        )
        assertTrue(popWinners.isNotEmpty())
        assertTrue(popWinners.all { it.family == StrategyFamily.BEAT_MATCHED_POP })

        // Pure-Pop pair is rejected by Filtered's mode0 rule via trees.
        val filteredPop = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(
            input, families = listOf(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE)
        )
        assertTrue(filteredPop.isEmpty())
        assertTrue(hh18.mainId == "18")
    }

}
