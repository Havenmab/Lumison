package dev.amautomix.automix.planner

/** CORE27 tonalityTag bitmask values (TahoePlanner27.TONALITY_*). */
const val TONALITY_NONE: Int = 0
const val TONALITY_STYLE9_COMPATIBLE: Int = 1
const val TONALITY_STYLE17_IDENTICAL: Int = 2

/**
 * Policy pre-gates and musical qualification ports:
 *  - TahoeBeatCompatibility (tempoCompatible, timeSignatureCompatible, tempoPreGate)
 *  - TahoePolicyQualification (acousticnessGate, danceabilityGate, conjunction, analysisPrerequisites)
 *  - TahoeMusicalInput / TahoeClassificationOverlap (beatPreference, styleNineEligibility and
 *    the CORE27 absent-key-inflexible Style 9 / Style 17 eligibility + bitmask tag).
 */
object PolicyGates {
    const val TEMPO_INCOMPATIBLE: Int = 252

    fun tempoCompatible(rel: Int): Boolean = (rel and 0xFF) <= 0xFB

    fun timeSignatureCompatible(outgoing: Long?, incoming: Long?): Boolean =
        outgoing == null || incoming == null || outgoing == incoming

    /**
     * TahoeBeatCompatibility.tempoPreGate:
     *  - either tempo unobserved -> null (UNKNOWN);
     *  - leadSegmentCount != 1 or either first BPM null -> true WITHOUT invoking lambda;
     *  - otherwise tempoCompatible on expanded (0.287) relationship tag.
     */
    fun tempoPreGate(
        leadObserved: Boolean,
        followObserved: Boolean,
        leadSegmentCount: Int,
        leadFirstBpm: Double?,
        followFirstBpm: Double?,
        expandedRelationship: (Double, Double) -> Int = { lead, follow ->
            NaturalLogTempoCompatibility().relationshipTag(lead, follow, TempoGateMode.EXPANDED)
        },
    ): Boolean? {
        if (!leadObserved || !followObserved) return null
        if (leadSegmentCount != 1 || leadFirstBpm == null || followFirstBpm == null) return true
        return tempoCompatible(expandedRelationship(leadFirstBpm, followFirstBpm))
    }

    /** Absent passes; inclusive [0.85, 1.0] rejects; NaN rejects; +/-Inf pass. */
    fun acousticnessGate(known: Boolean, value: Double?): Boolean? {
        if (!known) return null
        if (value == null) return true
        return value > 1.0 || value < 0.85
    }

    /** Absent passes; [0.3, 1.0] passes; NaN passes (unordered comparisons); +/-Inf fail. */
    fun danceabilityGate(known: Boolean, value: Double?): Boolean? {
        if (!known) return null
        if (value == null) return true
        return !(value < 0.3) && !(value > 1.0)
    }

    /** Tri-state AND: any false -> false; else any null -> null; else true. */
    fun conjunction(vararg inputs: Boolean?): Boolean? = conjunction(inputs.asList())

    fun conjunction(inputs: List<Boolean?>): Boolean? {
        var unknown = false
        for (input in inputs) {
            if (input == false) return false
            if (input == null) unknown = true
        }
        return if (unknown) null else true
    }

    /** Four-component beatPreference over two present music scalar records (null music -> null). */
    fun beatPreference(lead: MusicPreferenceInput?, follow: MusicPreferenceInput?): Boolean? {
        if (lead == null || follow == null) return null
        return conjunction(
            acousticnessGate(lead.acousticnessKnown, lead.acousticness),
            danceabilityGate(lead.danceabilityKnown, lead.danceability),
            acousticnessGate(follow.acousticnessKnown, follow.acousticness),
            danceabilityGate(follow.danceabilityKnown, follow.danceability),
        )
    }

    fun beatPreference(
        leadKnown: Boolean,
        leadAcoustic: Double?,
        leadDance: Double?,
        followKnown: Boolean,
        followAcoustic: Double?,
        followDance: Double?,
    ): Boolean? = conjunction(
        acousticnessGate(leadKnown, leadAcoustic),
        danceabilityGate(leadKnown, leadDance),
        acousticnessGate(followKnown, followAcoustic),
        danceabilityGate(followKnown, followDance),
    )

    fun analysisPrerequisites(
        algorithm: PolicyAlgorithm,
        leadStructure: Boolean?,
        followStructure: Boolean?,
        leadLoudness: Boolean?,
        followLoudness: Boolean?,
        beatSpecific: Boolean?,
    ): Boolean? = when (algorithm) {
        PolicyAlgorithm.BEAT_MATCHED -> conjunction(leadStructure, followStructure, beatSpecific)
        PolicyAlgorithm.SMART -> conjunction(leadStructure, followStructure, leadLoudness, followLoudness)
        PolicyAlgorithm.DEAD_AIR -> leadLoudness
        PolicyAlgorithm.FALLBACK -> true
    }

    fun melodicnessOutside(value: Double?): Boolean =
        value != null && (value < 0.25 || value > 1.0)

    /** TahoeClassificationOverlap.styleNineEligibility (relationship masked to low byte). */
    fun styleNineEligibility(relationship: Int, melL: Double?, melF: Double?): Boolean =
        (relationship and 0xFF) != 3 || melodicnessOutside(melL) || melodicnessOutside(melF)

    fun styleNineEligibility27(relationship: Int, melL: Double?, melF: Double?): Boolean =
        styleNineEligibility(relationship, melL, melF)

    /**
     * CORE27 eligibleStyle9_27: null/unresolved relationship or either absent tonality -> false
     * (no melodicness waiver for absent key); otherwise styleNineEligibility.
     */
    fun eligibleStyle9_27(
        relationship: Int?,
        melL: Double? = null,
        melF: Double? = null,
        leadAbsent: Boolean = false,
        followAbsent: Boolean = false,
    ): Boolean {
        if (relationship == null || leadAbsent || followAbsent) return false
        return styleNineEligibility(relationship, melL, melF)
    }

    /** CORE27 eligibleStyle17_27: absent/unresolved -> false; else rel == 0 or melodicness outside. */
    fun eligibleStyle17_27(
        relationship: Int?,
        melL: Double? = null,
        melF: Double? = null,
        leadAbsent: Boolean = false,
        followAbsent: Boolean = false,
    ): Boolean {
        if (relationship == null || leadAbsent || followAbsent) return false
        return relationship == 0 || styleNineEligibility(3, melL, melF)
    }

    /**
     * CORE27 bitmask tonality tag: bit0(1) = eligibleStyle9_27, bit1(2) = eligibleStyle17_27.
     *
     * Bridge mapping: pass TonalityRules.relationship(lead, follow).level (IDENTICAL=0,
     * SIMILAR=1, COMPATIBLE=2, INCOMPATIBLE=3, matching ordinal); leadAbsent/followAbsent = true
     * when the key optional is absent (packed tonality 0x0300); pass relationship = null when
     * either music model is missing or its key string is unparseable (yields tag 0). Because
     * style17Ok implies style9Ok, computed tags are 0, 1 or 3 (tests may pass 2 directly).
     */
    fun tonalityTag27(
        relationship: Int?,
        melL: Double? = null,
        melF: Double? = null,
        leadAbsent: Boolean = false,
        followAbsent: Boolean = false,
    ): Int {
        val style9Ok = eligibleStyle9_27(relationship, melL, melF, leadAbsent, followAbsent)
        val style17Ok = eligibleStyle17_27(relationship, melL, melF, leadAbsent, followAbsent)
        return (if (style9Ok) TONALITY_STYLE9_COMPATIBLE else 0) or
            (if (style17Ok) TONALITY_STYLE17_IDENTICAL else 0)
    }
}

/** Scalar beat-preference input for one track's music analysis (separate per-field known flags). */
data class MusicPreferenceInput(
    val known: Boolean,
    val acousticness: Double? = null,
    val danceability: Double? = null,
    val acousticnessKnown: Boolean = known,
    val danceabilityKnown: Boolean = known,
)

// Top-level convenience wrappers matching the standalone upstream static names.
fun tempoCompatible(rel: Int): Boolean = PolicyGates.tempoCompatible(rel)
fun timeSignatureCompatible(out: Long?, input: Long?): Boolean =
    PolicyGates.timeSignatureCompatible(out, input)
fun tempoPreGate(
    leadObserved: Boolean,
    followObserved: Boolean,
    leadSegmentCount: Int,
    leadFirstBpm: Double?,
    followFirstBpm: Double?,
    expandedRelationship: (Double, Double) -> Int = { lead, follow ->
        NaturalLogTempoCompatibility().relationshipTag(lead, follow, TempoGateMode.EXPANDED)
    },
): Boolean? = PolicyGates.tempoPreGate(
    leadObserved, followObserved, leadSegmentCount, leadFirstBpm, followFirstBpm, expandedRelationship
)
fun acousticnessGate(known: Boolean, value: Double?): Boolean? = PolicyGates.acousticnessGate(known, value)
fun danceabilityGate(known: Boolean, value: Double?): Boolean? = PolicyGates.danceabilityGate(known, value)
fun conjunction(vararg inputs: Boolean?): Boolean? = PolicyGates.conjunction(*inputs)
fun beatPreference(lead: MusicPreferenceInput?, follow: MusicPreferenceInput?): Boolean? =
    PolicyGates.beatPreference(lead, follow)
fun analysisPrerequisites(
    algorithm: PolicyAlgorithm,
    leadStructure: Boolean?,
    followStructure: Boolean?,
    leadLoudness: Boolean?,
    followLoudness: Boolean?,
    beatSpecific: Boolean?,
): Boolean? = PolicyGates.analysisPrerequisites(
    algorithm, leadStructure, followStructure, leadLoudness, followLoudness, beatSpecific
)
fun melodicnessOutside(value: Double?): Boolean = PolicyGates.melodicnessOutside(value)
fun styleNineEligibility(relationship: Int, melL: Double?, melF: Double?): Boolean =
    PolicyGates.styleNineEligibility(relationship, melL, melF)
fun eligibleStyle9_27(
    relationship: Int?,
    melL: Double? = null,
    melF: Double? = null,
    leadAbsent: Boolean = false,
    followAbsent: Boolean = false,
): Boolean = PolicyGates.eligibleStyle9_27(relationship, melL, melF, leadAbsent, followAbsent)
fun eligibleStyle17_27(
    relationship: Int?,
    melL: Double? = null,
    melF: Double? = null,
    leadAbsent: Boolean = false,
    followAbsent: Boolean = false,
): Boolean = PolicyGates.eligibleStyle17_27(relationship, melL, melF, leadAbsent, followAbsent)
fun tonalityTag27(
    relationship: Int?,
    melL: Double? = null,
    melF: Double? = null,
    leadAbsent: Boolean = false,
    followAbsent: Boolean = false,
): Int = PolicyGates.tonalityTag27(relationship, melL, melF, leadAbsent, followAbsent)
