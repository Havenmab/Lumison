package dev.amautomix.automix.planner

/**
 * Candidate scoring, re-derived from the iOS 27.2.1 binary (dig-scoring.md), with two cores:
 *
 * [PlannerCore.CORE26] (default here, to keep the 25G83 tests intact):
 *   Binary shape (0x2c0b65adc, shared by 14 call sites):
 *     score = base(styleId) * prod(factors) ; if score > 0 then score += 0.001 * overlap
 *
 *   base table (instruction-level evidence; per strategy family):
 *     BM: 8 -> 10.0, 9 -> 15.0, 12 -> 10.0  (am_apple_style8/9/12_score)
 *     Hiphop: 15, 18 -> 100.0      Pop: 16, 20 -> 50.0
 *     Dance: 17 -> 75.0, 19 -> 17.0
 *     else -> 0.0  (dig-scoring.md §7: styles 0-7,10,11,13,14,21+ are not scored
 *                   by this beat-matched scorer; 10.0/1.0 are strategy-level
 *                   bases of other strategies, not per-style fallbacks)
 *
 *   Factor lists (counts confirmed by __const 0x2c0bed580 = 6 and 0x2c0bebf70 = 4):
 *     style 8  (4): tempo, vocals, barRatio, loudness
 *     style 9  (6): tempo, tonalityCompat, matched_bars>7, vocalCrossing(0 if true),
 *                    vocals, loudness  (dig-scoring.md §8/§10)
 *     style 12 (4): dual-tempo, _, vocals, loudness
 *     style 17 (4): tempo, tonality(0/1), vocals, loudness   <- env-gated set
 *     style 19 (4): tempo, _, vocals, loudness(ignored in this model)
 *     Other styles fall back to the legacy [vocals, loudness] shape.
 *
 * [PlannerCore.CORE27] (macOS 26B131 / TahoePlanner27.scoreStyle27):
 *   exact branch port in [score27] (8 barFactor*20, 9 base 50 with crossing/vocal-map gates,
 *   12 base 20, 16/20 base 50 with >-15dB and offset ratio, 15/18 base 100*barFactor,
 *   17 base 75, 19 base 17). Tonality bitmask: bit0 for 9, bit1 for 17.
 */
class Scorer(
    private val tonality: TonalityGate = TonalityGate.REQUIRE_POSITIVE,
    // dig-scoring.md §8.2 (task-17): style 9's first factor is F2 tonality
    // compatibility (0/1, multiplicative); style 17 early-returns 0. Style 8/12
    // have no tonality constraint. CORE26 applies these as multiplicative factors;
    // CORE27 applies the same 9/17 tonality gate before the 26B131 formula.
    private val tonalityGatedStyles: Set<Int> = setOf(9, 17),
    val core: PlannerCore = PlannerCore.CORE26
) {
    fun baseOf(styleId: Int): Double = when (styleId) {
        // And-Mix apple-schedule/tempo_relationship.c (25G83): 10.0 / 15.0 / 10.0.
        // 26B131 TahoePlanner27.scoreStyle27: 8/12 -> 20.0, 9 -> 50.0.
        8, 12 -> if (core == PlannerCore.CORE27) 20.0 else 10.0
        9 -> if (core == PlannerCore.CORE27) 50.0 else 15.0
        17 -> 75.0
        19 -> 17.0
        15, 18 -> 100.0
        // 26B131 scoreStyle27 Pop 16/20 branch base = 50.0 (TahoePlanner27.java:649).
        16, 20 -> 50.0
        else -> 0.0
    }

    /**
     * Style 8/12 bar-ratio factor: (adjustedBeats / 4) / targetBars where
     * adjustedBeats = beats * k, k = {0: 0.5, 1: 1.0, 2: 2.0} from the
     * three-state relationship; targetBars defaults to 8 when unspecified.
     */
    fun barFactor(beats: Int, targetBars: Int = 8, relationship: Int = 1): Double {
        val k = when (relationship) {
            0 -> 0.5
            1 -> 1.0
            2 -> 2.0
            else -> 1.0
        }
        return (beats * k / 4.0) / targetBars
    }

    /**
     * am_apple_candidate_bars: incoming bars scaled by the three-state relationship
     * (0 = half, 1 = same, 2 = double), bar_count = scaled incoming bars, and
     * matchingEightBars = min(outgoing, scaled incoming) >= 8.
     */
    fun candidateBars(outgoingBars: Int, incomingBars: Int, relationship: Int): BarCompatibility {
        val adjusted = when (relationship) {
            0 -> incomingBars / 2
            2 -> incomingBars * 2
            else -> incomingBars
        }
        val matching = minOf(outgoingBars, adjusted)
        val ratio = if (outgoingBars > 0 && adjusted > 0) adjusted.toDouble() / outgoingBars else 0.0
        return BarCompatibility(
            matchingEightBars = matching >= 8,
            scaledRatio = ratio,
            barCount = adjusted,
        )
    }

    /** Mirrors 0x2c0b65adc: base * prod(factors); +0.001*overlap only when positive. */
    fun combine(styleId: Int, factors: DoubleArray, endpointDifference: Double): Double {
        var value = baseOf(styleId)
        for (factor in factors) value *= factor
        return if (value > 0.0) value + 0.001 * endpointDifference else value
    }

    fun score(
        styleId: Int,
        leadingVocals: Boolean,
        trailingLoudnessRatio: Double?,
        endpointDifference: Double,
        tonalityTag: Int,
        musicEligible: Boolean = tonality.isCompatible(tonalityTag),
        tempoCompatible: Boolean = true,
        matchedBars: Int? = null,
        crossing: Boolean = false,
        barRatio: Double = 1.0,
        barCount: Int? = null,
        // CORE27 scoreStyle27 inputs (ignored by CORE26):
        outBars: Int = 8,
        scaledInBars: Int = 8,
        reqBars: Int = 8,
        offsetTrailingLoudnessRatio: Double? = trailingLoudnessRatio,
        hasLeadLoudnessMap: Boolean = false,
        outgoingMeanLoudness: Double? = null,
        vocalMapsResolved: Boolean = true,
    ): Double {
        if (core == PlannerCore.CORE27) {
            return score27(
                styleId = styleId,
                leadingVocals = leadingVocals,
                trailingLoudnessRatio = trailingLoudnessRatio,
                endpointDifference = endpointDifference,
                tonalityTag = tonalityTag,
                matchedBars = matchedBars ?: 8,
                crossing = crossing,
                outBars = outBars,
                scaledInBars = scaledInBars,
                reqBars = reqBars,
                offsetTrailingLoudnessRatio = offsetTrailingLoudnessRatio,
                hasLeadLoudnessMap = hasLeadLoudnessMap,
                outgoingMeanLoudness = outgoingMeanLoudness,
                vocalMapsResolved = vocalMapsResolved,
            )
        }
        val loudness = if (trailingLoudnessRatio != null && trailingLoudnessRatio.isFinite()) {
            trailingLoudnessRatio
        } else {
            1.0
        }
        val vocals = if (leadingVocals) 0.75 else 1.0
        if (styleId == 9) {
            if (!musicEligible) return 0.0
        } else if (styleId in tonalityGatedStyles && !tonality.isCompatible(tonalityTag)) {
            return 0.0
        }
        val tempo = if (tempoCompatible) 1.0 else 0.0
        val bars = if (barCount != null) barCount / 8.0 else barRatio
        val factors: DoubleArray = when (styleId) {
            8 -> doubleArrayOf(tempo, vocals, bars, loudness)
            9 -> doubleArrayOf(
                tempo,
                1.0,
                if ((matchedBars ?: 8) > 7) 1.0 else 0.0,
                if (crossing) 0.0 else 1.0,
                vocals,
                loudness
            )
            12 -> doubleArrayOf(tempo, if ((matchedBars ?: 8) > 7) 1.0 else 0.0, vocals, loudness)
            17 -> doubleArrayOf(tempo, 1.0, vocals, loudness)
            19 -> doubleArrayOf(tempo, 1.0, vocals, 1.0)
            else -> doubleArrayOf(vocals, loudness)
        }
        return combine(styleId, factors, endpointDifference)
    }

    /**
     * Exact port of TahoePlanner27.scoreStyle27 (TahoePlanner27.java:586-676).
     *
     * - tonalityTag is a bitmask: style 9 requires (tag and 1) != 0; style 17 requires (tag and 2) != 0.
     * - [trailingLoudnessRatio] is the offset-0 ratio (used by 8, 9, 12, 17); [offsetTrailingLoudnessRatio]
     *   is the ratio computed on the shifted window incomingShift * -0.25 (used by 15, 16, 18, 20).
     * - [outgoingMeanLoudness] is the closed-interval outgoing mean when [hasLeadLoudnessMap] is true.
     */
    fun score27(
        styleId: Int,
        leadingVocals: Boolean,
        trailingLoudnessRatio: Double?,
        endpointDifference: Double,
        tonalityTag: Int,
        matchedBars: Int = 8,
        crossing: Boolean = false,
        outBars: Int = 8,
        scaledInBars: Int = 8,
        reqBars: Int = 8,
        offsetTrailingLoudnessRatio: Double? = trailingLoudnessRatio,
        hasLeadLoudnessMap: Boolean = false,
        outgoingMeanLoudness: Double? = null,
        vocalMapsResolved: Boolean = true,
    ): Double {
        if (styleId == 9 && (tonalityTag and 1) == 0) return 0.0
        if (styleId == 17 && (tonalityTag and 2) == 0) return 0.0
        val ratio = trailingLoudnessRatio ?: Double.NaN
        val offsetRatio = offsetTrailingLoudnessRatio ?: Double.NaN
        return when (styleId) {
            8 -> {
                val barFactor = if (reqBars > 0) scaledInBars.toDouble() / reqBars else 0.0
                if (!(barFactor > 0.0)) return 0.0
                combine27(20.0 * barFactor, leadingVocals, ratio, endpointDifference)
            }
            9 -> {
                if (matchedBars < 8 || !vocalMapsResolved) return 0.0
                if (crossing) return 0.0
                combine27(50.0, leadingVocals, ratio, endpointDifference)
            }
            12 -> {
                if (matchedBars < 8) return 0.0
                combine27(20.0, leadingVocals, ratio, endpointDifference)
            }
            16, 20 -> {
                if (outBars != reqBars || outBars <= 0 || scaledInBars.toDouble() / outBars < 0.75) {
                    return 0.0
                }
                if (hasLeadLoudnessMap &&
                    (outgoingMeanLoudness == null || !outgoingMeanLoudness.isFinite() || !(outgoingMeanLoudness > -15.0))
                ) {
                    return 0.0
                }
                combine27(50.0, leadingVocals, offsetRatio, endpointDifference)
            }
            17 -> {
                if (matchedBars < 8) return 0.0
                combine27(75.0, false, ratio, endpointDifference)
            }
            19 -> {
                if (matchedBars < 8) return 0.0
                combine27(17.0, leadingVocals, Double.NaN, endpointDifference)
            }
            15, 18 -> {
                if (outBars <= 0 || reqBars <= 0 || scaledInBars.toDouble() / outBars < 0.75) {
                    return 0.0
                }
                val barFactor = scaledInBars.toDouble() / reqBars
                if (!(barFactor > 0.0)) return 0.0
                combine27(100.0 * barFactor, leadingVocals, offsetRatio, endpointDifference)
            }
            else -> 0.0
        }
    }

    private fun combine27(
        base: Double,
        leadingVocals: Boolean,
        loudnessRatio: Double,
        endpointDifference: Double
    ): Double {
        val product = base *
            (if (leadingVocals) 0.75 else 1.0) *
            (if (loudnessRatio.isFinite()) loudnessRatio else 1.0)
        return if (product > 0.0) product + 0.001 * endpointDifference else product
    }
}

/** am_apple_candidate_bars result: scaled incoming bar count and the 8-bar match flag. */
data class BarCompatibility(
    val matchingEightBars: Boolean,
    val scaledRatio: Double,
    val barCount: Int
)
