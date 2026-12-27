package dev.amautomix.automix.planner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GenreRuleTest {
    private fun tree(main: String, sig: Set<String> = setOf(main), desc: Set<String> = emptySet()) =
        GenreTree(main, desc, sig)

    @Test
    fun hierarchyResolvesTreeWithRoot34AndExcludesRootOnlyFromSignificant() {
        val r = GenreHierarchy.build(listOf("17", "34"), mapOf("17" to "34"))
        assertEquals("resolved", r.reason)
        val t = r.tree!!
        assertEquals("34", t.rootId)
        assertEquals("17", t.mainId)
        assertEquals(setOf("34"), t.ancestorIds)
        assertEquals(emptySet<String>(), t.descendantIds)
        assertEquals(setOf("17"), t.significantIds)

        // Genre 7 (not in ALLOWED) likewise reconstructs cleanly with root 34.
        val r7 = GenreHierarchy.build(listOf("7", "34"), mapOf("7" to "34"))
        assertEquals("resolved", r7.reason)
        assertEquals("7", r7.tree!!.mainId)
        assertEquals(setOf("7"), r7.tree!!.significantIds)

        // Multiple non-root children in response order: first non-root is main, all non-roots significant.
        val multi = GenreHierarchy.build(
            listOf("17", "7", "34"), mapOf("17" to "34", "7" to "34")
        )
        assertEquals("resolved", multi.reason)
        assertEquals("17", multi.tree!!.mainId)
        assertEquals(setOf("17", "7"), multi.tree!!.significantIds)
        assertEquals(emptySet<String>(), multi.tree!!.descendantIds)

        // Descendant collection covers deeper subtree excluding main itself.
        val deep = GenreHierarchy.build(
            listOf("34", "17", "100007"), mapOf("17" to "34", "100007" to "17")
        )
        assertEquals("resolved", deep.reason)
        assertEquals("17", deep.tree!!.mainId)
        assertEquals(setOf("100007"), deep.tree!!.descendantIds)
        assertEquals(setOf("17", "100007"), deep.tree!!.significantIds)
        assertEquals(setOf("34"), deep.tree!!.ancestorIds)
    }

    @Test
    fun hierarchySingleRootOnlyFallsBackToRootAsSignificantAndMain() {
        val r = GenreHierarchy.build(listOf("6797345821"), emptyMap())
        assertEquals("resolved", r.reason)
        val t = r.tree!!
        assertEquals("6797345821", t.rootId)
        assertEquals("6797345821", t.mainId)
        assertEquals(emptySet<String>(), t.ancestorIds)
        assertEquals(setOf("6797345821"), t.significantIds)

        // Only root 34 -> significantIds contains root 34, which fails Beat's mode0 ALLOWED check.
        val rootOnly = GenreHierarchy.build(listOf("34"), emptyMap()).tree!!
        assertEquals(setOf("34"), rootOnly.significantIds)
        assertFalse(GenreRule.allows(PolicyAlgorithm.BEAT_MATCHED, rootOnly, tree("7")))
    }

    @Test
    fun hierarchyUnresolvedReasonStringsMatchUpstream() {
        assertEquals("no-genre-ids", GenreHierarchy.build(emptyList(), emptyMap()).reason)
        assertEquals("no-genre-ids", GenreHierarchy.build(null, emptyMap()).reason)
        assertEquals("no-genre-ids", GenreHierarchy.build(listOf("", ""), emptyMap()).reason)
        assertEquals(
            "parent-for-unobserved-child",
            GenreHierarchy.build(listOf("17", "34"), mapOf("99" to "34")).reason
        )
        assertEquals(
            "missing-parent-node",
            GenreHierarchy.build(listOf("17"), mapOf("17" to "99")).reason
        )
        assertEquals(
            "genre-cycle",
            GenreHierarchy.build(listOf("17", "34"), mapOf("17" to "34", "34" to "17")).reason
        )
        assertEquals(
            "multiple-root-genres",
            GenreHierarchy.build(listOf("17", "7"), emptyMap()).reason
        )
        val unresolved: GenreHierarchy.Result = GenreHierarchy.build(listOf("17"), mapOf("17" to "99"))
        assertNull(unresolved.tree)
    }

    @Test
    fun mode2AllowedDeniedTablesAndOverrideRules() {
        assertEquals(52, GenreRule.ALLOWED.size)
        assertEquals(89, GenreRule.DENIED.size)
        assertEquals(52, StrategyFamily.FILTERED_ALLOWED.size)
        assertEquals(89, StrategyFamily.FILTERED_DENIED.size)
        assertEquals(StrategyFamily.FILTERED_ALLOWED.map { it.toString() }.toSet(), GenreRule.ALLOWED)
        assertEquals(StrategyFamily.FILTERED_DENIED.map { it.toString() }.toSet(), GenreRule.DENIED)

        for (id in listOf("1116", "1117", "1119")) {
            assertTrue(GenreRule.allows(PolicyAlgorithm.BEAT_MATCHED, tree(id), tree(id)), id)
        }
        // 12 is in neither table: single-track mode2 passes (disjoint DENIED), but Beat's
        // allowsBeatAdditional requires ALLOWED overlap so BEAT_MATCHED rejects.
        val t12 = tree("12")
        assertTrue(GenreRule.allows(t12))
        assertTrue(GenreRule.allows(PolicyAlgorithm.SMART, t12, t12))
        assertFalse(GenreRule.allows(PolicyAlgorithm.BEAT_MATCHED, t12, t12))

        // 11 was added to DENIED.
        assertFalse(GenreRule.allows(PolicyAlgorithm.SMART, tree("11"), tree("11")))

        // Removed from DENIED: pass mode2 for SMART via disjoint-DENIED branch.
        for (id in listOf("1002", "1115", "1118", "1122", "1123", "1124", "1194")) {
            assertTrue(GenreRule.allows(PolicyAlgorithm.SMART, tree(id), tree(id)), id)
        }

        // Main or descendant ALLOWED override beats DENIED hit; without override denied wins.
        val noOverride = GenreTree("5", emptySet(), setOf("5", "17"))
        val mainOverride = GenreTree("17", emptySet(), setOf("5", "17"))
        val descOverride = GenreTree("5", setOf("17"), setOf("5", "17"))
        assertFalse(GenreRule.allows(noOverride))
        assertTrue(GenreRule.allows(mainOverride))
        assertTrue(GenreRule.allows(descOverride))
        assertFalse(GenreRule.allows(GenreTree(null, emptySet(), emptySet())))
        assertFalse(GenreRule.allows(GenreTree(null, emptySet(), setOf("4", "3"))))
    }

    @Test
    fun smartMode2VersusBeatAdditionalAndAllowsAbsent() {
        val tree20 = GenreHierarchy.build(listOf("20", "34"), mapOf("20" to "34")).tree!!
        val tree21 = GenreHierarchy.build(listOf("21", "34"), mapOf("21" to "34")).tree!!
        val incoming7 = GenreHierarchy.build(listOf("7", "34"), mapOf("7" to "34")).tree!!
        for (t in listOf(tree20, tree21)) {
            assertFalse(GenreRule.allowsBeatAdditional(t, incoming7))
            assertFalse(GenreRule.allows(PolicyAlgorithm.BEAT_MATCHED, t, incoming7))
            assertTrue(GenreRule.allows(PolicyAlgorithm.SMART, t, incoming7))
        }

        assertFalse(GenreRule.allowsAbsent(PolicyAlgorithm.FALLBACK, core27 = false))
        assertTrue(GenreRule.allowsAbsent(PolicyAlgorithm.FALLBACK, core27 = true))
        for (alg in listOf(PolicyAlgorithm.BEAT_MATCHED, PolicyAlgorithm.SMART, PolicyAlgorithm.DEAD_AIR)) {
            assertFalse(GenreRule.allowsAbsent(alg, core27 = true))
        }
    }

    @Test
    fun allowsStrategyMatchesD202Vectors() {
        val dance17 = tree("17")
        val pop14 = tree("14")
        val hh18 = tree("18")
        val denied5NoOverride = GenreTree("5", emptySet(), setOf("5", "17"))
        val mainOverride = GenreTree("17", emptySet(), setOf("5", "17"))
        val descOverride = GenreTree("5", setOf("17"), setOf("5", "17"))
        val empty = GenreTree(null, emptySet(), emptySet())

        assertFalse(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_DANCE, denied5NoOverride, dance17))
        assertTrue(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_DANCE, mainOverride, dance17))
        assertTrue(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_DANCE, descOverride, dance17))
        assertFalse(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_DANCE, null, dance17))
        assertFalse(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_DANCE, empty, dance17))

        assertFalse(
            GenreRule.allowsStrategy(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, pop14, pop14
            )
        )
        assertTrue(
            GenreRule.allowsStrategy(
                StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE, pop14, hh18
            )
        )
        assertTrue(GenreRule.allowsStrategy(StrategyFamily.BEAT_MATCHED_POP, pop14, pop14))

        assertFalse(
            GenreRule.allowsStrategy(
                StrategyFamily.BEAT_MATCHED_HIPHOP, GenreTree("5", emptySet(), setOf("5", "18")), hh18
            )
        )
        assertFalse(
            GenreRule.allowsStrategy(
                StrategyFamily.BEAT_MATCHED_POP, GenreTree("5", emptySet(), setOf("5", "14")), pop14
            )
        )

        // Flat tree helper: mainId null means DENIED+ALLOWED mixes cannot pass override.
        assertNull(GenreRule.treeFromFlatIds(emptySet()))
        val flat = GenreRule.treeFromFlatIds(setOf(14))!!
        assertEquals("14", flat.significantIds.single())
        assertNull(flat.mainId)
    }
}
