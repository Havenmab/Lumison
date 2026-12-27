package dev.amautomix.automix.planner

import dev.amautomix.automix.model.Tonality
import dev.amautomix.automix.model.TonalityCompatibility
import dev.amautomix.automix.model.TonalityMode
import dev.amautomix.automix.model.TonalityRules
import dev.amautomix.automix.model.TonalityTonic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PolicyGatesTest {
    @Test
    fun tempoCompatibleChecksLowByteOnly() {
        assertFalse(tempoCompatible(252))
        assertFalse(tempoCompatible(0x100 or 252))
        for (ok in intOf(0, 1, 2, 128, 130, 251)) assertTrue(tempoCompatible(ok), "tag $ok")
        assertFalse(tempoCompatible(253))
        assertTrue(tempoCompatible(0x100 or 1))
    }

    private fun intOf(vararg values: Int): IntArray = values

    @Test
    fun timeSignatureCompatibleNullPassesOtherwiseEquals() {
        assertTrue(timeSignatureCompatible(null, 4L))
        assertTrue(timeSignatureCompatible(4L, null))
        assertTrue(timeSignatureCompatible(null, null))
        assertTrue(timeSignatureCompatible(4L, 4L))
        assertFalse(timeSignatureCompatible(4L, 3L))
    }

    @Test
    fun tempoPreGateEarlyReturnsNeverInvokeLambda() {
        val throwing: (Double, Double) -> Int = { _, _ -> throw AssertionError("lambda must not run") }
        assertNull(tempoPreGate(false, true, 1, 120.0, 120.0, throwing))
        assertNull(tempoPreGate(true, false, 1, 120.0, 120.0, throwing))
        assertEquals(true, tempoPreGate(true, true, 0, 120.0, 120.0, throwing))
        assertEquals(true, tempoPreGate(true, true, 2, 120.0, 120.0, throwing))
        assertEquals(true, tempoPreGate(true, true, 1, null, 120.0, throwing))
        assertEquals(true, tempoPreGate(true, true, 1, 120.0, null, throwing))

        assertEquals(true, PolicyGates.tempoPreGate(true, true, 1, 120.0, 120.0) { _, _ -> 1 })
        assertEquals(false, PolicyGates.tempoPreGate(true, true, 1, 120.0, 85.0) { _, _ -> 252 })
        // Default expanded relationship callback: 120 -> 85 is expanded-incompatible.
        assertEquals(false, PolicyGates.tempoPreGate(true, true, 1, 120.0, 85.0))
        assertEquals(true, PolicyGates.tempoPreGate(true, true, 1, 120.0, 120.0))
    }

    @Test
    fun acousticnessGateExactBoundariesNaNAndInfinity() {
        assertNull(PolicyGates.acousticnessGate(false, null))
        assertNull(PolicyGates.acousticnessGate(false, 0.9))
        assertEquals(true, PolicyGates.acousticnessGate(true, null))
        assertEquals(true, PolicyGates.acousticnessGate(true, 0.0))
        assertEquals(true, PolicyGates.acousticnessGate(true, 0.8499999999999999))
        assertEquals(false, PolicyGates.acousticnessGate(true, 0.85))
        assertEquals(false, PolicyGates.acousticnessGate(true, 0.9))
        assertEquals(false, PolicyGates.acousticnessGate(true, 1.0))
        assertEquals(true, PolicyGates.acousticnessGate(true, 1.0000000000000002))
        assertEquals(false, PolicyGates.acousticnessGate(true, Double.NaN))
        assertEquals(true, PolicyGates.acousticnessGate(true, Double.POSITIVE_INFINITY))
        assertEquals(true, PolicyGates.acousticnessGate(true, Double.NEGATIVE_INFINITY))
    }

    @Test
    fun danceabilityGateExactBoundariesNaNAndInfinity() {
        assertNull(PolicyGates.danceabilityGate(false, null))
        assertNull(PolicyGates.danceabilityGate(false, 0.1))
        assertEquals(true, PolicyGates.danceabilityGate(true, null))
        assertEquals(false, PolicyGates.danceabilityGate(true, 0.29999999999999993))
        assertEquals(true, PolicyGates.danceabilityGate(true, 0.3))
        assertEquals(true, PolicyGates.danceabilityGate(true, 1.0))
        assertEquals(false, PolicyGates.danceabilityGate(true, 1.0000000000000002))
        assertEquals(true, PolicyGates.danceabilityGate(true, Double.NaN))
        assertEquals(false, PolicyGates.danceabilityGate(true, Double.POSITIVE_INFINITY))
        assertEquals(false, PolicyGates.danceabilityGate(true, Double.NEGATIVE_INFINITY))
    }

    @Test
    fun conjunctionAndBeatPreferenceTriState() {
        assertEquals(false, conjunction(null, false, true))
        assertNull(conjunction(true, null, true))
        assertEquals(true, conjunction(true, true))

        val known = MusicPreferenceInput(true, 0.5, 0.5)
        val absent = MusicPreferenceInput(true, null, null)
        val acousticFail = MusicPreferenceInput(true, 0.9, 0.5)
        val acousticUnknown = MusicPreferenceInput(false, 0.9, 0.5)
        val danceFail = MusicPreferenceInput(true, 0.5, 0.1)
        assertEquals(true, beatPreference(known, known))
        assertEquals(true, beatPreference(absent, absent))
        assertNull(beatPreference(null, known))
        assertNull(beatPreference(known, null))
        assertNull(beatPreference(known, MusicPreferenceInput(false, null, null)))
        assertEquals(false, beatPreference(known, acousticFail))
        assertNull(beatPreference(known, acousticUnknown))
        assertEquals(false, beatPreference(danceFail, known))
        assertEquals(false, beatPreference(acousticFail, acousticUnknown)) // false beats null
    }

    @Test
    fun analysisPrerequisitesPerAlgorithm() {
        assertEquals(true, analysisPrerequisites(PolicyAlgorithm.BEAT_MATCHED, true, true, null, false, true))
        assertNull(analysisPrerequisites(PolicyAlgorithm.BEAT_MATCHED, true, null, true, true, true))
        assertEquals(false, analysisPrerequisites(PolicyAlgorithm.BEAT_MATCHED, true, false, true, true, true))

        assertNull(analysisPrerequisites(PolicyAlgorithm.SMART, true, true, true, null, true))
        assertEquals(true, analysisPrerequisites(PolicyAlgorithm.SMART, true, true, true, true, false))
        assertEquals(true, PolicyGates.analysisPrerequisites(PolicyAlgorithm.DEAD_AIR, null, false, true, false, null))
        assertEquals(false, PolicyGates.analysisPrerequisites(PolicyAlgorithm.DEAD_AIR, true, true, false, true, true))
        assertNull(PolicyGates.analysisPrerequisites(PolicyAlgorithm.DEAD_AIR, true, true, null, true, true))
        assertEquals(true, PolicyGates.analysisPrerequisites(PolicyAlgorithm.FALLBACK, false, false, null, false, false))
    }

    @Test
    fun styleNineEligibilityAndMelodicnessOutsideBoundaries() {
        assertTrue(melodicnessOutside(0.24999999999999997))
        assertTrue(melodicnessOutside(1.0000000000000002))
        assertFalse(melodicnessOutside(0.25))
        assertFalse(melodicnessOutside(1.0))
        assertFalse(melodicnessOutside(Double.NaN))
        assertFalse(melodicnessOutside(null))
        assertTrue(melodicnessOutside(Double.NEGATIVE_INFINITY))

        assertTrue(styleNineEligibility(2, null, null))
        assertFalse(styleNineEligibility(3, 0.25, 1.0))
        assertFalse(styleNineEligibility(3, Double.NaN, null))
        assertTrue(styleNineEligibility(3, 0.24, null))
        assertTrue(styleNineEligibility(3, null, 1.01))
        // Low byte mask on relationship.
        assertFalse(styleNineEligibility(0x103, 0.5, 0.5))
    }

    @Test
    fun core27TonalityEligibilityAbsentRejectsEvenWithMelodicnessWaiver() {
        // rel 0 = identical, 1 = similar, 2 = compatible, 3 = incompatible.
        assertTrue(eligibleStyle9_27(0, null, null))
        assertTrue(eligibleStyle9_27(2, null, null))
        assertFalse(eligibleStyle9_27(3, 0.5, 0.5))
        assertTrue(eligibleStyle9_27(3, 0.1, null))
        assertFalse(eligibleStyle9_27(3, 0.1, null, leadAbsent = true))
        assertFalse(eligibleStyle9_27(0, 0.1, 0.9, followAbsent = true))
        assertFalse(eligibleStyle9_27(null, 0.1, 0.1))

        assertTrue(eligibleStyle17_27(0, null, null))
        assertFalse(eligibleStyle17_27(1, 0.5, 0.5))
        assertFalse(eligibleStyle17_27(2, 0.5, 0.5))
        assertTrue(eligibleStyle17_27(3, 0.2, 0.5))
        assertFalse(eligibleStyle17_27(0, 0.2, 0.2, leadAbsent = true))

        assertEquals(0, tonalityTag27(null))
        assertEquals(0, tonalityTag27(3, 0.5, 0.5))
        assertEquals(0, tonalityTag27(0, 0.2, 0.2, leadAbsent = true))
        assertEquals(1, tonalityTag27(2, null, null)) // compatible key: style 9 yes, style 17 no
        // Upstream eligibleStyle17_27 passes literal 3 to styleNineEligibility, so melodicness
        // waiver on rel=3 waives BOTH style 9 and style 17 -> bits 1|2 = 3.
        assertEquals(3, tonalityTag27(3, 0.1, null))
        assertEquals(3, tonalityTag27(0, null, null)) // identical: both bits
        assertEquals(3, tonalityTag27(2, 1.5, 0.5)) // melodicness waiver gives both bits
        assertEquals(1, tonalityTag27(2, 0.5, 0.5)) // rel 2 is COMPATIBLE so style 9 passes

        // Verify TonalityRules.relationship enum level/ordinal mapping expected by Bridge.
        val cMaj = Tonality(TonalityTonic.C, TonalityMode.MAJOR)
        val aMin = Tonality(TonalityTonic.A, TonalityMode.MINOR)
        val gMaj = Tonality(TonalityTonic.G, TonalityMode.MAJOR)
        val fMaj = Tonality(TonalityTonic.F, TonalityMode.MAJOR)
        assertEquals(0, TonalityRules.relationship(cMaj, cMaj).level)
        assertEquals(TonalityCompatibility.SIMILAR, TonalityRules.relationship(cMaj, aMin))
        assertEquals(1, TonalityRules.relationship(cMaj, aMin).ordinal)
        assertEquals(2, TonalityRules.relationship(cMaj, gMaj).level)
        assertEquals(2, TonalityRules.relationship(cMaj, fMaj).level) // C-F is compatible fifth, level 2
        assertEquals(3, TonalityCompatibility.INCOMPATIBLE.level)
    }
}
