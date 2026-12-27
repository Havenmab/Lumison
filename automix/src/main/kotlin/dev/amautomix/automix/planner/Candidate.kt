package dev.amautomix.automix.planner

/**
 * A candidate region in one song.
 *
 * The first four positional parameters preserve the historical constructor contract:
 * [firstIndex]/[lastIndex] are indices into the snapped downbeat list ([dev.amautomix.automix.model.TransitionInfo.downbeatList]
 * or [FlexSequence] downbeats) and remain safe for [ScheduleAdmission.SongView]. For
 * beat-aligned candidates they are the exact downbeat positions; for shifts landing off a
 * downbeat they hold the nearest (floor) downbeat position while [firstBeat]/[lastBeat]
 * carry the exact full flex-event ordinals and [firstNonShort]/[lastNonShort] the non-short
 * ordinals (upstream TahoeDuration.Candidate firstBeat/firstIndex/lastBeat/lastIndex).
 *
 * Older 4/5-argument constructions leave the ordinal fields at -1; planner helpers fall back
 * to resolving [firstIndex]/[lastIndex] against the track's downbeat list.
 *
 * relationship is the playback-rate multiplier applied to the incoming lane
 * (0.5 = half-time, 1.0 = same tempo, 2.0 = double-time).
 */
data class Candidate(
    val firstIndex: Int,
    val lastIndex: Int,
    val startSec: Double,
    val endSec: Double,
    val relationship: Double = 1.0,
    val firstBeat: Int = -1,
    val lastBeat: Int = -1,
    val firstNonShort: Int = -1,
    val lastNonShort: Int = -1,
) {
    val bars: Int get() = (lastIndex - firstIndex).coerceAtLeast(0)

    val durationSeconds: Double get() = endSec - startSec

    fun withRelationship(multiplier: Double): Candidate = copy(relationship = multiplier)
}

/** A scored outgoing/incoming pair plus the style it was scored for. */
data class PlannedTransition(
    val family: StrategyFamily,
    val styleId: Int,
    val styleName: String,
    override val score: Double,
    val outgoing: Candidate,
    val incoming: Candidate,
    val relationship: Double,
    val recipeBars: Int,
    val matchedBars: Int,
    val outgoingBpm: Double,
    val incomingBpm: Double,
    /**
     * CORE27's ScheduleAdmission result for this exact prepared pair (ramps + aligned 26B131
     * schedule). Null for CORE26 / fallback transitions and for fixtures without a style catalog.
     */
    val scheduleAdmission: ScheduleAdmission.Result? = null,
) : WeightedCandidate {
    val endpointDifference: Double get() = outgoing.endSec - incoming.endSec
    override val tieStyleId: Int get() = styleId
}

/** Anything the weighted selector can order / draw from. */
interface WeightedCandidate {
    val score: Double
    /** 26B131 selectWeighted tie-break key (styleId ascending). Default 0 for legacy items. */
    val tieStyleId: Int get() = 0
}
