package dev.amautomix.automix.planner

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.events.FlexDownbeat
import dev.amautomix.automix.events.FlexEvent
import dev.amautomix.automix.events.firstPhraseDownbeat
import dev.amautomix.automix.events.toFlexSequence
import dev.amautomix.automix.model.Downbeat
import dev.amautomix.automix.model.FlexMarker
import dev.amautomix.automix.model.LoudnessModel
import dev.amautomix.automix.model.LoudnessSample
import dev.amautomix.automix.model.TempoMap
import dev.amautomix.automix.model.TransitionInfo
import dev.amautomix.automix.model.VocalActivityRegion
import dev.amautomix.automix.native.NativeBeatPoint
import dev.amautomix.automix.native.NativeDownbeat
import dev.amautomix.automix.native.NativeStableBeatRange
import dev.amautomix.automix.native.buildCandidateRanges
import dev.amautomix.automix.native.incomingEndDownbeats
import dev.amautomix.automix.native.outgoingEndDownbeats
import dev.amautomix.automix.native.scaledIncomingBoundary

/**
 * Exact port of TahoeFlexEvent.withImpliedTrailingDownbeat27 (TahoeFlexEvent.java:62-105):
 * promotes the existing beat at lastDownbeat + beatsPerBar when trailingBeats exceeds
 * beatsPerBar - 1, or appends an implied scale-1 bar when trailingBeats == beatsPerBar - 1
 * and impliedTime <= songDuration.
 */
fun withImpliedTrailingDownbeat27(
    events: List<FlexMarker>,
    songDuration: Double,
): List<FlexMarker> {
    if (events.size < 2 || !songDuration.isFinite() || songDuration <= 0.0) return events
    var lastDownbeat = -1
    var prevDownbeat = -1
    for (i in events.indices.reversed()) {
        if (events[i].scale >= 1) {
            if (lastDownbeat < 0) lastDownbeat = i
            else { prevDownbeat = i; break }
        }
    }
    if (lastDownbeat < 0 || prevDownbeat < 0) return events
    val beatsPerBar = lastDownbeat - prevDownbeat
    val trailingBeats = (events.size - 1) - lastDownbeat
    if (beatsPerBar <= 1 || trailingBeats < beatsPerBar - 1) return events
    if (trailingBeats > beatsPerBar - 1) {
        val target = lastDownbeat + beatsPerBar
        if (target < events.size && events[target].time <= songDuration) {
            val existing = events[target]
            if (existing.scale == 0) {
                val promoted = events.toMutableList()
                promoted[target] = existing.copy(scale = 1)
                return promoted
            }
        }
        return events
    }
    val meanBeat = (events[lastDownbeat].time - events[prevDownbeat].time) / beatsPerBar.toDouble()
    if (!meanBeat.isFinite() || meanBeat <= 0.0) return events
    val impliedTime = events.last().time + meanBeat
    if (!(impliedTime <= songDuration)) return events
    val extended = ArrayList<FlexMarker>(events.size + 1)
    extended.addAll(events)
    extended.add(FlexMarker(impliedTime, 1, 0.0))
    return extended
}

/**
 * Everything the planner needs for one outgoing/incoming pair.
 *
 * CORE27 interprets [tonalityTag] as TahoePlanner27's two-bit mask (bit0 = Style 9 compatible,
 * bit1 = Style 17 identical; see [tonalityTag27]). CORE26 keeps its legacy eligibility tag.
 * [outgoingGenreTree]/[incomingGenreTree] are optional resolved mode-2 genre trees; when either
 * is supplied on CORE27 the family gate uses [GenreRule.allowsStrategy], otherwise the legacy
 * flat [StrategyFamily.matches] gate stands in until Bridge Wave 2 supplies trees.
 */
data class PlannerInput(
    val outgoing: TransitionInfo,
    val incoming: TransitionInfo,
    val outgoingGenres: Set<Int> = emptySet(),
    val incomingGenres: Set<Int> = emptySet(),
    val tonalityTag: Int = 0,
    val leadMelodicness: Double? = null,
    val followMelodicness: Double? = null,
    val leadMusicKnown: Boolean = true,
    val followMusicKnown: Boolean = true,
    val leadVocalMapKnown: Boolean = true,
    val followVocalMapKnown: Boolean = true,
    val leadingVocals: Boolean = false,
    val trailingLoudnessRatio: Double? = null,
    val outgoingPlanningSeconds: Double? = null,
    val incomingPlanningSeconds: Double? = null,
    val leadVocals: List<VocalActivityRegion> = emptyList(),
    val followVocals: List<VocalActivityRegion> = emptyList(),
    val minOutgoingStart: Double = 0.0,
    val outgoingGenreTree: GenreTree? = null,
    val incomingGenreTree: GenreTree? = null,
    /**
     * Optional vocal-map interval count for leadingVocals (upstream vocalCount). When null,
     * count defaults to followVocals.size. Tests/fixtures separating classification regions
     * from the vocalMap may pass 0 to model an absent vocalMap with non-empty overlap lists.
     */
    val vocalActivityCount: Int? = null,
)

/** Outcome of [AutoMixPlanner.planWithFallback]: the beat-matched winner or the A1 fallback. */
data class AutoMixPlanResult(
    val transition: PlannedTransition? = null,
    val fallback: FallbackPlan? = null
)

/**
 * Pure JVM beat-matched planner aligned with TahoePlanner27 (CORE27 / 26B131) and
 * TransitionDiagnostics.rankPreparedBeatRecipes (CORE26 / 25G83).
 */
class AutoMixPlanner(
    private val catalog: StyleCatalog,
    private val tempoCompatibility: TempoCompatibility = NaturalLogTempoCompatibility(),
    private val tonality: TonalityGate = TonalityGate.REQUIRE_POSITIVE,
    private val loudness: LoudnessProvider = LoudnessProvider.NONE,
    private val stability: StabilityFilter = StabilityFilter.ALLOW_ALL,
    private val config: PlannerConfig = PlannerConfig(),
    val core: PlannerCore = PlannerCore.CORE27
) {
    private val scorer = Scorer(tonality, core = core)

    /** Per-track planner event/downbeat/stable view (extended for CORE27 implied trailing bar). */
    private class TrackView(
        val info: TransitionInfo,
        val events: List<FlexEvent>,
        val downbeats: List<FlexDownbeat>,
        val stableNonShort: List<Pair<Int, Int>>?,
    )

    fun plan(
        input: PlannerInput,
        diagnostics: MutableList<String>? = null,
        families: Collection<StrategyFamily> = StrategyFamily.values().toList(),
        ignoreGenreGate: Boolean = false,
    ): PlannedTransition? {
        val winners = evaluate(input, diagnostics, families, ignoreGenreGate)
        if (winners.isEmpty()) return null
        if (core == PlannerCore.CORE26) {
            var best: PlannedTransition? = null
            for (winner in winners) {
                if (best == null || winner.score > best.score) best = winner
            }
            return best
        }
        val outgoingSeconds = planningDuration(input.outgoing, input.outgoingPlanningSeconds)
        val incomingSeconds = planningDuration(input.incoming, input.incomingPlanningSeconds)
        val seed = Selector.pairSelectorSeed(seedSeconds(outgoingSeconds), seedSeconds(incomingSeconds))
        return Selector.select(seed, winners)
    }

    fun fallbackPlan(
        input: PlannerInput,
        leadSeconds: Double? = null,
        followSeconds: Double? = null,
        outgoingLoudness: List<LoudnessSample> = emptyList(),
        incomingLoudness: List<LoudnessSample> = emptyList(),
        deadAirLeadSeconds: Double? = null,
        deadAirFollowSeconds: Double? = null
    ): FallbackPlan? {
        val lead = leadSeconds ?: input.outgoingPlanningSeconds ?: input.outgoing.planningDurationSeconds
        val follow = followSeconds ?: input.incomingPlanningSeconds ?: input.incoming.planningDurationSeconds
        if (!lead.isFinite() || lead <= 0.0 || !follow.isFinite() || follow <= 0.0) return null
        val regions = FallbackStyle.fallbackRegions(lead, follow) ?: return null
        val crossfade = FallbackStyle.fallbackGainRamps(lead, follow) ?: return null
        val deadLead = deadAirLeadSeconds ?: lead
        val deadFollow = deadAirFollowSeconds ?: follow
        val deadAir = if (outgoingLoudness.isNotEmpty() &&
            deadLead.isFinite() && deadLead > 0.0 && deadFollow.isFinite() && deadFollow > 0.0
        ) {
            FallbackStyle.deadAirRegions(outgoingLoudness, deadLead, incomingLoudness, deadFollow)
        } else {
            null
        }
        val gapless = deadAir?.let { FallbackStyle.gaplessGainRamps(it) }
        return FallbackPlan(
            outgoingSeconds = lead,
            incomingSeconds = follow,
            regions = regions,
            crossfadeGains = crossfade,
            deadAir = deadAir,
            gaplessGains = gapless
        )
    }

    fun planWithFallback(
        input: PlannerInput,
        leadSeconds: Double? = null,
        followSeconds: Double? = null,
        outgoingLoudness: List<LoudnessSample> = emptyList(),
        incomingLoudness: List<LoudnessSample> = emptyList()
    ): AutoMixPlanResult {
        plan(input)?.let { return AutoMixPlanResult(transition = it) }
        return AutoMixPlanResult(
            fallback = fallbackPlan(input, leadSeconds, followSeconds, outgoingLoudness, incomingLoudness)
        )
    }

    fun evaluate(
        input: PlannerInput,
        diagnostics: MutableList<String>? = null,
        families: Collection<StrategyFamily> = StrategyFamily.values().toList(),
        ignoreGenreGate: Boolean = false,
    ): List<PlannedTransition> {
        val rawLeadPlanning = input.outgoingPlanningSeconds ?: input.outgoing.planningDurationSeconds
        val rawFollowPlanning = input.incomingPlanningSeconds ?: input.incoming.planningDurationSeconds
        val outgoingDuration = planningDuration(input.outgoing, input.outgoingPlanningSeconds)
        val incomingDuration = planningDuration(input.incoming, input.incomingPlanningSeconds)
        val outgoingView = buildTrackView(input.outgoing, extendImplied = core == PlannerCore.CORE27, songDuration = rawLeadPlanning)
        val incomingView = buildTrackView(input.incoming, extendImplied = core == PlannerCore.CORE27, songDuration = rawFollowPlanning)
        val outgoingSong = scheduleSongView(outgoingView)
        val incomingSong = scheduleSongView(incomingView)

        val winners = ArrayList<PlannedTransition>()
        val matchedFamilies = ArrayList<String>()
        val activeFamilies = families.filter { it in core.families }
        for (family in activeFamilies) {
            if (core == PlannerCore.CORE27 && !ignoreGenreGate) {
                val genreOk = if (input.outgoingGenreTree != null || input.incomingGenreTree != null) {
                    GenreRule.allowsStrategy(family, input.outgoingGenreTree, input.incomingGenreTree)
                } else {
                    StrategyFamily.matches(family, input.outgoingGenres, input.incomingGenres)
                }
                if (!genreOk) continue
            }
            matchedFamilies += if (core == PlannerCore.CORE27 && ignoreGenreGate) family.key + "(ungated)" else family.key

            val outgoingCandidates = nativeCandidates(outgoingView, family, false, outgoingDuration)
            val incomingCandidates = nativeCandidates(incomingView, family, true, incomingDuration)
            // Compute strict means on the view's info so extended stable ranges apply.
            val outMeans = outgoingCandidates.map {
                TempoMap.candidateMeanBpmStrict(outgoingView.info, it.startSec, it.endSec)
            }
            val inMeans = incomingCandidates.map {
                TempoMap.candidateMeanBpmStrict(incomingView.info, it.startSec, it.endSec)
            }

            for (styleId in family.styleIds) {
                val styleDef = catalog.byId(styleId)
                val styleName = styleDef?.name ?: ("style-" + styleId)
                val recipeBars = RecipeBars.forStyle(styleId, catalog, core)
                if (outgoingCandidates.isEmpty() || incomingCandidates.isEmpty()) {
                    diagnostics?.add(
                        "style=" + styleId + " " + family.key + " no-candidates out=" +
                            outgoingCandidates.size + " in=" + incomingCandidates.size +
                            " core=" + core.name,
                    )
                    continue
                }
                var rejectedStability = 0
                var rejectedTempo = 0
                var rejectedTrim = 0
                var rejectedSchedule = 0
                var rejectedPlacement = 0
                var rejectedLoudness = 0
                var rejectedBars = 0
                var rejectedScore = 0

                var best: PlannedTransition? = null
                for (li in outgoingCandidates.indices) {
                    val outgoing = outgoingCandidates[li]
                    if (!stability.isUsable(input.outgoing, outgoing.startSec, outgoing.endSec)) {
                        rejectedStability++
                        continue
                    }
                    // Raw outgoing loudness gate (TahoePlanner27 line 404-418 / 25G83 pre-filter).
                    if (!loudness.outgoingLoudnessPasses(input.outgoing, outgoing.startSec, outgoing.endSec)) {
                        rejectedLoudness++
                        continue
                    }
                    val meanOut = outMeans[li]
                    for (fi in incomingCandidates.indices) {
                        val incoming = incomingCandidates[fi]
                        if (!stability.isUsable(input.incoming, incoming.startSec, incoming.endSec)) {
                            rejectedStability++
                            continue
                        }
                        // Both cores select multiplier from strict contained mean BPMs (no fallback).
                        val meanIn = inMeans[fi]
                        if (meanOut == null || meanIn == null || !(meanOut > 0.0 && meanIn > 0.0)) {
                            rejectedTempo++
                            continue
                        }
                        val multTag = tempoCompatibility.nearestMultiplier(meanOut, meanIn)
                        if (multTag !in 0..2) {
                            rejectedTempo++
                            continue
                        }
                        for (multiplier in config.rateMultipliers) {
                            if (!(multiplier > 0.0)) continue
                            if (relationshipIndex(multiplier) != multTag) continue

                            // C27-12: non-lastSection scales before truncating; HH/Pop truncate then scale.
                            // CORE26 (TD:5272-5276) scales first for all styles before prepare.
                            val baseIn = if (core == PlannerCore.CORE27 && family.usesLastSection) {
                                incoming
                            } else {
                                scaledCandidateIn(multTag, incoming, incomingView) ?: incoming
                            }
                            val trimmedOutgoing = trimOutgoingIn(outgoing, recipeBars, outgoingView)
                            val preparedIncoming = if (trimmedOutgoing != null) {
                                trimIncomingBetween(trimmedOutgoing, baseIn, multTag, outgoingView, incomingView)
                            } else null
                            if (trimmedOutgoing == null || preparedIncoming == null) {
                                rejectedTrim++
                                continue
                            }
                            var effOut: Candidate = trimmedOutgoing.withRelationship(multiplier)
                            val initialIn: Candidate? = if (styleId == 12) {
                                styleTwelveIncomingIn(preparedIncoming, multTag, incomingView)
                            } else {
                                preparedIncoming
                            }
                            if (initialIn == null) {
                                rejectedTrim++
                                continue
                            }
                            var effIn: Candidate = initialIn.withRelationship(multiplier)

                            val incomingShift = if (core == PlannerCore.CORE27) {
                                when (styleId) { 16 -> 2; 15, 20 -> 1; else -> 0 }
                            } else 0
                            if (core == PlannerCore.CORE27) {
                                val outgoingShift = when (styleId) { 15 -> 1; 20 -> 2; else -> 0 }
                                if (outgoingShift != 0) {
                                    effOut = shiftBeatsIn(effOut, outgoingShift * 4, outgoingView) ?: run {
                                        rejectedTrim++
                                        continue
                                    }
                                }
                                if (incomingShift != 0) {
                                    val inBeatShift = when (multTag) {
                                        0 -> incomingShift * 8
                                        2 -> incomingShift * 2
                                        else -> incomingShift * 4
                                    }
                                    effIn = shiftBeatsIn(effIn, inBeatShift, incomingView) ?: run {
                                        rejectedTrim++
                                        continue
                                    }
                                }
                            }

                            val effOutBpm: Double
                            val effInBpm: Double
                            if (core == PlannerCore.CORE27) {
                                effOutBpm = TempoMap.candidateBpm(outgoingView.info, effOut.startSec)
                                effInBpm = TempoMap.candidateBpm(incomingView.info, effIn.startSec)
                                if (!(effOutBpm > 0.0 && effInBpm > 0.0)) {
                                    rejectedTempo++
                                    continue
                                }
                                val tightTag = tempoCompatibility.relationshipTag(
                                    effOutBpm, effInBpm, TempoGateMode.TIGHT
                                ) and 0xFF
                                val tempoOk: Boolean = when {
                                    styleId == 12 -> {
                                        val expTag = tempoCompatibility.relationshipTag(
                                            effOutBpm, effInBpm, TempoGateMode.EXPANDED
                                        ) and 0xFF
                                        tightTag > 251 && expTag <= 251
                                    }
                                    family == StrategyFamily.BEAT_MATCHED_HIPHOP ||
                                        family == StrategyFamily.BEAT_MATCHED_POP -> {
                                        val expTag = tempoCompatibility.relationshipTag(
                                            effOutBpm, effInBpm, TempoGateMode.EXPANDED
                                        ) and 0xFF
                                        expTag <= 251
                                    }
                                    else -> tightTag <= 251
                                }
                                if (!tempoOk) {
                                    rejectedTempo++
                                    continue
                                }
                            } else {
                                effOutBpm = TempoMap.candidateBpm(outgoingView.info, effOut.startSec)
                                val baseBpm = TempoMap.candidateBpm(incomingView.info, preparedIncoming.startSec)
                                effInBpm = TempoMap.candidateBpm(incomingView.info, effIn.startSec)
                                if (!(effOutBpm > 0.0 && baseBpm > 0.0 && effInBpm > 0.0)) {
                                    rejectedTempo++
                                    continue
                                }
                                val tightAfter = tempoCompatibility.relationshipTag(
                                    effOutBpm, effInBpm, TempoGateMode.TIGHT
                                ) and 0xFF
                                val recipeTempoOk = if (styleId == 12) {
                                    val tightScaled = tightAfter
                                    val expandedScaled = tempoCompatibility.relationshipTag(
                                        effOutBpm, effInBpm, TempoGateMode.EXPANDED
                                    ) and 0xFF
                                    tightScaled > 251 && expandedScaled <= 251
                                } else {
                                    tightAfter <= 251
                                }
                                if (!recipeTempoOk) {
                                    rejectedTempo++
                                    continue
                                }
                            }

                            val placementOk = if (core == PlannerCore.CORE26) {
                                fitsCore26Placement(effOut, effIn, input, rawLeadPlanning, rawFollowPlanning)
                            } else {
                                fitsPlacement(
                                    effOut, effIn,
                                    maxOf(input.minOutgoingStart, config.minimumOutgoingStart),
                                    rawLeadPlanning, rawFollowPlanning, styleId
                                ) && effIn.endSec <= config.maximumIncomingEnd
                            }
                            if (!placementOk) {
                                rejectedPlacement++
                                continue
                            }

                            val outBars = nonShortSpan(effOut, outgoingView)
                            val scaledInBars = if (core == PlannerCore.CORE27) {
                                scaledBarCountFor27(effIn, multTag, incomingView)
                            } else {
                                scaledBarCountExact(effIn, multTag, incomingView)
                            }
                            val matchedBars = matchedBarCountIn(effOut, effIn, multTag, outgoingView, incomingView)
                            if (core == PlannerCore.CORE27 &&
                                !satisfiesCore27BarGate(family, styleId, recipeBars, outBars, scaledInBars, matchedBars)
                            ) {
                                rejectedBars++
                                continue
                            }

                            var pairAdmission: ScheduleAdmission.Result? = null
                            if (core == PlannerCore.CORE27) {
                                val admission = ScheduleAdmission.scheduleRecipe(
                                    family = family,
                                    style = styleDef,
                                    outgoing = effOut,
                                    incoming = effIn,
                                    relationshipIndex = multTag,
                                    recipeBars = recipeBars,
                                    outgoingSong = outgoingSong,
                                    incomingSong = incomingSong
                                )
                                if (admission.outcome == ScheduleAdmission.Outcome.REJECTED) {
                                    rejectedSchedule++
                                    continue
                                }
                                pairAdmission = admission
                            }

                            // Both cores reject Style 9 when either vocal map is unresolved (null map);
                            // resolved empty lists are allowed (TD:5361-5363, TP27:623).
                            val vocalMapsResolved = input.leadVocalMapKnown && input.followVocalMapKnown
                            if (styleId == 9 && !vocalMapsResolved) {
                                rejectedScore++
                                continue
                            }
                            val leadingVocals = leadingVocalsFor(input, effIn, incomingView)
                            val crossing = if (styleId == 9) {
                                vocalCrossingFor(input, effOut, effIn, multTag, outgoingView, incomingView)
                            } else false

                            val hasLoudnessVocals = if (core == PlannerCore.CORE27) true else input.followVocalMapKnown
                            fun ratioAt(offset: Double): Double? {
                                if (!hasLoudnessVocals) return null
                                val dur = effIn.endSec - effIn.startSec
                                val wStart = effIn.startSec + offset * dur
                                val wEnd = effIn.startSec + (offset + 1.0) * dur
                                return loudness.trailingLoudnessRatio(
                                    incoming = input.incoming,
                                    startSec = wStart,
                                    endSec = wEnd,
                                    leadingVocals = leadingVocals
                                )
                            }
                            val defaultRatio = ratioAt(0.0) ?: input.trailingLoudnessRatio
                            val loudnessRatio = if (incomingShift == 0) {
                                defaultRatio
                            } else {
                                ratioAt(incomingShift * -0.25) ?: input.trailingLoudnessRatio
                            }

                            val score = if (core == PlannerCore.CORE27) {
                                val checkPopMean = styleId == 16 || styleId == 20
                                val hasLeadLoud = checkPopMean && loudness.hasOutgoingLoudness(input.outgoing)
                                val outMean = if (hasLeadLoud) {
                                    loudness.outgoingRegionMeanLoudness(input.outgoing, effOut.startSec, effOut.endSec)
                                } else null
                                scorer.score27(
                                    styleId = styleId,
                                    leadingVocals = leadingVocals,
                                    trailingLoudnessRatio = defaultRatio,
                                    endpointDifference = effOut.endSec - effIn.endSec,
                                    tonalityTag = input.tonalityTag,
                                    matchedBars = matchedBars,
                                    crossing = crossing,
                                    outBars = outBars,
                                    scaledInBars = scaledInBars,
                                    reqBars = recipeBars,
                                    offsetTrailingLoudnessRatio = loudnessRatio,
                                    hasLeadLoudnessMap = hasLeadLoud,
                                    outgoingMeanLoudness = outMean,
                                    vocalMapsResolved = vocalMapsResolved,
                                )
                            } else {
                                val effInBars = nonShortSpan(effIn, incomingView)
                                val bars = scorer.candidateBars(outBars, effInBars, multTag)
                                scorer.score(
                                    styleId = styleId,
                                    leadingVocals = leadingVocals,
                                    trailingLoudnessRatio = loudnessRatio,
                                    endpointDifference = effOut.endSec - effIn.endSec,
                                    tonalityTag = input.tonalityTag,
                                    musicEligible = style9Eligible(input),
                                    tempoCompatible = true,
                                    matchedBars = matchedBars,
                                    crossing = crossing,
                                    barCount = bars.barCount,
                                )
                            }
                            if (!score.isFinite() || score <= 0.0) {
                                rejectedScore++
                                continue
                            }
                            if (best == null || score > best.score) {
                                best = PlannedTransition(
                                    family = family,
                                    styleId = styleId,
                                    styleName = styleName,
                                    score = score,
                                    outgoing = effOut,
                                    incoming = effIn,
                                    relationship = multiplier,
                                    recipeBars = recipeBars,
                                    matchedBars = matchedBars,
                                    outgoingBpm = effOutBpm,
                                    incomingBpm = effInBpm,
                                    scheduleAdmission = pairAdmission,
                                )
                            }
                        }
                    }
                }
                if (best != null) winners.add(best)
                diagnostics?.add(
                    "style=" + styleId + " " + family.key + " stability=" + rejectedStability +
                        " tempo=" + rejectedTempo + " trim=" + rejectedTrim +
                        " schedule=" + rejectedSchedule + " place=" + rejectedPlacement + " loud=" + rejectedLoudness +
                        " bars=" + rejectedBars + " score=" + rejectedScore +
                        " best=" + (best != null) + " core=" + core.name,
                )
            }
        }
        diagnostics?.add(
            "families=" + matchedFamilies + " outGenres=" + input.outgoingGenres +
                " inGenres=" + input.incomingGenres + " tonality=" + input.tonalityTag +
                " trailingLoudness=" + input.trailingLoudnessRatio + " core=" + core.name,
        )
        return winners
    }

    // ---- Track view & candidate ordinal helpers ----

    private fun buildTrackView(info: TransitionInfo, extendImplied: Boolean, songDuration: Double): TrackView {
        val seq = info.toFlexSequence()
        if (!extendImplied || !songDuration.isFinite() || songDuration <= 0.0) {
            return TrackView(info, seq.events, seq.downbeats, stableNonShortPairs(info.beatStabilityMap, seq.downbeats))
        }
        val markers = seq.events.map { FlexMarker(it.time, it.scale, if (it.scale == 0) 0.5 else 0.9) }
        val newMarkers = withImpliedTrailingDownbeat27(markers, songDuration)
        if (newMarkers.size == markers.size && newMarkers == markers) {
            return TrackView(info, seq.events, seq.downbeats, stableNonShortPairs(info.beatStabilityMap, seq.downbeats))
        }

        val newEvents = ArrayList<FlexEvent>(newMarkers.size)
        var non = -1
        for ((index, marker) in newMarkers.withIndex()) {
            val scale = marker.scale.coerceIn(0, 3)
            val nonShort = if (scale != 0) ++non else -1
            newEvents.add(FlexEvent(marker.time, scale, index, nonShort))
        }
        val oldSectionByEvent = HashMap<Int, Boolean>()
        for (db in seq.downbeats) oldSectionByEvent[db.eventOrdinal] = db.sectionBoundary
        val newDownbeats = ArrayList<FlexDownbeat>()
        var dbNon = -1
        for (ev in newEvents) {
            if (ev.scale == 0) continue
            dbNon++
            newDownbeats.add(
                FlexDownbeat(
                    eventOrdinal = ev.eventOrdinal,
                    nonShortOrdinal = dbNon,
                    time = ev.time,
                    barIndex = dbNon,
                    sectionBoundary = oldSectionByEvent[ev.eventOrdinal] ?: false,
                )
            )
        }

        // extendStableForImpliedDownbeat (TP27:555-574) mapped to time-domain StableRange.endTime.
        val oldLastNon = seq.events.count { it.scale != 0 } - 1
        val newLastNon = newEvents.count { it.scale != 0 } - 1
        var extendedStable = info.beatStabilityMap
        if (newLastNon > oldLastNon && info.beatStabilityMap.isNotEmpty()) {
            val newEndTime = newDownbeats.lastOrNull()?.time ?: info.beatStabilityMap.last().endTime
            extendedStable = info.beatStabilityMap.map { range ->
                val lastNonInRange = seq.downbeats.indexOfLast { it.time <= range.endTime + EPSILON }
                if (lastNonInRange == oldLastNon) range.copy(endTime = newEndTime) else range
            }
        }
        val viewInfo = if (extendedStable != info.beatStabilityMap || info.flexEvents.isNotEmpty()) {
            info.copy(
                beatStabilityMap = extendedStable,
                flexEvents = if (info.flexEvents.isNotEmpty()) newMarkers else info.flexEvents,
            )
        } else info
        return TrackView(
            info = viewInfo,
            events = newEvents,
            downbeats = newDownbeats,
            stableNonShort = stableNonShortPairs(extendedStable, newDownbeats),
        )
    }

    private fun stableNonShortPairs(
        ranges: List<dev.amautomix.automix.model.StableRange>,
        downbeats: List<FlexDownbeat>,
    ): List<Pair<Int, Int>>? {
        if (ranges.isEmpty()) return null
        val result = ArrayList<Pair<Int, Int>>()
        for (range in ranges) {
            val firstIdx = downbeats.indexOfFirst { it.time >= range.startTime - EPSILON }
            val lastIdx = downbeats.indexOfLast { it.time <= range.endTime + EPSILON }
            if (firstIdx >= 0 && lastIdx >= firstIdx) {
                result.add(downbeats[firstIdx].nonShortOrdinal to downbeats[lastIdx].nonShortOrdinal)
            }
        }
        return result
    }

    private fun firstEventOrd(candidate: Candidate, view: TrackView): Int =
        if (candidate.firstBeat >= 0) candidate.firstBeat
        else view.downbeats.getOrNull(candidate.firstIndex)?.eventOrdinal ?: -1

    private fun lastEventOrd(candidate: Candidate, view: TrackView): Int =
        if (candidate.lastBeat >= 0) candidate.lastBeat
        else view.downbeats.getOrNull(candidate.lastIndex)?.eventOrdinal ?: -1

    /** TahoePlanner27.countDownbeatsUpTo: index of non-short ordinal up to [ordinal], clamped >= 0. */
    private fun countDownbeatsUpTo(events: List<FlexEvent>, ordinal: Int): Int {
        if (ordinal < 0) return 0
        var index = -1
        val end = minOf(ordinal, events.size - 1)
        for (i in 0..end) if (events[i].scale != 0) index++
        return maxOf(0, index)
    }

    private fun firstNonShortOrd(candidate: Candidate, view: TrackView): Int =
        if (candidate.firstNonShort >= 0) candidate.firstNonShort
        else countDownbeatsUpTo(view.events, firstEventOrd(candidate, view))

    private fun lastNonShortOrd(candidate: Candidate, view: TrackView): Int =
        if (candidate.lastNonShort >= 0) candidate.lastNonShort
        else countDownbeatsUpTo(view.events, lastEventOrd(candidate, view))

    private fun nonShortSpan(candidate: Candidate, view: TrackView): Int =
        (lastNonShortOrd(candidate, view) - firstNonShortOrd(candidate, view)).coerceAtLeast(0)

    private fun downbeatIndexFor(downbeats: List<FlexDownbeat>, eventOrdinal: Int): Int {
        val exact = downbeats.indexOfFirst { it.eventOrdinal == eventOrdinal }
        if (exact >= 0) return exact
        val floor = downbeats.indexOfLast { it.eventOrdinal <= eventOrdinal }
        return floor.coerceAtLeast(0)
    }

    private fun candidateWithFirstEvent(candidate: Candidate, event: Int, view: TrackView): Candidate {
        val ev = view.events[event]
        val nonShort = if (ev.scale != 0) ev.nonShortOrdinal else countDownbeatsUpTo(view.events, event)
        return candidate.copy(
            firstIndex = downbeatIndexFor(view.downbeats, event),
            startSec = ev.time,
            firstBeat = event,
            firstNonShort = nonShort,
            lastNonShort = lastNonShortOrd(candidate, view),
        )
    }

    private fun candidateFromOrdinals(first: Int, last: Int, view: TrackView, rel: Double = 1.0): Candidate {
        val firstNon = countDownbeatsUpTo(view.events, first)
        val lastNon = countDownbeatsUpTo(view.events, last)
        return Candidate(
            firstIndex = downbeatIndexFor(view.downbeats, first),
            lastIndex = downbeatIndexFor(view.downbeats, last),
            startSec = view.events[first].time,
            endSec = view.events[last].time,
            relationship = rel,
            firstBeat = first,
            lastBeat = last,
            firstNonShort = firstNon,
            lastNonShort = lastNon,
        )
    }

    private fun candidateFromDownbeats(firstDb: Int, lastDb: Int, view: TrackView): Candidate {
        val f = view.downbeats[firstDb]
        val l = view.downbeats[lastDb]
        return Candidate(
            firstIndex = firstDb,
            lastIndex = lastDb,
            startSec = f.time,
            endSec = l.time,
            firstBeat = f.eventOrdinal,
            lastBeat = l.eventOrdinal,
            firstNonShort = f.nonShortOrdinal,
            lastNonShort = l.nonShortOrdinal,
        )
    }

    // ---- Candidate grids ----

    fun generateCandidates(
        info: TransitionInfo,
        family: StrategyFamily,
        recipeBars: Int,
        incoming: Boolean = false
    ): List<Candidate> {
        return nativeCandidates(info, family, incoming, info.planningDurationSeconds)
    }

    internal fun nativeCandidates(
        info: TransitionInfo,
        family: StrategyFamily,
        incoming: Boolean,
        durationSeconds: Double
    ): List<Candidate> {
        val view = buildTrackView(info, extendImplied = false, songDuration = durationSeconds)
        return nativeCandidates(view, family, incoming, durationSeconds)
    }

    private fun nativeCandidates(
        view: TrackView,
        family: StrategyFamily,
        incoming: Boolean,
        durationSeconds: Double
    ): List<Candidate> {
        val downbeats = view.downbeats
        if (downbeats.size < 2) return emptyList()
        if (family.usesLastSection) {
            if (!durationSeconds.isFinite() || durationSeconds <= 0.0) return emptyList()
            val maxFamilyBars = family.styleIds.maxOf { RecipeBars.forStyle(it, catalog, core) }
            val lookback = if (maxFamilyBars > 0) maxFamilyBars else 4
            // Upstream planBeatMatched passes non-null stableRanges; pure fixtures without a
            // beatStabilityMap emulate the public 3-arg overload (stableRanges = null).
            val stable = view.stableNonShort
            return if (incoming) {
                lastSectionIncoming(downbeats, durationSeconds, lookback, stable)
            } else {
                lastSectionOutgoing(downbeats, durationSeconds, lookback, stable)
            }
        }
        val bounds = SongTimingBounds.fromPlanningDuration(durationSeconds)
        return genericCandidates(view, incoming, bounds)
    }

    private fun genericCandidates(
        view: TrackView,
        incoming: Boolean,
        bounds: SongTimingBounds
    ): List<Candidate> {
        val downbeats = view.downbeats
        if (downbeats.size < 2) return emptyList()
        val nativeDownbeats = downbeats.map {
            NativeDownbeat(NativeBeatPoint(it.eventOrdinal.toLong(), it.time), it.barIndex.toLong())
        }
        val nativeBeats = view.events.map { NativeBeatPoint(it.eventOrdinal.toLong(), it.time) }
        val stable = ArrayList<NativeStableBeatRange>()
        for (range in view.info.beatStabilityMap) {
            val first = downbeats.indexOfFirst { it.time >= range.startTime - EPSILON }
            val last = downbeats.indexOfLast { it.time <= range.endTime + EPSILON }
            if (first < 0 || last < first) continue
            stable.add(NativeStableBeatRange(nativeDownbeats[first], nativeDownbeats[last].barIndex))
        }
        if (stable.isEmpty()) return emptyList()
        val ends = if (incoming) {
            val sections = ArrayList<NativeDownbeat>()
            for (index in downbeats.indices) {
                if (downbeats[index].sectionBoundary) sections.add(nativeDownbeats[index])
            }
            incomingEndDownbeats(sections, bounds.maximumIncomingEnd, LOOKBACK_BARS.toLong())
                ?: return emptyList()
        } else {
            val phraseBar = firstPhraseDownbeat(downbeats)?.barIndex?.toLong() ?: 0L
            outgoingEndDownbeats(phraseBar, nativeDownbeats, bounds.minimumOutgoingStart)
                ?: return emptyList()
        }
        val ranges = buildCandidateRanges(
            ends, LOOKBACK_BARS.toLong(), nativeDownbeats, stable, nativeBeats
        ) ?: return emptyList()
        return ranges.mapNotNull { range ->
            val startEvent = range.start.beat.ordinal.toInt()
            val endEvent = range.end.beat.ordinal.toInt()
            val first = downbeats.indexOfFirst { it.eventOrdinal == startEvent }
            val last = downbeats.indexOfFirst { it.eventOrdinal == endEvent }
            if (first < 0 || last < first) null else candidateFromDownbeats(first, last, view)
        }
    }

    /** TahoePlanner27.lastSectionStartBar: penultimate section boundary (last when only one). */
    private fun lastSectionStartBar(downbeats: List<FlexDownbeat>): Int {
        var last = -1
        var prev = -1
        for (i in downbeats.indices) {
            if (downbeats[i].sectionBoundary) {
                prev = last
                last = i
            }
        }
        return if (prev >= 0) prev else last
    }

    private fun withinStableRange(startBar: Int, endBar: Int, ranges: List<Pair<Int, Int>>?): Boolean {
        if (ranges.isNullOrEmpty()) return false
        return ranges.any { (firstNon, lastNon) -> startBar >= firstNon && endBar <= lastNon }
    }

    private fun lastSectionOutgoing(
        downbeats: List<FlexDownbeat>,
        durationSeconds: Double,
        lookback: Int,
        stableRanges: List<Pair<Int, Int>>?,
    ): List<Candidate> {
        if (lookback <= 0 || downbeats.isEmpty()) return emptyList()
        val anchor = lastSectionStartBar(downbeats)
        if (anchor < 0) return emptyList()
        val earliest = SongTimingBounds.fromPlanningDuration(durationSeconds).minimumOutgoingStart
        val out = ArrayList<Candidate>()
        for (endBar in anchor until downbeats.size) {
            if (((endBar - anchor) and 3) != 0) continue
            val endDb = downbeats[endBar]
            if (endDb.time < earliest) continue
            val startBar = maxOf(0, endBar - lookback)
            if (endBar <= startBar) continue
            if (stableRanges != null && !withinStableRange(startBar, endBar, stableRanges)) continue
            val first = downbeats[startBar]
            val last = downbeats[endBar]
            out.add(
                Candidate(
                    startBar, endBar, first.time, last.time,
                    firstBeat = first.eventOrdinal, lastBeat = last.eventOrdinal,
                    firstNonShort = first.nonShortOrdinal, lastNonShort = last.nonShortOrdinal,
                )
            )
        }
        return out
    }

    private fun lastSectionIncoming(
        downbeats: List<FlexDownbeat>,
        durationSeconds: Double,
        lookback: Int,
        stableRanges: List<Pair<Int, Int>>?,
    ): List<Candidate> {
        if (lookback <= 0 || downbeats.isEmpty()) return emptyList()
        val latest = SongTimingBounds.fromPlanningDuration(durationSeconds).maximumIncomingEnd
        val out = ArrayList<Candidate>()
        val lastEnd = minOf(10, downbeats.size - 1)
        for (endBar in 1..lastEnd) {
            val endDb = downbeats[endBar]
            if (!endDb.sectionBoundary) continue
            if (endDb.time > latest) continue
            val startBar = maxOf(0, endBar - lookback)
            if (endBar <= startBar) continue
            if (stableRanges != null && !withinStableRange(startBar, endBar, stableRanges)) continue
            val first = downbeats[startBar]
            val last = downbeats[endBar]
            out.add(
                Candidate(
                    startBar, endBar, first.time, last.time,
                    firstBeat = first.eventOrdinal, lastBeat = last.eventOrdinal,
                    firstNonShort = first.nonShortOrdinal, lastNonShort = last.nonShortOrdinal,
                )
            )
        }
        return out
    }


    /** firstPhraseStartDownbeat for Dance/Filtered, last section boundary for legacy anchorIndex callers. */
    fun anchorIndex(
        downbeats: List<Downbeat>,
        info: TransitionInfo,
        family: StrategyFamily
    ): Int {
        if (downbeats.isEmpty()) return 0
        if (family.usesLastSection) {
            val boundary = downbeats.indexOfLast { it.sectionBoundary }
            if (boundary >= 0) return boundary
            val sectionStart = info.lastSectionStartTime
            if (sectionStart != null) {
                val index = downbeats.indexOfFirst { it.time >= sectionStart - 1e-9 }
                if (index >= 0) return index
            }
            return 0
        }
        val phraseStart = info.firstPhraseStartTime ?: return 0
        val index = downbeats.indexOfFirst { it.time >= phraseStart - 1e-9 }
        return if (index >= 0) index else 0
    }

    // ---- Musical / vocal helpers ----

    private fun style9Eligible(input: PlannerInput): Boolean {
        if (!input.leadMusicKnown || !input.followMusicKnown) return false
        return input.tonalityTag > 0 ||
            PolicyGates.melodicnessOutside(input.leadMelodicness) ||
            PolicyGates.melodicnessOutside(input.followMelodicness)
    }

    private fun leadingVocalsFor(input: PlannerInput, incoming: Candidate, view: TrackView): Boolean {
        val regions = input.followVocals
        val vocalCount = input.vocalActivityCount ?: regions.size
        if (vocalCount <= 0 || regions.isEmpty()) return false
        val firstBeat = firstEventOrd(incoming, view)
        val eventOrdinal = firstBeat - 4
        if (eventOrdinal < 0 || eventOrdinal >= view.events.size) return false
        return LoudnessModel.leadingVocals(regions, view.events[eventOrdinal].time)
    }

    private fun vocalCrossingFor(
        input: PlannerInput,
        lead: Candidate,
        follow: Candidate,
        multTag: Int,
        leadView: TrackView,
        followView: TrackView,
    ): Boolean {
        val leadFirst = firstEventOrd(lead, leadView)
        val leadLast = lastEventOrd(lead, leadView)
        val followFirst = firstEventOrd(follow, followView)
        val followLast = lastEventOrd(follow, followView)
        if (leadFirst < 0 || leadLast < leadFirst || leadLast >= leadView.events.size) return false
        if (followFirst < 0 || followLast < followFirst || followLast >= followView.events.size) return false
        // Full flex-event ordinals firstBeat..lastBeat (including scale 0 events).
        val leadTimes = (leadFirst..leadLast).map { leadView.events[it].time }
        val followTimes = (followFirst..followLast).map { followView.events[it].time }
        // multTag is the integer relationship tag 0/1/2 (0=half,1=same,2=double), NOT Double BPM ratio:
        // upstream sequence(everyOther = mult >= 2) on lead and (mult == 0) on follow.
        val leadSequence = LoudnessModel.vocalActivitySequence(leadTimes, multTag >= 2, input.leadVocals)
        val followSequence = LoudnessModel.vocalActivitySequence(followTimes, multTag == 0, input.followVocals)
        return LoudnessModel.vocalCrossing(leadSequence, followSequence)
    }

    private fun relationshipIndex(multiplier: Double): Int = when {
        multiplier < 1.0 -> 0
        multiplier > 1.0 -> 2
        else -> 1
    }

    // ---- Exact TahoeDuration preparation / boundary helpers ----

    private fun hasBarRange(candidate: Candidate, view: TrackView): Boolean {
        val first = firstEventOrd(candidate, view)
        val last = lastEventOrd(candidate, view)
        if (first !in view.events.indices || last !in view.events.indices) return false
        return view.events[first].scale >= 1 && view.events[last].scale >= 1
    }

    /** TahoeDuration.scaledBarCount (returns -1 unless bar range & non-short span valid). */
    private fun scaledBarCountExact(candidate: Candidate, multTag: Int, view: TrackView): Int {
        if (multTag !in 0..2 || !hasBarRange(candidate, view)) return -1
        val follow = lastNonShortOrd(candidate, view) - firstNonShortOrd(candidate, view)
        if (follow < 0) return -1
        return when (multTag) { 0 -> follow / 2; 2 -> follow * 2; else -> follow }
    }

    /** TahoePlanner27.scaledBarCountFor27 (lines 741-750). */
    private fun scaledBarCountFor27(candidate: Candidate, multTag: Int, view: TrackView): Int {
        val bars = scaledBarCountExact(candidate, multTag, view)
        if (bars >= 0) return bars
        if (multTag !in 0..2) return -1
        val first = firstEventOrd(candidate, view)
        val last = lastEventOrd(candidate, view)
        val beats = last - first
        if (beats <= 0) return -1
        val scaledBeats = when (multTag) { 0 -> beats / 2; 2 -> beats * 2; else -> beats }
        return scaledBeats / 4
    }

    /** TahoeDuration.matchedBarCount (lines 322-329): equal-length or -1. */
    private fun matchedBarCountIn(
        outgoing: Candidate,
        incoming: Candidate,
        multTag: Int,
        outView: TrackView,
        inView: TrackView,
    ): Int {
        if (!hasBarRange(outgoing, outView)) return -1
        val lead = lastNonShortOrd(outgoing, outView) - firstNonShortOrd(outgoing, outView)
        val scaledFollow = scaledBarCountExact(incoming, multTag, inView)
        if (lead < 0 || scaledFollow < 0 || scaledFollow != lead) return -1
        return lead
    }

    /** TahoeDuration.BoundaryTable.scaledCandidate (lines 1034-1055 + C am_apple_scaled_incoming_boundary). */
    private fun scaledCandidateIn(tag: Int, candidate: Candidate, view: TrackView): Candidate? {
        if (tag !in 0..2 || view.events.isEmpty()) return null
        val firstOrd = firstEventOrd(candidate, view)
        val lastOrd = lastEventOrd(candidate, view)
        val firstNon = firstNonShortOrd(candidate, view)
        val lastNon = lastNonShortOrd(candidate, view)
        if (firstOrd !in view.events.indices || lastOrd !in view.events.indices) return null

        val beatEventOrdinals = view.events.filter { it.scale != 0 }.map { it.eventOrdinal }
        val beatEventSet = beatEventOrdinals.toHashSet()

        val event: Int = when (tag) {
            1 -> firstOrd
            0 -> {
                val nonShortBounds = view.downbeats.map { it.nonShortOrdinal.toLong() }
                val index = scaledIncomingBoundary(
                    0, lastNon.toLong(), (lastNon - firstNon).toLong(), lastNon.toLong(), nonShortBounds
                ) ?: return null
                view.downbeats.getOrNull(index)?.eventOrdinal ?: return null
            }
            else -> {
                val beatLongs = beatEventOrdinals.map { it.toLong() }
                val index = scaledIncomingBoundary(
                    2, lastOrd.toLong(), (lastOrd - firstOrd).toLong(), lastOrd.toLong(), beatLongs
                ) ?: return null
                beatEventOrdinals.getOrNull(index) ?: return null
            }
        }
        if (event < 0 || event !in view.events.indices || !beatEventSet.contains(event)) return null
        if (tag == 1) return candidate
        return candidateWithFirstEvent(candidate, event, view)
    }

    internal fun scaledIncoming(incoming: Candidate, relationshipIndex: Int, info: TransitionInfo): Candidate? {
        val view = buildTrackView(info, extendImplied = false, songDuration = info.planningDurationSeconds)
        return scaledCandidateIn(relationshipIndex, incoming, view)
    }

    /** TahoeDuration.prepareBeatPair outgoing trim (target in non-short/downbeat position domain). */
    internal fun trimOutgoing(candidate: Candidate, recipeBars: Int, info: TransitionInfo): Candidate? {
        val view = buildTrackView(info, extendImplied = false, songDuration = info.planningDurationSeconds)
        return trimOutgoingIn(candidate, recipeBars, view)
    }

    private fun trimOutgoingIn(candidate: Candidate, recipeBars: Int, view: TrackView): Candidate? {
        if (recipeBars < 0) return null
        val firstNon = firstNonShortOrd(candidate, view)
        val lastNon = lastNonShortOrd(candidate, view)
        val target = maxOf(maxOf(lastNon - recipeBars, firstNon), 0)
        val boundary = view.downbeats.getOrNull(target) ?: return null
        return candidateWithFirstEvent(candidate, boundary.eventOrdinal, view)
    }

    /** TahoeDuration.prepareBeatPair incoming trim: scale != 0 required, NOT downbeat membership. */
    internal fun trimIncoming(
        outgoing: Candidate,
        incoming: Candidate,
        relationshipIndex: Int,
        outgoingInfo: TransitionInfo,
        incomingInfo: TransitionInfo = outgoingInfo
    ): Candidate? {
        val outView = buildTrackView(outgoingInfo, extendImplied = false, songDuration = outgoingInfo.planningDurationSeconds)
        val inView = buildTrackView(incomingInfo, extendImplied = false, songDuration = incomingInfo.planningDurationSeconds)
        return trimIncomingBetween(outgoing, incoming, relationshipIndex, outView, inView)
    }


    private fun trimIncomingBetween(
        outgoing: Candidate,
        incoming: Candidate,
        multTag: Int,
        outView: TrackView,
        inView: TrackView,
    ): Candidate? {
        if (multTag !in 0..2) return null
        val outFirst = firstEventOrd(outgoing, outView)
        val outLast = lastEventOrd(outgoing, outView)
        val inFirst = firstEventOrd(incoming, inView)
        val inLast = lastEventOrd(incoming, inView)
        if (outFirst < 0 || outLast < outFirst || inFirst < 0 || inLast < inFirst) return null
        val span = outLast - outFirst
        val requested = when (multTag) { 0 -> span * 2; 1 -> span; else -> span / 2 }
        val available = inLast - inFirst
        if (available < 0) return null
        val first = inLast - minOf(available, requested)
        if (first < 0 || first >= inView.events.size) return null
        val event = inView.events[first]
        if (event.scale == 0) return null
        return candidateWithFirstEvent(incoming, first, inView)
    }

    /** TahoeDuration.styleTwelveIncoming(prepared.incoming(), mult, events): +32/+16/+8 full ordinals. */
    internal fun styleTwelveIncomingEvents(
        incoming: Candidate,
        relationshipIndex: Int,
        info: TransitionInfo
    ): Candidate? {
        val view = buildTrackView(info, extendImplied = false, songDuration = info.planningDurationSeconds)
        return styleTwelveIncomingIn(incoming, relationshipIndex, view)
    }

    private fun styleTwelveIncomingIn(
        incoming: Candidate,
        relationshipIndex: Int,
        view: TrackView,
    ): Candidate? {
        if (relationshipIndex !in 0..2) return null
        val firstBase = firstEventOrd(incoming, view)
        val lastBase = lastEventOrd(incoming, view)
        if (firstBase < 0 || lastBase < firstBase || lastBase >= view.events.size) return null
        val shift = when (relationshipIndex) { 0 -> 32; 2 -> 8; else -> 16 }
        val first = firstBase + shift
        val last = lastBase + shift
        if (first < 0 || last < first || last >= view.events.size) return null
        if (view.events[first].scale == 0 || view.events[last].scale == 0) return null
        return candidateFromOrdinals(first, last, view, incoming.relationship)
    }

    /** TahoePlanner27.shiftBeats (lines 720-731): full-event ordinal shift, scale 0 landing allowed. */
    internal fun shiftBeats(candidate: Candidate, beatShift: Int, info: TransitionInfo): Candidate? {
        val view = buildTrackView(info, extendImplied = false, songDuration = info.planningDurationSeconds)
        return shiftBeatsIn(candidate, beatShift, view)
    }

    private fun shiftBeatsIn(candidate: Candidate, beatShift: Int, view: TrackView): Candidate? {
        val baseFirst = firstEventOrd(candidate, view)
        val baseLast = lastEventOrd(candidate, view)
        if (baseFirst < 0 || baseLast < baseFirst) return null
        val first = baseFirst + beatShift
        val last = baseLast + beatShift
        if (first < 0 || last <= first || last >= view.events.size) return null
        return candidateFromOrdinals(first, last, view, candidate.relationship)
    }

    /** TahoePlanner27.fitsPlacement (lines 765-785). Exposed internally for pure vector tests. */
    internal fun fitsPlacement(
        outgoing: Candidate,
        incoming: Candidate,
        minOutgoingStart: Double,
        leadDuration: Double,
        followDuration: Double,
        styleId: Int = -1,
    ): Boolean {
        if (!leadDuration.isFinite() || !followDuration.isFinite() ||
            !outgoing.startSec.isFinite() || !outgoing.endSec.isFinite() ||
            !incoming.startSec.isFinite() || !incoming.endSec.isFinite()
        ) return false
        val outBounds = SongTimingBounds.fromPlanningDuration(leadDuration)
        val maxIncomingCap = if (styleId == 17) 90.0 else 60.0
        val inBounds = SongTimingBounds.fromPlanningDuration(followDuration, maxIncomingCap)
        return outgoing.endSec > outgoing.startSec &&
            outgoing.startSec >= maxOf(minOutgoingStart, outBounds.minimumOutgoingStart) &&
            outgoing.endSec >= outBounds.minimumOutgoingEnd &&
            outgoing.endSec <= leadDuration &&
            incoming.endSec > incoming.startSec &&
            incoming.startSec >= 0.0 &&
            incoming.startSec <= followDuration &&
            incoming.endSec <= minOf(followDuration, inBounds.maximumIncomingEnd)
    }

    /** 25G83 TahoeTransitionComplexity.fitsOutgoing/fitsIncoming boundary-offset checks. */
    private fun fitsCore26Placement(
        outgoing: Candidate,
        incoming: Candidate,
        input: PlannerInput,
        outgoingDuration: Double,
        incomingDuration: Double,
    ): Boolean {
        if (outgoingDuration.isFinite() && outgoingDuration >= 0.0) {
            val bounds = SongTimingBounds.fromPlanningDuration(outgoingDuration)
            val startOk = outgoing.startSec >= maxOf(input.minOutgoingStart, bounds.minimumOutgoingStart) - 1e-9
            if (!outgoing.startSec.isFinite() || !outgoing.endSec.isFinite() || !(outgoing.endSec > outgoing.startSec) ||
                !startOk ||
                outgoing.endSec < bounds.minimumOutgoingEnd - 1e-9 ||
                outgoing.endSec > outgoingDuration + 1e-9
            ) return false
        }
        if (incomingDuration.isFinite() && incomingDuration >= 0.0) {
            val bounds = SongTimingBounds.fromPlanningDuration(incomingDuration)
            if (!incoming.startSec.isFinite() || !incoming.endSec.isFinite() || !(incoming.endSec > incoming.startSec) ||
                incoming.startSec < -1e-9 ||
                incoming.endSec > minOf(incomingDuration, bounds.maximumIncomingEnd) + 1e-9
            ) return false
        }
        return true
    }

    private fun satisfiesCore27BarGate(
        family: StrategyFamily,
        styleId: Int,
        recipeBars: Int,
        outBars: Int,
        scaledInBars: Int,
        matchedBars: Int,
    ): Boolean {
        if (family == StrategyFamily.BEAT_MATCHED_HIPHOP || family == StrategyFamily.BEAT_MATCHED_POP) {
            if (outBars <= 0 || scaledInBars <= 0 || scaledInBars.toDouble() / outBars < 0.75) return false
            if (family == StrategyFamily.BEAT_MATCHED_POP && outBars != recipeBars) return false
            return true
        }
        if (styleId == 8) return outBars > 0 && scaledInBars > 0
        return outBars > 0 && matchedBars >= 8
    }

    private fun scheduleSongView(view: TrackView): ScheduleAdmission.SongView {
        return ScheduleAdmission.SongView(
            downbeatTimes = view.downbeats.map { it.time },
            eventOrdinals = view.downbeats.map { it.eventOrdinal.toLong() }
        )
    }

    private fun planningDuration(info: TransitionInfo, override: Double?): Double {
        val value = override ?: info.planningDurationSeconds
        return if (value.isFinite() && value > 0.0) value else Double.MAX_VALUE
    }

    private fun seedSeconds(durationSeconds: Double): Double =
        if (durationSeconds == Double.MAX_VALUE) 0.0 else durationSeconds
}

private const val LOOKBACK_BARS: Int = 16
private const val EPSILON: Double = 1e-9
