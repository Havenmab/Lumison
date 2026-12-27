package com.ljyh.mei.playback.automix

import com.ljyh.mei.playback.SpatialTransitionComplexity
import com.ljyh.mei.playback.selectSpatialAwareCupertinoDecision
import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.planner.FallbackStyle
import dev.amautomix.automix.planner.PlannerCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reproduces HappyCoaster's ~21s silent tail and verifies Gapless replaces style-1 crossfade. */
class GaplessFallbackPolicyTest {
    private val catalog: StyleCatalog by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("missing TransitionStyles.json")
        stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
    }

    private fun curveWithSilentTail(durationMs: Long, tailBelow30StartMs: Long): List<Double> {
        // Apple loudnessCurve is 2 Hz (0.5 s steps): last index 542 lands at 271.0 s for HappyCoaster.
        val count = (durationMs / 500.0).toInt()
        return List(count) { i -> if (i * 500L <= tailBelow30StartMs) -20.0 else -70.0 }
    }

    private fun track(durationMs: Long, curve: List<Double>) = CupertinoTrack(
        apple = com.ljyh.mei.source.apple.web.AppleAudioAnalysis(
            bpm = 120.0, beatsMs = longArrayOf(0, 500, 1000, 1500), barsMs = longArrayOf(0, 2000), loudnessCurve = curve,
        ),
        genreIds = setOf(14),
        durationMs = durationMs,
    )

    @Test
    fun happyCoasterTwentySecondSilentTailSelectsGaplessOverTwoSecondCrossfade() {
        // HappyCoaster: D = 272.458 s, loudnessCurve last >-30 dB at 251.0 s (~21.4 s before EOF).
        val out = track(272_458L, curveWithSilentTail(272_458L, 251_000L))
        val inc = track(200_000L, List(400) { -18.0 })
        val decision = CupertinoAutoMixBridge.fallbackPlan(out, inc, catalog)!!
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertEquals(0, decision.styleId)
        assertTrue("outgoingStartMs should be near 251s not 270.458s: " + decision.plan.outgoingStartMs,
            decision.plan.outgoingStartMs in 250_000L..252_500L)
        assertTrue("Gapless span should cover the ~21 s silent tail: " + decision.plan.durationMs,
            decision.plan.durationMs in 20_000L..23_000L)
        // Incoming plays at full gain from the start of the overlap (gaplessGainRamps incoming = 1->1).
        assertTrue(decision.plan.styleGains!!.points.first().incomingGain >= 0.99f)
        // Native 10 s window alone would start around ~262.4 s (leaving ~11 s silent solo).
        val native = FallbackStyle.deadAirRegions(out.apple!!.loudnessCurve.mapIndexed { i, v ->
            dev.amautomix.automix.model.LoudnessSample(v, i / 2.0)
        }, 272.458, inc.apple!!.loudnessCurve.mapIndexed { i, v ->
            dev.amautomix.automix.model.LoudnessSample(v, i / 2.0)
        }, 200.0)!!
        assertTrue(native.outgoing.start > 260.0)
    }

    @Test
    fun localCurveRescuesGaplessWhenAppleLoudnessCurveIsAbsent() {
        // Track with no Apple loudnessCurve but a local 50 fps curve with ~20 s silent tail.
        val outDurMs = 250_000L
        val localOut = (0 until 12_500).map { i -> dev.amautomix.automix.model.LoudnessSample(if (i * 20L < 230_000L) -18.0 else -65.0, i * 0.02) }
        val localIn = (0 until 8_000).map { i -> dev.amautomix.automix.model.LoudnessSample(-18.0, i * 0.02) }
        val out = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = outDurMs, localLoudness = localOut)
        val inc = CupertinoTrack(apple = null, genreIds = emptySet(), durationMs = 160_000L, localLoudness = localIn)
        val decision = CupertinoAutoMixBridge.fallbackPlan(out, inc, catalog)!!
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
        assertTrue("local curve tail cut start=" + decision.plan.outgoingStartMs,
            decision.plan.outgoingStartMs in 229_000L..232_000L)
        assertTrue("local curve tail span=" + decision.plan.durationMs,
            decision.plan.durationMs in 18_000L..22_000L)
    }

    @Test
    fun fallbackOnlySpatialTierAlsoPrefersGaplessWhenLoudnessAvailable() {
        val out = track(272_458L, curveWithSilentTail(272_458L, 251_000L))
        val inc = track(200_000L, List(400) { -18.0 })
        val decision = selectSpatialAwareCupertinoDecision(
            outgoing = out,
            incoming = inc,
            catalog = catalog,
            core = PlannerCore.CORE26,
            currentOutgoingPositionMs = 0L,
            pairComplexity = SpatialTransitionComplexity.FALLBACK_ONLY,
            forceCrossfade = false,
        )!!
        assertEquals(CupertinoAutoMixSource.FallbackDeadAir, decision.source)
    }
}
