package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.model.Beat
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.Phrase
import dev.amautomix.automix.model.Section
import dev.amautomix.automix.model.StableRange
import dev.amautomix.automix.model.TempoSegment
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.events.toFlexSequence
import dev.amautomix.automix.model.VocalActivityRegion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlannerTest {
    private val tolerance = 1e-9

    private fun makeSong(durationSeconds: Double = 120.0, bpm: Double = 120.0): TransitionInfo {
        val barSeconds = 60.0 / bpm * 4.0
        val barCount = (durationSeconds / barSeconds).toInt()
        // Eight-bar sections: the native incoming grids need a section boundary in the first
        // ten bars (last-section families) and one at or after bar 16 (Dance/Filtered).
        val downbeats = (0..barCount).map { index ->
            Downbeat(
                time = index * barSeconds,
                barIndex = index,
                sectionBoundary = index % 8 == 0
            )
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

    // CORE27 bitmask: default 3 enables both Style 9 (bit 0) and Style 17 (bit 1).
    private fun danceInput(tonalityTag: Int = 3): PlannerInput = PlannerInput(
        outgoing = makeSong(),
        incoming = makeSong(),
        outgoingGenres = setOf(17),
        incomingGenres = setOf(17),
        tonalityTag = tonalityTag
    )

    @Test
    fun danceFamilyProducesADanceStyle() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val winners = planner.evaluate(danceInput())
        val danceWinners = winners.filter { it.family == StrategyFamily.BEAT_MATCHED_DANCE }
        assertTrue(danceWinners.any { it.styleId == 17 || it.styleId == 19 })
        assertTrue(danceWinners.all { it.score > 0.0 })

        val plan = planner.plan(danceInput())
        assertNotNull(plan)
        assertTrue(plan!!.styleId in setOf(8, 9, 12, 17, 19))
    }

    @Test
    fun presentationBoundsRestrictOutgoingStart() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val plan = planner.plan(danceInput())!!
        // native minimumOutgoingStart = D - preferred = 120 - 45
        assertTrue(plan.outgoing.startSec >= 75.0 - tolerance)
        assertTrue(plan.outgoing.endSec <= 120.0 + tolerance)
        assertTrue(plan.incoming.endSec <= 120.0 + tolerance)
    }

    @Test
    fun tonalityBitmaskGatesStylesNineAndSeventeenIndependently() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val winners = planner.evaluate(danceInput(tonalityTag = 0))
        assertTrue(winners.none { it.styleId == 17 })
        assertTrue(winners.none { it.styleId == 9 })
        val onlyStyle9Bit = planner.evaluate(danceInput(tonalityTag = 1))
        assertTrue(onlyStyle9Bit.none { it.styleId == 17 })
        val onlyStyle17Bit = planner.evaluate(danceInput(tonalityTag = 2))
        assertTrue(onlyStyle17Bit.any { it.styleId == 17 })
        assertTrue(onlyStyle17Bit.none { it.styleId == 9 })
        assertTrue(winners.any { it.family == StrategyFamily.BEAT_MATCHED_DANCE && it.styleId == 19 })
        assertTrue(planner.plan(danceInput(tonalityTag = 0))!!.styleId != 17)
    }

    @Test
    fun emptyGenresProduceNoPlan() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val input = danceInput().copy(outgoingGenres = emptySet(), incomingGenres = emptySet())
        assertNull(planner.plan(input))
        assertTrue(planner.evaluate(input).isEmpty())
    }

    @Test
    fun hipHopFamilyUsesLastSectionGrid() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val input = PlannerInput(
            outgoing = makeSong(),
            incoming = makeSong(),
            outgoingGenres = setOf(15),
            incomingGenres = setOf(15),
            tonalityTag = 3
        )
        val winners = planner.evaluate(input)
        assertTrue(winners.any { it.family == StrategyFamily.BEAT_MATCHED_HIPHOP })
        val candidates = planner.generateCandidates(input.outgoing, StrategyFamily.BEAT_MATCHED_HIPHOP, 4)
        assertTrue(candidates.isNotEmpty())
        // last section boundary is bar 56 of 60 (eight-bar sections)
        assertEquals(56, planner.anchorIndex(input.outgoing.downbeatList, input.outgoing, StrategyFamily.BEAT_MATCHED_HIPHOP))
        // outgoingCandidatesLastSection: penultimate section boundary (bar 48) anchor,
        // minimumOutgoingStart = 120 - 45 = 75 s, lookback = maxFamilyBars = 4 bars.
        assertEquals(4, candidates.size)
        assertEquals(44, candidates.first().firstIndex)
        assertEquals(48, candidates.first().lastIndex)
        assertTrue(candidates.all { it.endSec >= 75.0 - tolerance && (it.lastIndex - 48) % 4 == 0 })
    }

    @Test
    fun popFamilyWinsWhenBothSongsArePop() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val input = PlannerInput(
            outgoing = makeSong(),
            incoming = makeSong(),
            outgoingGenres = setOf(14),
            incomingGenres = setOf(14),
            tonalityTag = 1
        )
        val families = planner.evaluate(input).map { it.family }.toSet()
        assertTrue(families.contains(StrategyFamily.BEAT_MATCHED_POP))
        assertFalse(families.contains(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE))
    }

    @Test
    fun injectedGatesCanRejectEverything() {
        val rejectingTempo = AutoMixPlanner(
            catalog = StyleCatalog.EMPTY,
            tempoCompatibility = TempoCompatibility { _, _, _, _ -> false }
        )
        assertNull(rejectingTempo.plan(danceInput()))

        val rejectingStability = AutoMixPlanner(
            catalog = StyleCatalog.EMPTY,
            stability = StabilityFilter { _, _, _ -> false }
        )
        assertNull(rejectingStability.plan(danceInput()))
    }

    @Test
    fun injectedLoudnessChangesStyleSeventeenScore() {
        val provider = object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo,
                startSec: Double,
                endSec: Double,
                leadingVocals: Boolean
            ): Double = 0.5
        }
        val planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = provider)
        // CORE27 computes trailing loudness ratio without a vocal-map requirement.
        val winner = planner.evaluate(
            danceInput().copy(followVocals = listOf(VocalActivityRegion(0.0, 1.0, 3)))
        ).first { it.styleId == 17 }
        val expected = 75.0 * 0.5 + 0.001 * winner.endpointDifference
        assertEquals(expected, winner.score, tolerance)
    }

    @Test
    fun selectionIsDeterministic() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val first = planner.plan(danceInput())!!
        val second = planner.plan(danceInput())!!
        assertEquals(first.styleId, second.styleId)
        assertEquals(first.score, second.score, tolerance)
        assertEquals(first.outgoing, second.outgoing)
        assertEquals(first.incoming, second.incoming)
        assertEquals(first.relationship, second.relationship, tolerance)
    }

    @Test
    fun noDownbeatsMeansNoPlan() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val emptySong = TransitionInfo(expectedStereoDuration = 100.0, averageTempo = 120.0)
        val input = PlannerInput(
            outgoing = emptySong,
            incoming = emptySong,
            outgoingGenres = setOf(17),
            incomingGenres = setOf(17),
            tonalityTag = 1
        )
        assertNull(planner.plan(input))
    }

    @Test
    fun nativeCandidateGridsFollowTheCReference() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val song = makeSong() // 120 s at 120 bpm: 60 bars of 2 s, sections every 8 bars

        // am_apple_outgoing_end_downbeats: same four-bar phase as the first phrase, at or after
        // minimumOutgoingStart = D - preferred = 75 s; windows start 16 bars before the end.
        val outgoing = planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_DANCE, 16)
        assertTrue(outgoing.isNotEmpty())
        assertTrue(outgoing.all { it.endSec >= 75.0 - tolerance })
        assertTrue(outgoing.all { it.lastIndex % 4 == 0 })
        assertTrue(outgoing.all { it.lastIndex - it.firstIndex == 16 })

        // am_apple_incoming_end_downbeats: section boundaries <= maximumIncomingEnd 45 s; the very
        // first section (bar 0) is dropped because it sits before bar 16, the later ones stay.
        val incoming = planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_DANCE, 16, incoming = true)
        assertEquals(listOf(8, 16), incoming.map { it.lastIndex })
        assertEquals(0, incoming.first().firstIndex)
        assertEquals(16, incoming.last().lastIndex - incoming.last().firstIndex)

        // last-section families: phase of the penultimate section boundary (bar 48), from
        // minimumOutgoingStart = 75 s, with lookback = 4 bars; incoming section bar 8 -> start bar 4.
        val hipHopOutgoing = planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_HIPHOP, 4)
        assertTrue(hipHopOutgoing.isNotEmpty())
        assertTrue(hipHopOutgoing.all { (it.lastIndex - 48) % 4 == 0 && it.endSec >= 75.0 - tolerance })
        val popIncoming = planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_POP, 4, incoming = true)
        assertEquals(listOf(8), popIncoming.map { it.lastIndex })
        assertEquals(4, popIncoming.first().firstIndex)
    }

    @Test
    fun missingSectionStructureYieldsNoIncomingCandidates() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val sections = makeSong().downbeatList.map { it.copy(sectionBoundary = false) }
        val song = makeSong().copy(downbeats = sections)
        assertTrue(planner.nativeCandidates(song, StrategyFamily.BEAT_MATCHED_DANCE, true, 120.0).isEmpty())
        // Target has no fallback grid: an empty native grid skips the family.
        assertTrue(planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_DANCE, 16, incoming = true).isEmpty())
    }

    @Test
    fun missingStabilityMapYieldsNoCandidates() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val song = makeSong().copy(beatStabilityMap = emptyList())
        assertTrue(planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_DANCE, 16).isEmpty())
        // Last-section grids do not consult stable ranges.
        assertTrue(planner.generateCandidates(song, StrategyFamily.BEAT_MATCHED_HIPHOP, 4).isNotEmpty())
    }

    @Test
    fun prepareTrimsOutgoingToTheRecipeAndIncomingToTheRelationshipSpan() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val song = makeSong()
        val downbeats = song.downbeatList
        val outgoing = Candidate(24, 40, downbeats[24].time, downbeats[40].time) // 16 bars
        val trimmed = planner.trimOutgoing(outgoing, recipeBars = 8, info = song)!!
        assertEquals(32, trimmed.firstIndex)
        assertEquals(40, trimmed.lastIndex)

        val incoming = Candidate(0, 16, downbeats[0].time, downbeats[16].time)
        // relationship 1 (same): the incoming keeps the outgoing's bar span
        val same = planner.trimIncoming(trimmed, incoming, 1, song)!!
        assertEquals(8, same.firstIndex)
        assertEquals(16, same.lastIndex)
        // relationship index 0 (half): requested span doubles, clamped by the 16-bar window
        val half = planner.trimIncoming(trimmed, incoming, 0, song)!!
        assertEquals(0, half.firstIndex)
        // relationship index 2 (double): requested span halves -> the last 4 bars only
        val doubled = planner.trimIncoming(trimmed, incoming, 2, song)!!
        assertEquals(12, doubled.firstIndex)
        assertEquals(16, doubled.lastIndex)
    }

    @Test
    fun styleShiftsAndStyleTwelveSpanMoveFullEventOrdinals() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val song = makeSong()
        val downbeats = song.downbeatList
        // Each bar has 4 full events (1 non-short + 3 scale-0 beats). +4 ordinals = +1 bar;
        // +2 ordinals = half-bar shift landing on a scale-0 event (allowed by shiftBeats).
        val candidate = Candidate(20, 24, downbeats[20].time, downbeats[24].time)
        val shifted = planner.shiftBeats(candidate, 4, song)!!
        assertEquals(21, shifted.firstIndex)
        assertEquals(25, shifted.lastIndex)
        assertEquals(candidate.startSec + 2.0, shifted.startSec, tolerance)

        val halfBar = planner.shiftBeats(candidate, 2, song)!!
        assertEquals(20, halfBar.firstIndex) // nearest/floor downbeat index stays safe
        assertEquals(20, halfBar.firstNonShort)
        assertEquals(24, halfBar.lastNonShort)
        assertEquals(candidate.startSec + 1.0, halfBar.startSec, tolerance)
        assertEquals(halfBar.startSec, song.toFlexSequence().events[halfBar.firstBeat].time, tolerance)

        // Out-of-range or inverted shifts return null.
        assertNull(planner.shiftBeats(candidate, -1000, song))
        assertNull(planner.shiftBeats(candidate, 1000, song))

        // TahoeDuration.styleTwelveIncoming: +32/+16/+8 full event ordinals from prepared incoming.
        val incoming = Candidate(0, 16, downbeats[0].time, downbeats[16].time)
        val twelve = planner.styleTwelveIncomingEvents(incoming, 1, song)!!
        assertEquals(4, twelve.firstIndex)
        assertEquals(20, twelve.lastIndex)
        assertEquals(8.0, twelve.startSec, tolerance)
        assertEquals(40.0, twelve.endSec, tolerance)
        assertEquals(16, twelve.lastIndex - twelve.firstIndex)

        // Near the end of the track the +16-ordinal shift must not fall back to a shorter span.
        val shortIn = Candidate(56, 60, downbeats[56].time, downbeats[60].time)
        assertNull(planner.styleTwelveIncomingEvents(shortIn, 1, song))
    }

    @Test
    fun outgoingLoudnessGateCanRejectCandidates() {
        val rejecting = object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo, startSec: Double, endSec: Double, leadingVocals: Boolean
            ): Double? = null

            override fun outgoingLoudnessPasses(
                info: TransitionInfo, startSec: Double, endSec: Double
            ): Boolean = false
        }
        val planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = rejecting)
        assertTrue(planner.evaluate(danceInput()).isEmpty())
        assertNull(planner.plan(danceInput()))

        // only windows starting at or after 80 s pass: the survivors all start there
        val seeing = object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo, startSec: Double, endSec: Double, leadingVocals: Boolean
            ): Double? = null

            override fun outgoingLoudnessPasses(
                info: TransitionInfo, startSec: Double, endSec: Double
            ): Boolean = startSec >= 80.0 - 1e-9
        }
        val gated = AutoMixPlanner(StyleCatalog.EMPTY, loudness = seeing).evaluate(danceInput())
        assertTrue(gated.isNotEmpty())
        assertTrue(gated.all { it.outgoing.startSec >= 80.0 - 1e-9 })
    }

    @Test
    fun scaledIncomingSnapsTheStartToTheRelationshipBoundary() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val song = makeSong()
        val downbeats = song.downbeatList
        val incoming = Candidate(8, 24, downbeats[8].time, downbeats[24].time) // 16 bars, 16..48 s
        // same tempo: the scaled candidate is the prepared one
        assertEquals(incoming, planner.scaledIncoming(incoming, 1, song))
        // half: start bar = endBar - min(2 * bars, endBar) -> bar 0 here
        val half = planner.scaledIncoming(incoming, 0, song)!!
        assertEquals(0, half.firstIndex)
        assertEquals(24, half.lastIndex)
        assertEquals(downbeats[0].time, half.startSec, tolerance)
        // double: start beat = endBeat - span / 2 -> beat at 32 s -> bar 16
        val doubled = planner.scaledIncoming(incoming, 2, song)!!
        assertEquals(16, doubled.firstIndex)
        assertEquals(24, doubled.lastIndex)
        assertEquals(downbeats[16].time, doubled.startSec, tolerance)
    }

    @Test
    fun stabilityMapKeepsStableWindowsAndDropsUnstableOnes() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY)
        val stable = makeSong().copy(beatStabilityMap = listOf(StableRange(0.0, 120.0)))
        val kept = planner.generateCandidates(stable, StrategyFamily.BEAT_MATCHED_DANCE, 16)
        assertTrue(kept.isNotEmpty())
        assertEquals(planner.generateCandidates(makeSong(), StrategyFamily.BEAT_MATCHED_DANCE, 16), kept)

        // A hole in the beat-event grid (not merely a missing beat at a bar, whose bar event
        // remains in the target full event stream) breaks the 0.031 s interval tolerance inside
        // every outgoing window, so the native grid drops all of them.
        val holes = setOf(60.5, 70.5, 80.5, 90.5, 100.5, 110.5)
        val holey = stable.copy(beats = stable.beats.filter { beat -> holes.none { kotlin.math.abs(beat.time - it) < 1e-9 } })
        assertTrue(planner.nativeCandidates(holey, StrategyFamily.BEAT_MATCHED_DANCE, false, 120.0).isEmpty())

        // a stability map that does not cover the candidate end bars drops them as well
        val narrow = makeSong().copy(beatStabilityMap = listOf(StableRange(0.0, 10.0)))
        assertTrue(planner.nativeCandidates(narrow, StrategyFamily.BEAT_MATCHED_DANCE, false, 120.0).isEmpty())
    }

    @Test
    fun styleNineVocalCrossingAndVocalMapResolutionGateBothCores() {
        val core26 = AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26)
        val core27 = AutoMixPlanner(StyleCatalog.EMPTY)
        // Resolved (default known=true) empty vocal lists: no crossing -> style 9 allowed on both cores.
        assertTrue(core26.evaluate(danceInput()).any { it.styleId == 9 })
        assertTrue(core27.evaluate(danceInput()).any { it.styleId == 9 })
        // Significant vocals on both sides across every beat -> crossing -> style 9 zeroed on BOTH cores.
        val regions = listOf(VocalActivityRegion(0.0, 120.0, 3))
        val clash = danceInput().copy(leadVocals = regions, followVocals = regions)
        assertTrue(core26.evaluate(clash).none { it.styleId == 9 })
        assertTrue(core27.evaluate(clash).none { it.styleId == 9 })
        // Unresolved (null) vocal map disqualifies style 9 on BOTH cores; resolved empty list does not.
        val unresolved26 = danceInput().copy(leadVocalMapKnown = false)
        val unresolved27 = danceInput().copy(followVocalMapKnown = false)
        assertTrue(core26.evaluate(unresolved26).none { it.styleId == 9 })
        assertTrue(core27.evaluate(unresolved27).none { it.styleId == 9 })
    }

    @Test
    fun core26StyleNineUsesMelodicnessEligibilityWhenTonalityIsUnavailable() {
        val planner = AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26)
        val incompatible = danceInput(tonalityTag = 0)
        assertTrue(planner.evaluate(incompatible).none { it.styleId == 9 })
        // melodicness outside the inclusive [0.25, 1.0] band makes eligibleWith true.
        assertTrue(planner.evaluate(incompatible.copy(leadMelodicness = 1.5)).any { it.styleId == 9 })
        assertTrue(planner.evaluate(incompatible.copy(followMelodicness = 0.2)).any { it.styleId == 9 })
        // inside the band does not rescue an incompatible key
        assertTrue(planner.evaluate(incompatible.copy(leadMelodicness = 0.5, followMelodicness = 0.5)).none { it.styleId == 9 })
    }

    @Test
    fun leadingVocalsAreEvaluatedAtTheIncomingCandidateStart() {
        val seen = ArrayList<Pair<Double, Boolean>>()
        val recorder = object : LoudnessProvider {
            override fun trailingLoudnessRatio(
                incoming: TransitionInfo,
                startSec: Double,
                endSec: Double,
                leadingVocals: Boolean
            ): Double? {
                seen.add(startSec to leadingVocals)
                return 1.0
            }
        }
        val planner = AutoMixPlanner(StyleCatalog.EMPTY, loudness = recorder)
        // one significant vocal interval only at the song start: candidates starting within the
        // first four beats cannot have a leading vocal, later ones do
        val input = danceInput().copy(followVocals = listOf(VocalActivityRegion(0.0, 1.0, 3)))
        assertTrue(planner.evaluate(input).isNotEmpty())
        assertTrue(seen.any { it.first > 5.0 && it.second })
        assertTrue(seen.any { it.first < 1e-9 })
        assertTrue(seen.filter { it.first < 1e-9 }.all { !it.second })

        // target: no vocal map means no leading vocal; the pair-level flag is not a fallback
        seen.clear()
        AutoMixPlanner(StyleCatalog.EMPTY, loudness = recorder)
            .evaluate(danceInput().copy(leadingVocals = true))
        assertTrue(seen.isEmpty() || seen.none { it.second })
    }

    // ---- planner cores: CORE26 = macOS 25G83, CORE27 = macOS 26B131 (default) ----

    private fun pairInput(genre: Int): PlannerInput = PlannerInput(
        outgoing = makeSong(),
        incoming = makeSong(),
        outgoingGenres = setOf(genre),
        incomingGenres = setOf(genre),
        tonalityTag = 1
    )

    /** Only the expanded (0.287) gate passes, which is exactly style 12's rule. */
    private val expandedOnlyTempo = TempoCompatibility { _, _, multiplier, mode ->
        mode == TempoGateMode.EXPANDED && multiplier == 1.0
    }

    @Test
    fun core26PlansOnlyFilteredCrossFadeStyles() {
        val planner26 = AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26)
        val dance = planner26.evaluate(danceInput())
        assertTrue(dance.isNotEmpty())
        assertTrue(dance.all { it.family == StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE })
        assertTrue(dance.all { it.styleId in setOf(8, 9, 12) })
        // CORE26 never returns styles 15-20 (HipHop/Pop/Dance families are 27-only).
        assertTrue(dance.none { it.styleId in 15..20 })
        // on a 120/120 pair the filtered family returns styles 8 and 9
        assertTrue(dance.any { it.styleId == 8 })
        assertTrue(dance.any { it.styleId == 9 })

        val plan = planner26.plan(danceInput())
        assertNotNull(plan)
        assertTrue(plan!!.styleId in setOf(8, 9, 12))

        // a Dance-family request is not run by the 25G83 core
        assertTrue(
            planner26.evaluate(
                danceInput(),
                families = listOf(StrategyFamily.BEAT_MATCHED_DANCE)
            ).isEmpty()
        )
        // 25G83 recipe ranking is genre-independent: both-Pop pairs still enter the
        // filtered 8/9/12 recipes (26B131 would route them to its Pop family).
        val pop = planner26.evaluate(pairInput(14))
        assertTrue(pop.isNotEmpty())
        assertTrue(pop.all { it.styleId in setOf(8, 9, 12) })
        // HipHop genres still enter the filtered family and stay within 8/9/12
        val hipHop = planner26.evaluate(pairInput(15))
        assertTrue(hipHop.isNotEmpty())
        assertTrue(hipHop.all { it.styleId in setOf(8, 9, 12) })
        assertTrue(hipHop.none { it.styleId in 15..20 })
    }

    @Test
    fun core26StyleTwelveUsesThe25G83RecipeAndScore() {
        val planner26 = AutoMixPlanner(
            StyleCatalog.EMPTY,
            tempoCompatibility = expandedOnlyTempo,
            core = PlannerCore.CORE26
        )
        val winners = planner26.evaluate(danceInput())
        // tight gate rejects 8/9, and style 12 has tightScaled > 251 + expandedScaled <= 251 on followBpm.
        assertEquals(listOf(12), winners.map { it.styleId })
        val winner = winners.single()
        assertEquals(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, winner.family)
        assertEquals(16, winner.recipeBars) // 25G83 style 12 recipe = 16 bars
        // prepared incoming [0,16] (0..32s) shifted by 16 full event ordinals (+4 bars) -> [4,20] (8..40s).
        // base 10 * matched_bars(16) > 7 + 0.001 * (120 - 40)
        assertEquals(10.08, winner.score, tolerance)
        assertEquals(80.0, winner.endpointDifference, tolerance)
        assertEquals(8.0, winner.incoming.startSec, tolerance)
        assertEquals(40.0, winner.incoming.endSec, tolerance)
    }

    @Test
    fun core27UsesAllFourFamiliesAnd26B131Scores() {
        val planner27 = AutoMixPlanner(StyleCatalog.EMPTY)
        // genre 17 reaches both Dance and Filtered families
        val dance = planner27.evaluate(danceInput())
        val danceFamilies = dance.map { it.family }.toSet()
        assertTrue(danceFamilies.contains(StrategyFamily.BEAT_MATCHED_DANCE))
        assertTrue(danceFamilies.contains(StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE))
        assertTrue(dance.any { it.styleId == 17 })
        assertTrue(dance.any { it.styleId == 19 })
        assertTrue(dance.any { it.styleId in setOf(8, 9, 12) })

        // HipHop family (15, 18) and Pop family (16, 20) are 26B131-only surfaces
        val hipHop = planner27.evaluate(pairInput(15)).map { it.styleId }
        assertTrue(hipHop.containsAll(listOf(15, 18)))
        val pop = planner27.evaluate(pairInput(14)).map { it.styleId }
        assertTrue(pop.containsAll(listOf(16, 20)))
    }

    @Test
    fun core27ScoresDancePairWith26B131Table() {
        val byStyle = AutoMixPlanner(StyleCatalog.EMPTY).evaluate(danceInput()).associateBy { it.styleId }
        // no loudness provider / vocal map: loudness ratio 1, leading vocals false.
        // beta34 scheduleRecipe equality: style 17 (recipe 16) rejects the 8-bar incoming, so
        // it uses [0,16] (end 32 s, endpoint 88); style 19 and styles 8/9 have 8-bar recipes and
        // keep [0,8] (endpoint 104).
        assertEquals(75.088, byStyle.getValue(17).score, tolerance) // 75 * 1 + 0.001 * 88
        assertEquals(17.104, byStyle.getValue(19).score, tolerance) // 17 * 1 + 0.001 * 104
        assertEquals(20.104, byStyle.getValue(8).score, tolerance)  // 20 * 1 * 1 + 0.001 * 104
        assertEquals(50.104, byStyle.getValue(9).score, tolerance)  // 50 * 1 * 1 + 0.001 * 104
        assertTrue(byStyle.values.all { it.endpointDifference == if (it.styleId == 17) 88.0 else 104.0 })
        // style 12 needs the tight-incompatible / expanded-compatible tempo gate
        assertEquals(4, byStyle.size)
    }

    @Test
    fun core27StyleNineAndTwelveScoresDifferFromCore26() {
        val planner26 = AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26)
        val planner27 = AutoMixPlanner(StyleCatalog.EMPTY)

        val nine26 = planner26.evaluate(danceInput()).first { it.styleId == 9 }
        val nine27 = planner27.evaluate(danceInput()).first { it.styleId == 9 }
        // 25G83 style 9: base 15 (matched_bars > 7, no crossing/vocals, loudness 1) + 0.104
        assertEquals(15.104, nine26.score, tolerance)
        // 26B131 style 9: base 50 * 1 * 1 + 0.104; matched bars/crossing are not score factors
        assertEquals(50.104, nine27.score, tolerance)
        assertEquals(35.0, nine27.score - nine26.score, tolerance)

        // style 12 under the expanded-only tempo gate
        val twelve26 = AutoMixPlanner(
            StyleCatalog.EMPTY,
            tempoCompatibility = expandedOnlyTempo,
            core = PlannerCore.CORE26
        ).evaluate(danceInput()).single()
        val twelve27 = AutoMixPlanner(
            StyleCatalog.EMPTY,
            tempoCompatibility = expandedOnlyTempo
        ).evaluate(danceInput()).single()
        assertEquals(12, twelve26.styleId)
        assertEquals(12, twelve27.styleId)
        // 25G83 style 12 shifts the prepared [0..8] base by 16 events to [4..12] (end 24 s):
        // base 10 * matched_bars(8) > 7 + 0.096
        assertEquals(10.08, twelve26.score, tolerance)
        // 26B131 style 12 also shifts prepared incoming by 16 full events: end 40 s, +0.08
        assertEquals(20.08, twelve27.score, tolerance)
        assertEquals(10.0, twelve27.score - twelve26.score, tolerance)
    }

    @Test
    fun diagnosticsReportThePlannerCore() {
        val log26 = ArrayList<String>()
        AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26).evaluate(danceInput(), log26)
        assertTrue(log26.isNotEmpty())
        assertTrue(log26.any { it.contains("core=CORE26") })
        assertTrue(log26.none { it.contains("core=CORE27") })

        val log27 = ArrayList<String>()
        AutoMixPlanner(StyleCatalog.EMPTY).evaluate(danceInput(), log27)
        assertTrue(log27.isNotEmpty())
        assertTrue(log27.any { it.contains("core=CORE27") })
        // the bridge keys the ungated fallback off the family summary prefix
        assertTrue(log27.any { it.startsWith("families=") })
    }

    @Test
    fun core26PlansWithoutGenresWhileCore27NeedsThem() {
        val noGenres = PlannerInput(
            outgoing = makeSong(),
            incoming = makeSong(),
            outgoingGenres = emptySet(),
            incomingGenres = emptySet(),
            tonalityTag = 1
        )
        val core26 = AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26)
        val planned = core26.evaluate(noGenres)
        assertTrue(planned.isNotEmpty())
        assertTrue(planned.all { it.styleId in setOf(8, 9, 12) })
        assertNotNull(core26.plan(noGenres))

        val core27 = AutoMixPlanner(StyleCatalog.EMPTY)
        assertTrue(core27.evaluate(noGenres).isEmpty())
    }

    @Test
    fun minimumOutgoingStartIsEnforcedForBothCores() {
        val song = makeSong()
        val input = PlannerInput(
            outgoing = song,
            incoming = song,
            outgoingGenres = setOf(17),
            incomingGenres = setOf(17),
            tonalityTag = 1,
            minOutgoingStart = 119.0
        )
        // makeSong has a 120 s outgoing end; no candidate may start at/after 119 s while
        // still ending at 120 s with a valid incoming window.
        assertTrue(AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE26).evaluate(input).isEmpty())
        assertTrue(AutoMixPlanner(StyleCatalog.EMPTY, core = PlannerCore.CORE27).evaluate(input).isEmpty())
    }

}
