package com.ljyh.mei.playback.automix

import dev.amautomix.automix.catalog.StyleCatalog
import dev.amautomix.automix.planner.PlannerCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * CORE26 beat-matched plans must convert the catalog's placeholder ts_rate endpoints
 * (1->2 out, 2->1 in) into real BPM-matched rates via a shared beat schedule, never literal 2x.
 */
class Core26RateScheduleTest {
    private val catalog: StyleCatalog by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("automix/TransitionStyles.json")
            ?: error("test resource automix/TransitionStyles.json is missing")
        stream.bufferedReader(Charsets.UTF_8).use { StyleCatalog.parse(it.readText()) }
    }

    private fun track(durationMs: Long, bpm: Double, genres: Set<Int> = setOf(14)): CupertinoTrack {
        val beatStepMs = 60_000.0 / bpm
        val beats = (0 until (durationMs / beatStepMs).toInt()).map { (it * beatStepMs).toLong() }
        val bars = (0 until (durationMs / (beatStepMs * 4)).toInt()).map { (it * beatStepMs * 4).toLong() }
        val flex = beats.map { ms ->
            val barIdx = bars.indexOfFirst { abs(it - ms) <= 2L }
            com.ljyh.mei.source.apple.web.AppleFlexEvent(
                time = ms / 1000.0,
                scale = when {
                    barIdx < 0 -> 0
                    barIdx % 8 == 0 -> 3
                    else -> 1
                },
            )
        }
        return CupertinoTrack(
            apple = com.ljyh.mei.source.apple.web.AppleAudioAnalysis(
                bpm = bpm,
                bpmBeginning = bpm,
                bpmEnding = bpm,
                beatsMs = beats.toLongArray(),
                barsMs = bars.toLongArray(),
                key = "D minor",
                flexEvents = flex,
            ),
            genreIds = genres,
            durationMs = durationMs,
        )
    }

    @Test
    fun core26BeatMatchedPlansNeverEmitCatalogTwoXEndpoints() {
        var nonUnityPlans = 0
        for ((outBpm, inBpm) in listOf(120.0 to 120.0, 120.0 to 123.0, 123.0 to 120.0, 118.0 to 122.0)) {
            val decision = CupertinoAutoMixBridge.plan(
                outgoing = track(120_000L, outBpm),
                incoming = track(100_000L, inBpm),
                catalog = catalog,
                core = PlannerCore.CORE26,
            )
            assertNotNull("CORE26 should plan $outBpm -> $inBpm", decision)
            decision!!
            assertTrue("CORE26 style must stay in 8/9/12, got " + decision.styleId, decision.styleId in setOf(8, 9, 12))
            val plan = decision.plan
            // For close tempos real BPM ratios are near 1x (well below 2x).
            assertTrue("outgoingEndRate=" + plan.outgoingEndRate, plan.outgoingEndRate > 0.75f && plan.outgoingEndRate < 1.3f)
            assertTrue("incomingStartRate=" + plan.incomingStartRate, plan.incomingStartRate > 0.75f && plan.incomingStartRate < 1.3f)
            if (abs(plan.outgoingEndRate - 1f) > 0.005f) nonUnityPlans++

            val outLane = plan.outgoingRateLane
            val inLane = plan.incomingRateLane
            assertNotNull(outLane)
            assertNotNull(inLane)
            outLane!!
            inLane!!
            assertTrue(outLane.steps.isNotEmpty() && inLane.steps.isNotEmpty())
            assertTrue(outLane.steps.all { it.rate > 0.6f && it.rate < 1.4f })
            assertTrue(inLane.steps.all { it.rate > 0.6f && it.rate < 1.4f })

            // Shared wall-clock transition bounds (enables controller's shared progress clock).
            val lastOutT = outLane.steps.last().transitionEndSec
            val lastInT = inLane.steps.last().transitionEndSec
            assertTrue("lane transition bounds must be finite: " + lastOutT, lastOutT.isFinite())
            assertTrue("lane transition bounds must be finite: " + lastInT, lastInT.isFinite())
            assertEquals(lastOutT, lastInT, 1e-6)
            assertEquals(plan.durationMs / 1000.0, lastOutT, 0.01)
            assertEquals(0.0, outLane.steps.first().transitionStartSec, 1e-6)

            // Incoming settles at unity (incoming's own natural tempo) at handoff.
            assertEquals(1.0, inLane.steps.last().rate.toDouble(), 0.04)

            // Controller rate sampler resolves finite rates inside both lanes.
            val outStartSec = plan.outgoingStartMs / 1000.0 + 0.5
            val inStartSec = plan.incomingStartMs / 1000.0 + 0.5
            val rOut = outLane.steps.first { outStartSec >= it.songStartSec && outStartSec < it.songEndSec }.rate
            val rIn = inLane.steps.first { inStartSec >= it.songStartSec && inStartSec < it.songEndSec }.rate
            assertTrue(rOut in 0.6f..1.4f)
            assertTrue(rIn in 0.6f..1.4f)
            assertTrue(outLane.steps.all { it.transitionStartSec.isFinite() && it.transitionEndSec.isFinite() })
            assertTrue(inLane.steps.all { it.transitionStartSec.isFinite() && it.transitionEndSec.isFinite() })
        }
        assertTrue("expected several non-unity BPM-matched ratios", nonUnityPlans >= 3)
    }

    @Test
    fun core26EqualTempoPairStaysNearUnityNotTwoX() {
        val decision = CupertinoAutoMixBridge.plan(
            outgoing = track(120_000L, 120.0),
            incoming = track(100_000L, 120.0),
            catalog = catalog,
            core = PlannerCore.CORE26,
        )!!
        val plan = decision.plan
        assertEquals(1.0, plan.outgoingEndRate.toDouble(), 0.03)
        assertEquals(1.0, plan.incomingStartRate.toDouble(), 0.03)
        assertTrue(plan.outgoingRateLane!!.steps.all { abs(it.rate - 1f) < 0.03f })
        assertTrue(plan.incomingRateLane!!.steps.all { abs(it.rate - 1f) < 0.03f })
    }

    @Test
    fun core26PlanWithFallbackAndCore27BehaviorRemainConsistent() {
        // planWithFallback forwards core to plan: CORE26 still never leaks 2.0 into beat-matched lanes.
        val decision = CupertinoAutoMixBridge.planWithFallback(
            outgoing = track(120_000L, 120.0),
            incoming = track(100_000L, 122.0),
            catalog = catalog,
            core = PlannerCore.CORE26,
        )!!
        if (decision.styleId in setOf(8, 9, 12)) {
            assertTrue(decision.plan.outgoingEndRate in 0.7f..1.3f)
            assertTrue(decision.plan.incomingStartRate in 0.7f..1.3f)
            assertTrue(decision.plan.outgoingRateLane!!.steps.all { it.rate < 1.4f })
            assertTrue(decision.plan.incomingRateLane!!.steps.all { it.rate < 1.4f })
        }
    }
@Test
    fun core26HalfAndDoubleTempoRelationshipsNeverUseLiteralTwoX() {
        var sawHalf = false
        var sawDouble = false
        for ((outBpm, inBpm) in listOf(120.0 to 62.0, 62.0 to 120.0, 120.0 to 240.0, 120.0 to 64.0)) {
            val decision = CupertinoAutoMixBridge.plan(
                outgoing = track(150_000L, outBpm),
                incoming = track(120_000L, inBpm),
                catalog = catalog,
                core = PlannerCore.CORE26,
            )
            assertNotNull(decision)
            decision!!
            if (decision.relationship < 1.0) sawHalf = true
            if (decision.relationship > 1.0) sawDouble = true
            val plan = decision.plan
            // Placeholder path emitted literal 2.0 here; half/double beat-aligned ratios stay ~1x.
            assertTrue("outEnd=" + plan.outgoingEndRate, plan.outgoingEndRate > 0.75f && plan.outgoingEndRate < 1.35f)
            assertTrue("inStart=" + plan.incomingStartRate, plan.incomingStartRate > 0.75f && plan.incomingStartRate < 1.35f)
            val outLane = plan.outgoingRateLane!!
            val inLane = plan.incomingRateLane!!
            assertTrue(outLane.steps.all { it.rate > 0.6f && it.rate < 1.4f })
            assertTrue(inLane.steps.all { it.rate > 0.6f && it.rate < 1.4f })
            assertEquals(outLane.steps.last().transitionEndSec, inLane.steps.last().transitionEndSec, 1e-6)
            assertEquals(plan.durationMs / 1000.0, outLane.steps.last().transitionEndSec, 0.01)
            assertEquals(1.0, inLane.steps.last().rate.toDouble(), 0.04)
        }
        assertTrue("expected both half-time and double-time relationships exercised", sawHalf && sawDouble)
    }
}
