package com.ljyh.mei.source.apple.web

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplePartialAudioAnalysisTest {
    @Test
    fun loudnessCurveSurvivesMissingBeatsAndBpmLikeHappyCoaster() {
        val curve = (0 until 543).joinToString(",") { i -> if (i <= 502) "-20.0" else "-70.0" }
        val json = """
            {"fades":{"fadeIn":{"startInMilliseconds":0,"endInMilliseconds":4160},
                      "fadeOut":{"startInMilliseconds":248640,"endInMilliseconds":261440}},
             "loudness":{"main":{"value":-9.5}},
             "loudnessCurve":{"value":[$curve]},
             "vocalActivity":[{"startInMilliseconds":0,"endInMilliseconds":1000,"strength":"high"}]}
        """.trimIndent()
        val parsed = parseAudioAnalysisAttributes(JsonParser.parseString(json).asJsonObject)
        assertNotNull(parsed)
        parsed!!
        assertEquals(543, parsed.loudnessCurve.size)
        assertEquals(248_640L, parsed.fadeOutStartMs)
        assertEquals(261_440L, parsed.fadeOutEndMs)
        assertEquals(0.0, parsed.bpm, 1e-9)
        assertEquals(0, parsed.beatsMs.size)
    }

    @Test
    fun flexmlGridSuppliesBeatsAndTempoWhenAudioAnalysisOmitsThem() {
        val base = parseAudioAnalysisAttributes(JsonParser.parseString("""{"loudnessCurve":{"value":[-20,-21,-22,-23,-24,-25]}}""").asJsonObject)!!
        val flex = mutableListOf<AppleFlexEvent>()
        for (i in 0 until 16) flex.add(AppleFlexEvent(i * 0.5, if (i % 4 == 0) 1 else 0, 0.0))
        flex.add(AppleFlexEvent(0.0, 3, 0.0))
        val merged = base.copy(flexEvents = flex).withFlexBeatGridIfMissing()
        assertEquals(16, merged.beatsMs.size)
        assertEquals(4, merged.barsMs.size)
        assertEquals(120.0, merged.bpm, 0.05)
        assertEquals(6, merged.loudnessCurve.size)
    }

    @Test
    fun emptyShellIsRejectedAndBpmMedianIsRobust() {
        assertNull(parseAudioAnalysisAttributes(JsonParser.parseString("{}").asJsonObject))
        assertEquals(120.0, bpmFromBeatIntervalsMs(listOf(0, 500, 1000, 1500, 2000)), 1e-6)
    }

    @Test
    fun camelCaseVocalStrengthsDecodeCompleteMap() {
        val json = """
            {"loudness":{"main":{"value":-8.0}},
             "vocalActivity":[
               {"startInMilliseconds":0,"endInMilliseconds":1000,"strength":"veryLow"},
               {"startInMilliseconds":1000,"endInMilliseconds":2000,"strength":"veryHigh"},
               {"startInMilliseconds":2000,"endInMilliseconds":3000,"strength":"very-low"},
               {"startInMilliseconds":3000,"endInMilliseconds":4000,"strength":"very_high"}
             ]}
        """.trimIndent()
        val parsed = parseAudioAnalysisAttributes(JsonParser.parseString(json).asJsonObject)!!
        assertTrue(parsed.vocalMapResolved)
        assertEquals(listOf(0, 4, 0, 4), parsed.vocalActivity.map { it.strengthRank })
    }

    @Test
    fun partialInvalidVocalArrayIsDiscardedAsUnresolved() {
        val badStrength = """
            {"loudness":{"main":{"value":-8.0}},
             "vocalActivity":[
               {"startInMilliseconds":0,"endInMilliseconds":1000,"strength":"high"},
               {"startInMilliseconds":1000,"endInMilliseconds":2000,"strength":"loud"}
             ]}
        """.trimIndent()
        val badStrengthParsed = parseAudioAnalysisAttributes(JsonParser.parseString(badStrength).asJsonObject)!!
        assertEquals(false, badStrengthParsed.vocalMapResolved)
        assertTrue(badStrengthParsed.vocalActivity.isEmpty())

        val badTimes = """
            {"loudness":{"main":{"value":-8.0}},
             "vocalActivity":[
               {"startInMilliseconds":0,"endInMilliseconds":1000,"strength":"low"},
               {"startInMilliseconds":2000,"endInMilliseconds":2000,"strength":"low"}
             ]}
        """.trimIndent()
        val badTimesParsed = parseAudioAnalysisAttributes(JsonParser.parseString(badTimes).asJsonObject)!!
        assertEquals(false, badTimesParsed.vocalMapResolved)
        assertTrue(badTimesParsed.vocalActivity.isEmpty())
    }

    @Test
    fun absentVocalFieldIsUnresolvedNotEmptyMap() {
        val parsed = parseAudioAnalysisAttributes(
            JsonParser.parseString("""{"loudness":{"main":{"value":-8.0}}}""").asJsonObject,
        )!!
        assertEquals(false, parsed.vocalMapResolved)
        assertTrue(parsed.vocalActivity.isEmpty())
    }

    @Test
    fun vocalActivitiesFallbackDoesNotConcatenateWithVocalActivity() {
        val json = """
            {"loudness":{"main":{"value":-8.0}},
             "vocalActivity":[{"startInMilliseconds":0,"endInMilliseconds":1000,"strength":"medium"}],
             "vocalActivities":[
               {"startInMilliseconds":1000,"endInMilliseconds":2000,"strength":"high"},
               {"startInMilliseconds":2000,"endInMilliseconds":3000,"strength":"invalid"}
             ]}
        """.trimIndent()
        val parsed = parseAudioAnalysisAttributes(JsonParser.parseString(json).asJsonObject)!!
        assertTrue(parsed.vocalMapResolved)
        assertEquals(1, parsed.vocalActivity.size)
        assertEquals(2, parsed.vocalActivity[0].strengthRank)
    }
}
