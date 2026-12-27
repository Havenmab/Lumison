package com.ljyh.mei.playback

import com.ljyh.mei.playback.automix.CupertinoAutoMixBridge
import com.ljyh.mei.playback.automix.CupertinoAutoMixDecision
import com.ljyh.mei.playback.automix.CupertinoAutoMixSource
import com.ljyh.mei.playback.automix.CupertinoTrack
import com.ljyh.mei.source.apple.web.AppleSongSpatialInfo
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.planner.PlannerCore
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Pure adapter between Apple's catalog `spatialOffsets` JSON model and the playback-independent
 * spatial mapping policy. No Android types so the decision rules can be unit-tested on the JVM.
 */

/**
 * Atmos / spatial format check combining selected track MIME, codecs and channelCount (after
 * Apple's isSpatialAudioFormat, 25G83):
 * - channelCount > 2 is multichannel spatial regardless of MIME.
 * - codecs containing "ec+3" (E-AC-3 JOC / Atmos) or "ac-4" (AC-4), or MIME audio/eac3-joc /
 *   audio/ac4, are spatial even when channelCount has not expanded past 2 yet.
 * - Plain "audio/eac3" stays conservative TRUE even when codecs is "ec-3" (including 2ch):
 *   LocalAudioDecoder documents Apple's atmos:768 streams being handed to the extractor as
 *   audio/eac3 on an ec-3 track, so rejecting 2ch ec-3 here could misclassify real Atmos streams
 *   and skip spatial mapping.
 * - Other audio formats (e.g. audio/ac3, audio/mp4a-latm), null and non-audio MIME -> false.
 */
internal fun isAtmosSpatialFormat(
    mimeType: String?,
    codecs: String? = null,
    channelCount: Int = 0,
): Boolean {
    if (channelCount > 2) return true
    val lowerCodecs = codecs?.lowercase(Locale.ROOT)
    if (lowerCodecs != null && (lowerCodecs.contains("ec+3") || lowerCodecs.contains("ac-4"))) return true
    if (mimeType == "audio/eac3-joc" || mimeType == "audio/ac4") return true
    if (mimeType == "audio/eac3") return true
    return false
}

/** Atmos asset check on the actually selected ExoPlayer audio track MIME (codecs/ch unknown). */
internal fun isAtmosSpatialMime(mimeType: String?): Boolean =
    isAtmosSpatialFormat(mimeType, null, 0)

/**
 * Builds a [SpatialTimingInput] even when `spatialOffsets` itself was null: a song can publish
 * `supportsSmartTransitions=false` without spatial offsets, and that hard gate must survive.
 */
internal fun appleSpatialTimingInput(
    info: AppleSongSpatialInfo?,
    isMissingEditList: Boolean = false,
): SpatialTimingInput? {
    if (info == null) return null
    val offsets = info.spatialOffsets
    return SpatialTimingInput(
        startOffsetMs = offsets?.startOffsetMs,
        endOffsetMs = offsets?.endOffsetMs,
        stereoLeadingSilenceMs = offsets?.stereoLeadingSilenceMs,
        spatialLeadingSilenceMs = offsets?.spatialLeadingSilenceMs,
        stereoTrailingSilenceMs = offsets?.stereoTrailingSilenceMs,
        spatialTrailingSilenceMs = offsets?.spatialTrailingSilenceMs,
        alignmentDurationLimitMs = offsets?.alignmentDurationLimitMs,
        timeDriftMs = offsets?.timeDriftMs,
        isCloseMatch = offsets?.isCloseMatch,
        isLongAudio = offsets?.isLongAudio,
        version = offsets?.version,
        offsetPoints = offsets?.offsets.orEmpty().map { it.timeStampMs to it.offsetInMs },
        supportsSmartTransitions = info.supportsSmartTransitions,
        isMissingEditList = isMissingEditList,
    )
}

internal fun spatialCandidateKind(source: CupertinoAutoMixSource): SpatialCandidateKind = when (source) {
    CupertinoAutoMixSource.BeatMatched -> SpatialCandidateKind.BEAT_MATCHED
    CupertinoAutoMixSource.Smart -> SpatialCandidateKind.SMART_STYLE
    CupertinoAutoMixSource.FallbackCrossfade -> SpatialCandidateKind.FALLBACK_CROSSFADE
    CupertinoAutoMixSource.FallbackDeadAir -> SpatialCandidateKind.FALLBACK_DEADAIR
}

internal fun spatialCandidateAllowedForPair(
    kind: SpatialCandidateKind,
    pairComplexity: SpatialTransitionComplexity,
    forceCrossfade: Boolean,
): Boolean {
    if (pairComplexity == SpatialTransitionComplexity.NO_TRANSITION) return false
    if (forceCrossfade) return kind == SpatialCandidateKind.FALLBACK_CROSSFADE
    return when (pairComplexity) {
        SpatialTransitionComplexity.ALL -> true
        SpatialTransitionComplexity.BEAT_MATCHED_OR_FALLBACK ->
            kind != SpatialCandidateKind.SMART_STYLE
        SpatialTransitionComplexity.FALLBACK_ONLY ->
            kind == SpatialCandidateKind.FALLBACK_CROSSFADE ||
                kind == SpatialCandidateKind.FALLBACK_DEADAIR
        SpatialTransitionComplexity.NO_TRANSITION -> false
    }
}

/**
 * Runs the iOS-complexity-filtered stereo-domain planner pass (Beat/Smart/Fallback tiers restricted
 * per the spatial confidence gate). The returned plan is still on the **stereo analysis** timeline;
 * callers convert it with [convertStereoPlanToPlaybackTimeline] before seeking/preparing decks.
 */
internal fun selectSpatialAwareCupertinoDecision(
    outgoing: CupertinoTrack,
    incoming: CupertinoTrack,
    catalog: StyleCatalog,
    core: PlannerCore,
    currentOutgoingPositionMs: Long?,
    pairComplexity: SpatialTransitionComplexity,
    forceCrossfade: Boolean,
): CupertinoAutoMixDecision? {
    if (pairComplexity == SpatialTransitionComplexity.NO_TRANSITION) return null
    val raw: CupertinoAutoMixDecision? = when (pairComplexity) {
        SpatialTransitionComplexity.NO_TRANSITION -> null
        SpatialTransitionComplexity.FALLBACK_ONLY ->
            CupertinoAutoMixBridge.fallbackPlan(
                outgoing = outgoing,
                incoming = incoming,
                catalog = catalog,
                currentOutgoingPositionMs = currentOutgoingPositionMs,
                allowDeadAir = !forceCrossfade,
            )
        SpatialTransitionComplexity.BEAT_MATCHED_OR_FALLBACK ->
            CupertinoAutoMixBridge.plan(
                outgoing = outgoing,
                incoming = incoming,
                catalog = catalog,
                core = core,
                currentOutgoingPositionMs = currentOutgoingPositionMs,
            ) ?: CupertinoAutoMixBridge.fallbackPlan(
                outgoing = outgoing,
                incoming = incoming,
                catalog = catalog,
                currentOutgoingPositionMs = currentOutgoingPositionMs,
                allowDeadAir = !forceCrossfade,
            )
        SpatialTransitionComplexity.ALL ->
            CupertinoAutoMixBridge.planWithFallback(
                outgoing = outgoing,
                incoming = incoming,
                catalog = catalog,
                core = core,
                currentOutgoingPositionMs = currentOutgoingPositionMs,
            )
    }
    if (raw != null &&
        spatialCandidateAllowedForPair(spatialCandidateKind(raw.source), pairComplexity, forceCrossfade)
    ) {
        return raw
    }
    // Only re-plan a pure crossfade when the chosen candidate is barred (e.g. forceCrossfade or
    // a pair-cap downgrade). ALL that already passed returns above.
    if (pairComplexity == SpatialTransitionComplexity.ALL && !forceCrossfade) return raw
    return CupertinoAutoMixBridge.fallbackPlan(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        allowDeadAir = !forceCrossfade,
    )
}

/** Converts a deck playback position (in the asset's own timeline) back to stereo analysis ms. */
internal fun playbackPositionToStereoMs(positionMs: Long, policy: SpatialSidePolicy): Long {
    val map = policy.timeMap ?: return positionMs
    val mapped = map.spatialToStereoMs(positionMs.toDouble())
    return if (mapped.isFinite()) mapped.roundToLong().coerceAtLeast(0L) else positionMs
}

/** Result of stereo-domain selection plus playback-asset conversion. */
internal data class SpatialPlannedOutcome(
    val stereoDecision: CupertinoAutoMixDecision,
    val playbackPlan: SmartAutoMixPlan,
    val outgoingIsSpatial: Boolean,
    val incomingIsSpatial: Boolean,
)

/**
 * Plans on the stereo analysis timeline with spatial complexity restrictions, then maps and
 * clips the winning regions onto each side's own asset timeline. If a candidate's spatial region
 * cannot be validated (or lands past EOF after trailing-silence differences), a pure constant-power
 * crossfade (style 1) is tried in the target timeline. Returns null for NO_TRANSITION or when no
 * region survives validation.
 */
internal fun planSpatialAwareDecision(
    outgoing: CupertinoTrack,
    incoming: CupertinoTrack,
    catalog: StyleCatalog,
    core: PlannerCore,
    currentOutgoingPositionMs: Long?,
    outgoingPolicy: SpatialSidePolicy,
    incomingPolicy: SpatialSidePolicy,
    outgoingExpectedStereoMs: Long,
    outgoingActualMs: Long,
    incomingExpectedStereoMs: Long,
    incomingActualMs: Long,
    allowLegacyTailFallback: Boolean = true,
): SpatialPlannedOutcome? {
    val rawPairComplexity = spatialComplexityForPair(outgoingPolicy, incomingPolicy)
    if (rawPairComplexity == SpatialTransitionComplexity.NO_TRANSITION) return null
    val forceCrossfade = outgoingPolicy.forceCrossfadeFallback || incomingPolicy.forceCrossfadeFallback
    // >2ch PCM passthrough cannot execute TimePitch rate lanes: restrict to fallback tiers
    // (DeadAir when allowed, else style 1 crossfade; both play at 1.0x with no rate lanes).
    val pairComplexity = if (!outgoingPolicy.pcmRateStretchSupported || !incomingPolicy.pcmRateStretchSupported) {
        SpatialTransitionComplexity.FALLBACK_ONLY
    } else {
        rawPairComplexity
    }
    val rawDecision = selectSpatialAwareCupertinoDecision(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        core = core,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        pairComplexity = pairComplexity,
        forceCrossfade = forceCrossfade,
    ) ?: if (pairComplexity == SpatialTransitionComplexity.ALL && allowLegacyTailFallback && !forceCrossfade) {
        CupertinoAutoMixBridge.fallbackPlan(
            outgoing = outgoing,
            incoming = incoming,
            catalog = catalog,
            currentOutgoingPositionMs = currentOutgoingPositionMs,
            allowUnknownIncoming = incoming.durationMs <= 0L,
            allowLateStart = true,
            allowDeadAir = true,
        )
    } else {
        null
    }

    // Pure stereo pair: keep the exact planner plan untouched (no span/duration rewrites).
    if (!outgoingPolicy.isSpatialized && !incomingPolicy.isSpatialized) {
        return rawDecision?.let { SpatialPlannedOutcome(it, it.plan, false, false) }
    }

    fun convert(stereoPlan: SmartAutoMixPlan): SpatialPlanConversion? =
        convertStereoPlanToPlaybackTimeline(
            plan = stereoPlan,
            outgoingPolicy = outgoingPolicy,
            incomingPolicy = incomingPolicy,
            outgoingExpectedStereoMs = outgoingExpectedStereoMs,
            outgoingActualMs = outgoingActualMs,
            incomingExpectedStereoMs = incomingExpectedStereoMs,
            incomingActualMs = incomingActualMs,
        )

    rawDecision?.let { candidate ->
        if (spatialCandidateAllowedForPair(spatialCandidateKind(candidate.source), pairComplexity, forceCrossfade)) {
            convert(candidate.plan)?.let { mapped ->
                return SpatialPlannedOutcome(candidate, mapped.plan, outgoingPolicy.isSpatialized, incomingPolicy.isSpatialized)
            }
        }
    }

    // Spatial region invalid/too short/out of bounds -> fall back to style 1 crossfade at song bounds.
    val crossfade = CupertinoAutoMixBridge.fallbackPlan(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        allowUnknownIncoming = true,
        allowLateStart = true,
        allowDeadAir = false,
    ) ?: return null
    val mappedFallback = convert(crossfade.plan) ?: return null
    return SpatialPlannedOutcome(crossfade, mappedFallback.plan, outgoingPolicy.isSpatialized, incomingPolicy.isSpatialized)
}

/**
 * Pure cache-only re-projection of an already frozen stereo decision when spatial metadata or
 * selected spatial formats refresh before a transition is armed (local counterpart of And-Mix
 * reevaluateSpatialOnMetaArrival). When the previous stereo candidate is still admitted under the
 * refreshed pair policy it is re-mapped directly onto the playback asset timelines (pure stereo
 * pairs keep the unmodified plan); otherwise it falls back to a full spatial-aware selection.
 * Returns null on NO_TRANSITION or when no mapped fallback survives validation.
 */
internal fun reprojectSpatialDecisionForTiming(
    outgoing: CupertinoTrack,
    incoming: CupertinoTrack,
    catalog: StyleCatalog,
    core: PlannerCore,
    currentOutgoingPositionMs: Long?,
    previousStereoDecision: CupertinoAutoMixDecision,
    outgoingTiming: SpatialTimingInput?,
    incomingTiming: SpatialTimingInput?,
    outgoingIsSpatial: Boolean,
    incomingIsSpatial: Boolean,
    outgoingExpectedStereoMs: Long,
    outgoingActualMs: Long,
    incomingExpectedStereoMs: Long,
    incomingActualMs: Long,
    allowLegacyTailFallback: Boolean = true,
    outgoingPcmRateStretchSupported: Boolean = true,
    incomingPcmRateStretchSupported: Boolean = true,
): SpatialPlannedOutcome? {
    val outPolicy = spatialSidePolicy(outgoingIsSpatial, outgoingExpectedStereoMs, outgoingTiming)
        .copy(pcmRateStretchSupported = outgoingPcmRateStretchSupported)
    val inPolicy = spatialSidePolicy(incomingIsSpatial, incomingExpectedStereoMs, incomingTiming)
        .copy(pcmRateStretchSupported = incomingPcmRateStretchSupported)
    val pairComplexity = spatialComplexityForPair(outPolicy, inPolicy)
    if (pairComplexity == SpatialTransitionComplexity.NO_TRANSITION) return null
    val forceCrossfade = outPolicy.forceCrossfadeFallback || inPolicy.forceCrossfadeFallback
    val effectiveComplexity = if (!outPolicy.pcmRateStretchSupported || !inPolicy.pcmRateStretchSupported) {
        SpatialTransitionComplexity.FALLBACK_ONLY
    } else {
        pairComplexity
    }

    if (spatialCandidateAllowedForPair(spatialCandidateKind(previousStereoDecision.source), effectiveComplexity, forceCrossfade)) {
        if (!outgoingIsSpatial && !incomingIsSpatial) {
            return SpatialPlannedOutcome(previousStereoDecision, previousStereoDecision.plan, false, false)
        }
        val mapped = convertStereoPlanToPlaybackTimeline(
            plan = previousStereoDecision.plan,
            outgoingPolicy = outPolicy,
            incomingPolicy = inPolicy,
            outgoingExpectedStereoMs = outgoingExpectedStereoMs,
            outgoingActualMs = outgoingActualMs,
            incomingExpectedStereoMs = incomingExpectedStereoMs,
            incomingActualMs = incomingActualMs,
        )
        if (mapped != null) {
            return SpatialPlannedOutcome(previousStereoDecision, mapped.plan, outgoingIsSpatial, incomingIsSpatial)
        }
    }

    return planSpatialAwareDecision(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        core = core,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        outgoingPolicy = outPolicy,
        incomingPolicy = inPolicy,
        outgoingExpectedStereoMs = outgoingExpectedStereoMs,
        outgoingActualMs = outgoingActualMs,
        incomingExpectedStereoMs = incomingExpectedStereoMs,
        incomingActualMs = incomingActualMs,
        allowLegacyTailFallback = allowLegacyTailFallback,
    )
}

/**
 * Synchronous cache-only counterpart for the controller's emergency fallback path. Never performs
 * network I/O; uses policies already resolved from cached `spatialInfo`.
 */
internal fun planSpatialEmergencyFallback(
    outgoing: CupertinoTrack,
    incoming: CupertinoTrack,
    catalog: StyleCatalog,
    currentOutgoingPositionMs: Long?,
    outgoingPolicy: SpatialSidePolicy,
    incomingPolicy: SpatialSidePolicy,
    outgoingExpectedStereoMs: Long,
    outgoingActualMs: Long,
    incomingExpectedStereoMs: Long,
    incomingActualMs: Long,
    allowUnknownIncoming: Boolean,
): SpatialPlannedOutcome? {
    val pairComplexity = spatialComplexityForPair(outgoingPolicy, incomingPolicy)
    if (pairComplexity == SpatialTransitionComplexity.NO_TRANSITION) return null
    val forceCrossfade = outgoingPolicy.forceCrossfadeFallback || incomingPolicy.forceCrossfadeFallback
    fun convert(stereoPlan: SmartAutoMixPlan): SpatialPlanConversion? =
        convertStereoPlanToPlaybackTimeline(
            plan = stereoPlan,
            outgoingPolicy = outgoingPolicy,
            incomingPolicy = incomingPolicy,
            outgoingExpectedStereoMs = outgoingExpectedStereoMs,
            outgoingActualMs = outgoingActualMs,
            incomingExpectedStereoMs = incomingExpectedStereoMs,
            incomingActualMs = incomingActualMs,
        )
    val candidate = CupertinoAutoMixBridge.fallbackPlan(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        allowUnknownIncoming = allowUnknownIncoming,
        allowLateStart = true,
        allowDeadAir = !forceCrossfade,
    )
    if (!outgoingPolicy.isSpatialized && !incomingPolicy.isSpatialized) {
        return candidate?.let { SpatialPlannedOutcome(it, it.plan, false, false) }
    }
    if (candidate != null &&
        spatialCandidateAllowedForPair(spatialCandidateKind(candidate.source), pairComplexity, forceCrossfade)
    ) {
        convert(candidate.plan)?.let { mapped ->
            return SpatialPlannedOutcome(candidate, mapped.plan, outgoingPolicy.isSpatialized, incomingPolicy.isSpatialized)
        }
    }
    // DeadAir (or candidate) failed spatial conversion: always try style 1 crossfade as a last
    // resort (FALLBACK_ONLY also allows FALLBACK_CROSSFADE), instead of returning no transition.
    val crossfade = CupertinoAutoMixBridge.fallbackPlan(
        outgoing = outgoing,
        incoming = incoming,
        catalog = catalog,
        currentOutgoingPositionMs = currentOutgoingPositionMs,
        allowUnknownIncoming = allowUnknownIncoming,
        allowLateStart = true,
        allowDeadAir = false,
    ) ?: return null
    convert(crossfade.plan)?.let { mapped ->
        return SpatialPlannedOutcome(crossfade, mapped.plan, outgoingPolicy.isSpatialized, incomingPolicy.isSpatialized)
    }
    return null
}
