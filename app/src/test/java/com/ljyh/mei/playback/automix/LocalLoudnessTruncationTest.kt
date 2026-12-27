package com.ljyh.mei.playback.automix

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LocalLoudnessTruncationTest {
    @Test
    fun truncatedDecodeFarShortOfDurationHintIsNotCachedAndCanRetry() = runTest {
        var fullDecode = false
        val sr = 22_050
        val engine = LocalLoudnessEngine<String>(
            resolve = { mediaId -> mediaId },
            decode = { _, startMs, durationMs ->
                val actualMs = if (fullDecode) durationMs else minOf(durationMs, 8_000L)
                FloatArray((actualMs * sr / 1_000L).toInt()) { 0.5f }
            },
        )
        // Hint 120 s but decode stops at 8 s -> must not be cached as a song loudness curve.
        assertNull(engine.curve("song", 120_000L))
        assertNull(engine.cached("song"))
        fullDecode = true
        val good = engine.curve("song", 120_000L)
        assertNotNull(good)
        assertEquals(120_000L, good!!.durationMs)
        assertNotNull(engine.cached("song"))
        engine.close()
    }
}
