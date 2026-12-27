package dev.amautomix.automix.planner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SelectorTest {
    private data class Weighted(
        override val score: Double,
        val id: String,
        override val tieStyleId: Int = 0
    ) : WeightedCandidate

    @Test
    fun djb2KnownVectors() {
        assertEquals(5381L, Selector.djb2(""))
        assertEquals(177670L, Selector.djb2("a"))
        assertEquals(193485963L, Selector.djb2("abc"))
    }

    @Test
    fun pairSelectorSeedConcatenatesRoundedMilliseconds() {
        assertEquals(8243770299672670536L, Selector.pairSelectorSeed(10.0, 20.0))
        assertEquals(Selector.djb2("1000020000"), Selector.pairSelectorSeed(10.0, 20.0))
    }

    @Test
    fun zeroDrawPicksHighestScore() {
        val candidates = listOf(Weighted(50.0, "low"), Weighted(100.0, "high"))
        assertEquals("high", Selector.select(0L, candidates)?.id)
        assertEquals("high", Selector.select(5L, candidates)?.id)
    }

    @Test
    fun drawWalksTruncatedMillipointsInDescendingOrder() {
        val candidates = listOf(Weighted(100.0, "high"), Weighted(50.0, "low"))
        // weights 100000 + 50000 = 150000; draw 149999 lands in the second bucket
        assertEquals("low", Selector.select(149999L, candidates)?.id)
        assertEquals("high", Selector.select(99999L, candidates)?.id)
    }

    @Test
    fun equalScoresKeepInsertionOrder() {
        val candidates = listOf(Weighted(10.0, "first"), Weighted(10.0, "second"))
        assertEquals("first", Selector.select(0L, candidates)?.id)
        assertEquals("second", Selector.select(19999L, candidates)?.id)
    }

    @Test
    fun equalScoresTieBreakByStyleIdAscending() {
        // Core27Check D4-06: style 15 beats style 18 on an exact 50.0 tie regardless of input order.
        val tie18 = PlannedTransition(
            family = StrategyFamily.BEAT_MATCHED_HIPHOP, styleId = 18, styleName = "s18",
            score = 50.0, outgoing = Candidate(0, 4, 0.0, 8.0), incoming = Candidate(0, 4, 0.0, 8.0),
            relationship = 1.0, recipeBars = 4, matchedBars = 4, outgoingBpm = 120.0, incomingBpm = 120.0,
        )
        val tie15 = tie18.copy(styleId = 15)
        assertEquals(15, Selector.select(0L, listOf(tie18, tie15))?.styleId)
        assertEquals(15, Selector.select(0L, listOf(tie15, tie18))?.styleId)

        val withTieIds = listOf(Weighted(10.0, "s9", 9), Weighted(10.0, "s8", 8))
        assertEquals("s8", Selector.select(0L, withTieIds)?.id)
        assertEquals("s9", Selector.select(19999L, withTieIds)?.id)
    }

    @Test
    fun zeroTotalMillipointsFallsBackToFirstOrdered() {
        // Two scores below 0.001 truncate to 0 millipoints -> total == 0 -> ordered.first().
        val tiny = listOf(Weighted(0.0004, "tiny-low"), Weighted(0.0009, "tiny-high"))
        assertEquals("tiny-high", Selector.select(12345L, tiny)?.id)
    }

    @Test
    fun filtersNonPositiveAndNonFiniteScores() {
        val candidates = listOf(
            Weighted(0.0, "zero"),
            Weighted(-1.0, "negative"),
            Weighted(Double.NaN, "nan"),
            Weighted(1.0, "valid")
        )
        assertEquals("valid", Selector.select(0L, candidates)?.id)
        assertNull(Selector.select(0L, listOf(Weighted(0.0, "zero"))))
        assertNull(Selector.select(0L, emptyList<Weighted>()))
    }
}
