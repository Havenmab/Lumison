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
}
