package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.Automation
import dev.amautomix.automix.catalog.Curve
import dev.amautomix.automix.catalog.Instruction
import dev.amautomix.automix.catalog.Placement
import dev.amautomix.automix.catalog.RelativeTime
import dev.amautomix.automix.catalog.ScalarSpec
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.catalog.StyleDef
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.scheduler.PlaybackEndState
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class ScheduleAdmissionTest {
    private val tolerance = 1e-9

    private fun tsRate(
        startValue: Double,
        endValue: Double,
        startTime: RelativeTime = RelativeTime(0.0, 0.0),
        endTime: RelativeTime = RelativeTime(1.0, 0.0),
        curve: Curve = Curve.LINEAR
    ): Automation = Automation(
        parameterId = "ts_rate",
        startTime = startTime,
        endTime = endTime,
        startValue = ScalarSpec(startValue, null),
        endValue = ScalarSpec(endValue, null),
        curve = curve
    )

    private fun timeStretch(vararg automations: Automation): Instruction = Instruction(
        name = "TIME_STRETCHING",
        placement = Placement(RelativeTime(0.0, 0.0), RelativeTime(1.0, 0.0)),
        automations = automations.toList()
    )

    private fun styleWithTimeStretch(
        id: Int,
        outgoing: List<Instruction>,
        incoming: List<Instruction>
    ): StyleDef = StyleDef(
        id = id,
        name = "style-" + id,
        durationBars = 8,
        outgoing = outgoing,
        incoming = incoming
    )

    /** Fixture matching the shipped 8/9/12 TIME_STRETCHING shape (1->2 out, 2->1 in). */
    private fun linearRampStyle(
        id: Int = 8,
        outEnd: Double = 2.0,
        inStart: Double = 2.0,
        inEnd: Double = 1.0
    ): StyleDef = styleWithTimeStretch(
        id,
        listOf(timeStretch(tsRate(1.0, outEnd))),
        listOf(timeStretch(tsRate(inStart, inEnd)))
    )

    /**
     * Eight bars at 120 BPM: downbeats every 2 s and four events per bar. The event
     * ordinals mirror the target full event stream (bar events replace the shared beat).
     */
    private fun songView(bars: Int, barSeconds: Double = 2.0, beatsPerBar: Int = 4): ScheduleAdmission.SongView =
        ScheduleAdmission.SongView(
            downbeatTimes = (0..bars).map { it * barSeconds },
            eventOrdinals = (0..bars).map { (it * beatsPerBar).toLong() }
        )

    private fun singletonSong(span: Double, beats: Int = 4): ScheduleAdmission.SongView =
        ScheduleAdmission.SongView(listOf(0.0, span), listOf(0L, beats.toLong()))

    private fun makeSong(durationSeconds: Double = 120.0, bpm: Double = 120.0): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val barCount = (durationSeconds / barSeconds).toInt()
        val downbeats = (0..barCount).map { index ->
            Downbeat(time = index * barSeconds, barIndex = index, sectionBoundary = index % 8 == 0)
        }
        val sections = (0..barCount step 8).map { index ->
            Section(index * barSeconds, minOf((index + 8) * barSeconds, durationSeconds), index / 8)
        }
        return TransitionInfo(
            beats = (0 until (durationSeconds / (barSeconds / 4)).toInt()).map { index ->
                Beat(time = index * (barSeconds / 4), index = index)
            },
            downbeats = downbeats,
            phrases = listOf(Phrase(0.0, durationSeconds, 0)),
            sections = sections,
            averageTempo = bpm,
            beatsPerBar = 4,
            expectedStereoDuration = durationSeconds,
            tempoSegments = listOf(TempoSegment(0.0, durationSeconds, bpm)),
            beatStabilityMap = listOf(StableRange(0.0, durationSeconds))
        )
    }

    private fun danceInput(): PlannerInput = PlannerInput(
        outgoing = makeSong(),
        incoming = makeSong(),
        outgoingGenres = setOf(17),
        incomingGenres = setOf(17),
        tonalityTag = 1
    )

    /** The shipped style asset, byte-identical to the target transition_styles_27.json. */
    private fun shippedCatalog(): StyleCatalog? {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/assets/automix/TransitionStyles.json") }
            .firstOrNull { it.isFile }
            ?: return null
        return file.inputStream().use(StyleCatalog::load)
    }

    @Test
    fun numericAdmissionMirrorsTargetScalingAndFamilyEquality() {
        val filtered = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE
        val hipHop = StrategyFamily.BEAT_MATCHED_HIPHOP

        // Filtered families: beta34 requires scaledInBars == outBars.
        assertTrue(ScheduleAdmission.numericAdmits(filtered, 8, 8, 1))
        assertTrue(ScheduleAdmission.numericAdmits(filtered, 8, 4, 2)) // double: 4*2 == 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 4, 1)) // 4 != 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 8, 0)) // half: 4 != 8
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 4, 8, 1)) // scaledInBars > outBars
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 0, 8, 1))
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 8, 8, 3)) // invalid relationship

        // HipHop/Pop bar ratio gate (scoreStyle27): scaledInBars / outBars >= 0.75 and scaleRatio <= 1.
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 8, 4, 1)) // 4/8 = 0.5 < 0.75
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 8, 4, 0)) // half: 2/8 = 0.25
        assertTrue(ScheduleAdmission.numericAdmits(hipHop, 4, 3, 1)) // 3/4 = 0.75 boundary
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 4, 2, 1)) // 2/4 = 0.5 rejected
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 4, 8, 1))
        assertFalse(ScheduleAdmission.numericAdmits(hipHop, 4, 8, 2)) // double: scaleRatio 4 > 1

        // Style 8 is exempt from the non-HipHop/Pop equality rule in numericAdmits.
        assertTrue(ScheduleAdmission.numericAdmits(filtered, 4, 3, 1, styleId = 8))
        assertFalse(ScheduleAdmission.numericAdmits(filtered, 4, 3, 1, styleId = 12))

        // Pop recipeBars equality only applies when recipeBars > 0.
        val pop = StrategyFamily.BEAT_MATCHED_POP
        assertTrue(ScheduleAdmission.numericAdmits(pop, 4, 3, 1, styleId = 16, recipeBars = 4))
        assertFalse(ScheduleAdmission.numericAdmits(pop, 8, 6, 1, styleId = 16, recipeBars = 4))
        assertTrue(ScheduleAdmission.numericAdmits(pop, 8, 6, 1, styleId = 16, recipeBars = 0))
    }

    @Test
    fun beatSpanUsesFullFlexOrdinalsThenLegacyEventOrdinalsFallback() {
        val view = songView(4) // eventOrdinals = [0, 4, 8, 12, 16]
        // Exact full flex-event ordinals win even when shifted off a downbeat index.
        val exact = Candidate(
            firstIndex = 1, lastIndex = 3, startSec = 2.5, endSec = 10.5,
            firstBeat = 5, lastBeat = 21
        )
        assertEquals(16L, view.beatSpan(exact))
        // 4-arg legacy Candidate falls back to downbeat-indexed eventOrdinals.
        assertEquals(8L, view.beatSpan(Candidate(1, 3, 2.0, 6.0)))
        // Out-of-range legacy indices return null instead of throwing.
        assertEquals(null, view.beatSpan(Candidate(10, 12, 0.0, 4.0)))
    }

    @Test
    fun numericGatesScaleRatioAndStyleEightExemptionInScheduleRecipe() {
        val filtered = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE
        val styleEight = linearRampStyle(id = 8)
        val fourOut = Candidate(0, 4, 0.0, 8.0, firstBeat = 0, lastBeat = 16, firstNonShort = 0, lastNonShort = 4)
        val fourSong = ScheduleAdmission.SongView(
            (0..4).map { it * 2.0 }, (0..4).map { (it * 4).toLong() }
        )
        // 4:5 (rel = 1) has beat scaleRatio 20/16 = 1.25 > 1 + 1e-9 -> rejected even for style 8.
        val fiveIn = Candidate(0, 5, 0.0, 10.0, firstBeat = 0, lastBeat = 20, firstNonShort = 0, lastNonShort = 5)
        val fiveSong = ScheduleAdmission.SongView(
            (0..5).map { it * 2.0 }, (0..5).map { (it * 4).toLong() }
        )
        val fourFive = ScheduleAdmission.scheduleRecipe(
            filtered, styleEight, fourOut, fiveIn, 1, fourSong, fiveSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, fourFive.outcome)
        assertEquals(ScheduleAdmission.Failure.NUMERIC_BARS, fourFive.failure)
        assertNull(fourFive.schedule)

        // Style 8 with scaleRatio 0.75 is NOT rejected by the non-HH/Pop equality rule.
        val threeIn = Candidate(0, 3, 0.0, 6.0, firstBeat = 0, lastBeat = 12, firstNonShort = 0, lastNonShort = 3)
        val threeSong = ScheduleAdmission.SongView(
            (0..3).map { it * 2.0 }, (0..3).map { (it * 4).toLong() }
        )
        val styleEightThree = ScheduleAdmission.scheduleRecipe(
            filtered, styleEight, fourOut, threeIn, 1, fourSong, threeSong, recipeBars = 4
        )
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, styleEightThree.outcome,
            "style 8 4:3 must admit: " + styleEightThree.failure)
        assertNotNull(styleEightThree.schedule)
        // Right-aligned shorter incoming region: inDuration = 6 s, outDuration = 8 s -> starts at 2 s.
        assertEquals(2.0, styleEightThree.schedule!!.incoming.first().transitionStart, 1e-8)

        // A non-8, non-HH/Pop style (e.g. 12) IS rejected by equality for the same 4:3 ratio.
        val styleTwelveThree = ScheduleAdmission.scheduleRecipe(
            filtered, linearRampStyle(id = 12), fourOut, threeIn, 1, fourSong, threeSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, styleTwelveThree.outcome)
        assertEquals(ScheduleAdmission.Failure.NUMERIC_BARS, styleTwelveThree.failure)
    }

    @Test
    fun downbeatSongTimesUsesCandidateEndpointsAndInteriorDownbeats() {
        val song = songView(2)
        assertEquals(
            listOf(0.0, 2.0, 4.0),
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 2, 0.0, 4.0), song.downbeatTimes)
        )
        // Candidate endpoints need not coincide with a downbeat: the last point becomes the end.
        assertEquals(
            listOf(1.0, 2.0, 4.0),
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 2, 1.0, 4.0), song.downbeatTimes)
        )
        assertTrue(
            ScheduleAdmission.downbeatSongTimes(Candidate(0, 0, 1.0, 1.0), song.downbeatTimes).isEmpty()
        )
    }

    @Test
    fun alignedScheduleHandlesEqualAndUnequalLaneSpans() {
        val song = songView(8)
        val eightBars = Candidate(0, 8, 0.0, 16.0)
        val fourBars = Candidate(0, 4, 0.0, 8.0)
        val style = linearRampStyle()

        val equal = ScheduleAdmission.alignedBeatSchedule27(
            eightBars, eightBars,
            ScheduleAdmission.resolveLaneRamps(style, true, 0.0, 16.0, 32L),
            ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 16.0, 32L),
            song.downbeatTimes, song.downbeatTimes
        )
        assertNotNull(equal)
        // Equal lane spans -> outExitRate 1, so the clock runs 1:1 for 16 s.
        assertEquals(16.0, equal!!.durationSeconds, tolerance)
        assertEquals(16.0, equal.outgoing.last().songEnd, tolerance)
        assertEquals(16.0, equal.incoming.last().songEnd, tolerance)
        assertTrue(equal.outgoing.all { it.rate > 0.0 })
        assertTrue(equal.incoming.all { it.rate > 0.0 })

        // Double relationship: 8 outgoing bars vs 4 incoming bars, scaled to 8.
        val relationship = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = style,
            outgoing = eightBars,
            incoming = fourBars,
            relationshipIndex = 2,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, relationship.outcome)
        assertEquals(8, relationship.scaledIncomingBars)
        // outExitRate = 16 s / 8 s = 2; clock ramp 1->2 across 16 s.
        val schedule = relationship.schedule!!
        assertEquals(16.0 * ln(2.0), schedule.durationSeconds, tolerance)
        assertEquals(0.0, schedule.outgoing.first().transitionStart, tolerance)
        assertEquals(schedule.durationSeconds, schedule.outgoing.last().transitionEnd, tolerance)
        assertEquals(0.0, schedule.incoming.first().transitionStart, tolerance)
        assertEquals(schedule.durationSeconds, schedule.incoming.last().transitionEnd, tolerance)
        // The final step may end a fraction before the ramp endpoint because the 0.2 s boundary
        // ends at the region end; allow one small step's rate rounding.
        assertEquals(2.0, schedule.outgoing.last().rate, 0.02)
        assertEquals(0.5, schedule.incoming.first().rate, 0.02)
        assertEquals(1.0, schedule.incoming.last().rate, 0.02)
    }

    @Test
    fun rampEndpointCurveAndWindowMismatchesAreRejected() {
        val song = songView(8)
        val candidate = Candidate(0, 8, 0.0, 16.0)
        fun admit(style: StyleDef): ScheduleAdmission.Result = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = style,
            outgoing = candidate,
            incoming = candidate,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )

        val wrongEndpoint = admit(linearRampStyle(outEnd = 1.0))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, wrongEndpoint.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_ENDPOINT_MISMATCH, wrongEndpoint.failure)
        assertNull(wrongEndpoint.schedule)

        val wrongIncomingEndpoint = admit(linearRampStyle(inStart = 1.0, inEnd = 2.0))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, wrongIncomingEndpoint.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_ENDPOINT_MISMATCH, wrongIncomingEndpoint.failure)

        val nonLinear = admit(
            styleWithTimeStretch(
                8,
                listOf(timeStretch(tsRate(1.0, 2.0, curve = Curve.EASE_IN_2))),
                listOf(timeStretch(tsRate(2.0, 1.0)))
            )
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, nonLinear.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_CURVE_NOT_LINEAR, nonLinear.failure)

        val noRamp = admit(StyleDef(id = 8, name = "no-ramp", durationBars = 8))
        assertEquals(ScheduleAdmission.Outcome.REJECTED, noRamp.outcome)
        assertEquals(ScheduleAdmission.Failure.MISSING_TIME_STRETCH_RAMP, noRamp.failure)

        // Outgoing ramp covers only [0, 0.5] while incoming covers [0, 1]: normalized windows differ.
        val misaligned = admit(
            styleWithTimeStretch(
                8,
                listOf(timeStretch(tsRate(1.0, 2.0, endTime = RelativeTime(0.5, 0.0)))),
                listOf(timeStretch(tsRate(2.0, 1.0)))
            )
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, misaligned.outcome)
        assertEquals(ScheduleAdmission.Failure.RATE_WINDOW_MISALIGNED, misaligned.failure)
    }

    @Test
    fun alignedScheduleRejectsRegionsOutsideStepRange() {
        val style = linearRampStyle()
        val filtered = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE

        // Equal spans -> 1:1 clock. A 300 s region needs 1500 steps, over the 1024 capacity.
        val longSong = singletonSong(300.0)
        val longCandidate = Candidate(0, 1, 0.0, 300.0)
        val tooLong = ScheduleAdmission.scheduleRecipe(
            filtered, style, longCandidate, longCandidate, 1, longSong, longSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, tooLong.outcome)
        assertEquals(ScheduleAdmission.Failure.SCHEDULE_DURATION_OUT_OF_RANGE, tooLong.failure)

        // A 0.1 s region is shorter than a single 0.2 s preferred step.
        val shortSong = singletonSong(0.1)
        val shortCandidate = Candidate(0, 1, 0.0, 0.1)
        val tooShort = ScheduleAdmission.scheduleRecipe(
            filtered, style, shortCandidate, shortCandidate, 1, shortSong, shortSong
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, tooShort.outcome)
        assertEquals(ScheduleAdmission.Failure.SCHEDULE_DURATION_OUT_OF_RANGE, tooShort.failure)
    }

    @Test
    fun missingStyleDefinitionFallsBackToNumericOnly() {
        val song = songView(8)
        val eightBars = Candidate(0, 8, 0.0, 16.0)
        val fourBars = Candidate(0, 4, 0.0, 8.0)

        val undecided = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = null,
            outgoing = eightBars,
            incoming = eightBars,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.UNDECIDED, undecided.outcome)
        assertEquals(ScheduleAdmission.Failure.STYLE_DATA_MISSING, undecided.failure)
        assertTrue(undecided.admits)

        // Numeric failures must still reject without a style definition.
        val unequal = ScheduleAdmission.scheduleRecipe(
            family = StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            style = null,
            outgoing = eightBars,
            incoming = fourBars,
            relationshipIndex = 1,
            outgoingSong = song,
            incomingSong = song
        )
        assertEquals(ScheduleAdmission.Outcome.REJECTED, unequal.outcome)
        assertEquals(ScheduleAdmission.Failure.NUMERIC_BARS, unequal.failure)
    }

    @Test
    fun shippedCatalogCarriesTheTargetRateRamps() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!
        for (styleId in listOf(8, 9, 12)) {
            val style = loaded.byId(styleId)!!
            val outgoing = ScheduleAdmission.resolveLaneRamps(style, true, 0.0, 16.0, 32L)
            val outRate = outgoing.single { it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate" }
            assertEquals(1.0, outRate.startValue)
            assertEquals(2.0, outRate.endValue)
            assertEquals(Curve.LINEAR, outRate.curve)
            assertEquals(0.0, outRate.startSec, tolerance)
            assertEquals(16.0, outRate.endSec, tolerance)

            val incoming = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 16.0, 32L)
            val inRate = incoming.single { it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate" }
            assertEquals(2.0, inRate.startValue)
            assertEquals(1.0, inRate.endValue)
            assertEquals(Curve.LINEAR, inRate.curve)
            assertEquals(0.0, inRate.startSec, tolerance)
            assertEquals(16.0, inRate.endSec, tolerance)
        }
    }

    @Test
    fun plannerAdmitsShippedRampsAndRejectsABrokenShippedEndpoint() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!
        val input = danceInput()

        val withRampsWinners = AutoMixPlanner(loaded).evaluate(input)
        val withRamps = withRampsWinners.map { it.styleId }.toSet()
        val numericOnly = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(input)
            .map { it.styleId }.toSet()
        // Non-8 styles share the exact same numeric gate whether style is null (EMPTY catalog)
        // or resolved. Style 8's equality exemption requires a known style.id (style?.id == 8), so
        // compare non-8 style IDs between the StyleCatalog.EMPTY and shipped-catalog runs.
        assertTrue(withRamps.isNotEmpty())
        assertEquals(numericOnly.filter { it != 8 }, withRamps.filter { it != 8 })

        // The winner carries the exact ScheduleAdmission result (ramps + aligned schedule) so
        // the bridge can build its rate lane from it instead of rebuilding a 0.5 s grid.
        val nine = withRampsWinners.first { it.styleId == 9 }
        val admission = nine.scheduleAdmission
        assertNotNull(admission)
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, admission!!.outcome)
        val schedule = admission.schedule
        assertNotNull(schedule)
        schedule!!
        assertTrue(schedule.outgoing.isNotEmpty())
        assertTrue(schedule.incoming.isNotEmpty())
        assertEquals(nine.outgoing.startSec, schedule.outgoing.first().songStart, tolerance)
        assertEquals(nine.outgoing.endSec, schedule.outgoing.last().songEnd, tolerance)
        assertEquals(nine.incoming.startSec, schedule.incoming.first().songStart, tolerance)
        assertEquals(nine.incoming.endSec, schedule.incoming.last().songEnd, tolerance)
        val outRate = admission.outgoingRamps.single {
            it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
        }
        val inRate = admission.incomingRamps.single {
            it.instructionName == "TIME_STRETCHING" && it.parameterId == "ts_rate"
        }
        assertEquals(1.0, outRate.startValue)
        assertEquals(2.0, outRate.endValue)
        assertEquals(2.0, inRate.startValue)
        assertEquals(1.0, inRate.endValue)
        // alignedBeatSchedule27 validates the catalog 1->2 / 2->1 ramps and drives separate
        // lane clocks with scaleRatio = mult * inBeats / outBeats (TahoeStepSchedule.java:228-233).
        // For this equal-span, equal-bar fixture scaleRatio = 1 so both lanes run at 1x.
        val outExitRate = (nine.outgoing.endSec - nine.outgoing.startSec) /
            (nine.incoming.endSec - nine.incoming.startSec)
        assertEquals(1.0, schedule.outgoing.first().rate, 1e-6)
        assertEquals(outExitRate, schedule.outgoing.last().rate, 1e-6)
        assertEquals(1.0 / outExitRate, schedule.incoming.first().rate, 1e-6)
        assertEquals(1.0, schedule.incoming.last().rate, 1e-6)

        // With an empty catalog the ramp/schedule half is undecided; the numeric-only result is
        // kept and no schedule may be fabricated.
        val numericNine = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(input).first { it.styleId == 9 }
        val numericAdmission = numericNine.scheduleAdmission!!
        assertEquals(ScheduleAdmission.Outcome.UNDECIDED, numericAdmission.outcome)
        assertNull(numericAdmission.schedule)

        val styleEight = loaded.byId(8)!!
        val brokenOutgoing = styleEight.outgoing.map { instruction ->
            if (instruction.name == "TIME_STRETCHING") {
                instruction.copy(
                    automations = instruction.automations.map { automation ->
                        if (automation.parameterId == "ts_rate") {
                            automation.copy(endValue = ScalarSpec(1.0, null))
                        } else {
                            automation
                        }
                    }
                )
            } else {
                instruction
            }
        }
        val brokenCatalog = StyleCatalog.of(
            loaded.all().values.map { def ->
                if (def.id == 8) def.copy(outgoing = brokenOutgoing) else def
            }
        )
        val brokenWinners = AutoMixPlanner(brokenCatalog).evaluate(input)
        assertFalse(brokenWinners.any { it.styleId == 8 })
        assertTrue(brokenWinners.any { it.styleId == 9 })
    }

    private fun transitionTimeAtSongTime(steps: List<ScheduleAdmission.Step>, songSec: Double): Double {
        if (steps.isEmpty()) return 0.0
        if (songSec <= steps.first().songStart) return steps.first().transitionStart
        if (songSec >= steps.last().songEnd) return steps.last().transitionEnd
        for (step in steps) {
            if (songSec <= step.songEnd) {
                val fraction = (songSec - step.songStart) / (step.songEnd - step.songStart)
                return step.transitionStart + fraction * (step.transitionEnd - step.transitionStart)
            }
        }
        return steps.last().transitionEnd
    }

    @Test
    fun partialRateSchedulesMatch26B131ClosedForm() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        val loaded = catalog!!
        val previous = PlaybackEndState(song = 0.25, stretchedSong = 1.25)
        val outSpan = 6.4 // 4 bars at 150 BPM: 4 * (240/150) = 6.4 s
        val outBeats = 16L

        for ((styleId, family, fraction) in listOf(
            Triple(15, StrategyFamily.BEAT_MATCHED_HIPHOP, 0.75),
            Triple(16, StrategyFamily.BEAT_MATCHED_POP, 0.5)
        )) {
            val style = loaded.byId(styleId)!!
            for (inBars in listOf(3, 4)) {
                val inSpan = inBars * 2.0 // 120 BPM follow: 2.0 s per bar
                val inBeats = (inBars * 4).toLong()
                val outgoing = Candidate(
                    0, 4, 0.0, outSpan, 1.0,
                    firstBeat = 0, lastBeat = 16, firstNonShort = 0, lastNonShort = 4
                )
                val incoming = Candidate(
                    0, inBars, 0.0, inSpan, 1.0,
                    firstBeat = 0, lastBeat = inBars * 4, firstNonShort = 0, lastNonShort = inBars
                )
                val outView = ScheduleAdmission.SongView(
                    (0..4).map { it * 1.6 }, (0..4).map { (it * 4).toLong() }
                )
                val inView = ScheduleAdmission.SongView(
                    (0..inBars).map { it * 2.0 }, (0..inBars).map { (it * 4).toLong() }
                )
                val result = ScheduleAdmission.scheduleRecipe(
                    family = family,
                    style = style,
                    outgoing = outgoing,
                    incoming = incoming,
                    relationshipIndex = 1,
                    outgoingSong = outView,
                    incomingSong = inView,
                    outgoingPrevious = previous,
                    incomingPrevious = null,
                    recipeBars = 4
                )
                assertEquals(ScheduleAdmission.Outcome.ADMITTED, result.outcome,
                    "style $styleId inBars=$inBars rejected: " + result.failure)
                val schedule = result.schedule!!

                // Pure alignedBeatSchedule27 path with default relationshipIndex derivation agrees.
                val direct = ScheduleAdmission.alignedBeatSchedule27(
                    outgoing = outgoing,
                    incoming = incoming,
                    outgoingRamps = ScheduleAdmission.resolveLaneRamps(style, true, 0.0, outSpan, outBeats),
                    incomingRamps = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, inSpan, inBeats),
                    outgoingDownbeats = ScheduleAdmission.downbeatSongTimes(outgoing, outView.downbeatTimes),
                    incomingDownbeats = ScheduleAdmission.downbeatSongTimes(incoming, inView.downbeatTimes),
                    outgoingPrevious = previous
                )
                assertNotNull(direct)
                assertEquals(schedule.durationSeconds, direct!!.durationSeconds, 1e-12)

                val scaleRatio = inBeats.toDouble() / outBeats.toDouble()
                val outEndRate = (outSpan / inSpan) * scaleRatio
                val inStartRate = 1.0 / outEndRate
                assertEquals(0.80, outEndRate, 1e-12)
                assertEquals(1.25, inStartRate, 1e-12)

                val outRampTime = fraction * outSpan * ln(outEndRate) / (outEndRate - 1.0)
                val outEndTime = outRampTime + (1.0 - fraction) * outSpan / outEndRate
                val inRampTime = fraction * inSpan * ln(inStartRate) / (inStartRate - 1.0)
                val inDur = inRampTime + (1.0 - fraction) * inSpan
                val inOffset = maxOf(0.0, outEndTime - inDur)

                assertEquals(outEndTime, schedule.durationSeconds, 1e-8)
                assertEquals(outRampTime, transitionTimeAtSongTime(schedule.outgoing, fraction * outSpan), 1e-8)
                assertEquals(outEndTime, transitionTimeAtSongTime(schedule.outgoing, outSpan), 1e-8)
                assertEquals(inOffset, schedule.incoming.first().transitionStart, 1e-8)
                assertEquals(inOffset + inRampTime, transitionTimeAtSongTime(schedule.incoming, fraction * inSpan), 1e-8)
                assertEquals(outEndTime, transitionTimeAtSongTime(schedule.incoming, inSpan), 1e-8)

                // Reference decimals from C1 (Core27Check vectors).
                if (inBars == 3 && styleId == 15) assertEquals(1.838861, inOffset, 1e-5)
                if (inBars == 3 && styleId == 16) assertEquals(1.892574, inOffset, 1e-5)
                if (inBars == 4) assertEquals(0.0, inOffset, 1e-12)

                assertEquals(inStartRate, schedule.incoming.first().rate, 0.02)
                assertEquals(outEndRate, schedule.outgoing.last().rate, 1e-8)
                for (step in schedule.outgoing) {
                    if (step.transitionStart >= outRampTime - 1e-9) {
                        assertEquals(outEndRate, step.rate, 1e-8)
                    }
                }
                for (step in schedule.incoming) {
                    if (step.transitionStart >= inOffset + inRampTime - 1e-9) {
                        assertEquals(1.0, step.rate, 1e-8)
                    }
                }
                // previous stretchedSong - song = +1.0 is carried into the outgoing stretched end.
                val outOrigin = schedule.outgoing.first().songStart
                assertEquals(outOrigin + 1.0 + outEndTime, schedule.outgoing.last().stretchedEnd, 1e-8)
            }
        }
    }

    @Test
    fun unityFourToThreeRightAlignsIncomingWithoutStretchingRates() {
        fun checkUnity(style: StyleDef) {
            // 120 BPM -> 120 BPM: out 4 bars (8 s, 16 beats), in 3 bars (6 s, 12 beats), rel = 1.
            val outgoing = Candidate(0, 4, 0.0, 8.0, 1.0, firstBeat = 0, lastBeat = 16)
            val incoming = Candidate(0, 3, 0.0, 6.0, 1.0, firstBeat = 0, lastBeat = 12)
            val outDb = (0..4).map { it * 2.0 }
            val inDb = (0..3).map { it * 2.0 }
            val outRamps = ScheduleAdmission.resolveLaneRamps(style, true, 0.0, 8.0, 16L)
            val inRamps = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 6.0, 12L)
            val schedule = ScheduleAdmission.alignedBeatSchedule27(
                outgoing, incoming, outRamps, inRamps, outDb, inDb, relationshipIndex = 1
            )
            assertNotNull(schedule)
            schedule!!
            assertEquals(8.0, schedule.durationSeconds, 1e-9)
            assertEquals(0.0, schedule.outgoing.first().transitionStart, 1e-9)
            assertEquals(8.0, schedule.outgoing.last().transitionEnd, 1e-9)
            assertEquals(2.0, schedule.incoming.first().transitionStart, 1e-9)
            assertEquals(8.0, schedule.incoming.last().transitionEnd, 1e-9)
            assertEquals(0.0, schedule.incoming.first().songStart, 1e-9)
            assertEquals(6.0, schedule.incoming.last().songEnd, 1e-9)
            for (step in schedule.outgoing + schedule.incoming) {
                assertEquals(1.0, step.rate, 1e-9)
            }
        }

        // Deterministic synthetic style 16 shape (f = 0.5 window, 1->2 / 2->1 linear).
        val synthetic16 = styleWithTimeStretch(
            16,
            listOf(timeStretch(tsRate(1.0, 2.0, endTime = RelativeTime(0.5, 0.0)))),
            listOf(timeStretch(tsRate(2.0, 1.0, endTime = RelativeTime(0.5, 0.0))))
        )
        checkUnity(synthetic16)
        val catalog = shippedCatalog()
        if (catalog != null) checkUnity(catalog.byId(16)!!)
    }

    @Test
    fun unityRateEndpointsAndWindowToleranceAreAccepted() {
        val song = songView(8)
        val candidate = Candidate(0, 8, 0.0, 16.0)
        val unityStyle = linearRampStyle(id = 8, outEnd = 1.0, inStart = 1.0, inEnd = 1.0)
        val unity = ScheduleAdmission.scheduleRecipe(
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE,
            unityStyle, candidate, candidate, 1, song, song
        )
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, unity.outcome, "unity failed: " + unity.failure)
        assertTrue(unity.schedule!!.outgoing.all { abs(it.rate - 1.0) < 1e-9 })
        assertTrue(unity.schedule!!.incoming.all { abs(it.rate - 1.0) < 1e-9 })

        // Window alignment tolerance is 1e-6 (not old 1e-9): a 5e-8 normalized offset passes.
        fun withWindowOffset(delta: Double) = styleWithTimeStretch(
            8,
            listOf(timeStretch(tsRate(1.0, 2.0, endTime = RelativeTime(0.5, 0.0)))),
            listOf(timeStretch(tsRate(2.0, 1.0, endTime = RelativeTime(0.5 + delta, 0.0))))
        )
        val within = withWindowOffset(5e-8)
        val outRamps = ScheduleAdmission.resolveLaneRamps(within, true, 0.0, 16.0, 32L)
        val inRamps = ScheduleAdmission.resolveLaneRamps(within, false, 0.0, 16.0, 32L)
        assertNotNull(
            ScheduleAdmission.alignedBeatSchedule27(candidate, candidate, outRamps, inRamps, song.downbeatTimes, song.downbeatTimes)
        )
        val outside = withWindowOffset(1e-4)
        assertNull(
            ScheduleAdmission.alignedBeatSchedule27(
                candidate, candidate,
                ScheduleAdmission.resolveLaneRamps(outside, true, 0.0, 16.0, 32L),
                ScheduleAdmission.resolveLaneRamps(outside, false, 0.0, 16.0, 32L),
                song.downbeatTimes, song.downbeatTimes
            )
        )
    }

    @Test
    fun scheduleRecipeUsesSharedOutgoingBpmAndDelayBeatForBothLanes() {
        val catalog = shippedCatalog()
        assumeTrue(catalog != null, "app/src/main/assets/automix/TransitionStyles.json not found")
        // Style 15 has AUX_DELAY fx_delay_delay_time driven by dynamic_beat_length on its outgoing
        // lane; mirror that instruction onto the incoming lane to verify shared bpm/delayBeat there too.
        val base = catalog!!.byId(15)!!
        val style = base.copy(
            incoming = base.incoming + base.outgoing.filter { it.name == "AUX_DELAY" }
        )
        val outgoing = Candidate(0, 4, 0.0, 6.4, 1.0, firstBeat = 0, lastBeat = 16) // 150 BPM -> delayBeat 0.8
        val incoming = Candidate(0, 4, 0.0, 8.0, 1.0, firstBeat = 0, lastBeat = 16) // 120 BPM alone -> delayBeat 0.5
        val outView = ScheduleAdmission.SongView((0..4).map { it * 1.6 }, (0..4).map { (it * 4).toLong() })
        val inView = ScheduleAdmission.SongView((0..4).map { it * 2.0 }, (0..4).map { (it * 4).toLong() })

        val result = ScheduleAdmission.scheduleRecipe(
            StrategyFamily.BEAT_MATCHED_HIPHOP, style, outgoing, incoming, 1, outView, inView
        )
        assertEquals(ScheduleAdmission.Outcome.ADMITTED, result.outcome, "shared bpm admit: " + result.failure)
        val sharedOutDelay = result.outgoingRamps.single { it.parameterId == "fx_delay_delay_time" }
        val sharedInDelay = result.incomingRamps.single { it.parameterId == "fx_delay_delay_time" }
        assertEquals(0.8, sharedOutDelay.startValue, 1e-12)
        assertEquals(0.8, sharedInDelay.startValue, 1e-12)

        // Legacy 5-arg resolveLaneRamps still computes its own lane tempo (120 BPM -> 0.5 s).
        val ownLaneRamps = ScheduleAdmission.resolveLaneRamps(style, false, 0.0, 8.0, 16L)
        assertEquals(0.5, ownLaneRamps.single { it.parameterId == "fx_delay_delay_time" }.startValue, 1e-12)
    }
}
