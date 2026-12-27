package dev.amautomix.automix.planner

/** Policy algorithms for the Tahoe genre / qualification rules. */
enum class PolicyAlgorithm {
    BEAT_MATCHED,
    SMART,
    DEAD_AIR,
    FALLBACK
}

/**
 * Mode-2 genre tree consumed by TahoeGenreRule / TahoePlanner27.allowsStrategy.
 *
 * Positional 3-argument construction (mainId, descendantIds, significantIds) matches
 * TahoeGenreRule.GenreTree; [rootId] and [ancestorIds] are populated by [GenreHierarchy.build]
 * from TahoeGenreHierarchy.Tree.
 */
data class GenreTree(
    val mainId: String? = null,
    val descendantIds: Set<String> = emptySet(),
    val significantIds: Set<String> = emptySet(),
    val rootId: String? = null,
    val ancestorIds: Set<String> = emptySet(),
)

/**
 * Exact port of TahoeGenreHierarchy.java (forest reconstruction from ordered catalog
 * genre IDs — including root "34" — and observed parentId edges). Root exclusion happens
 * only via significantIds after validation, never before building.
 */
object GenreHierarchy {
    data class Result(
        val reason: String,
        val tree: GenreTree?,
        val roots: List<String> = emptyList(),
    )

    fun build(orderedIds: List<String>?, parentById: Map<String, String?>): Result {
        if (orderedIds.isNullOrEmpty()) return unresolved("no-genre-ids")
        val ids = LinkedHashSet<String>()
        for (id in orderedIds) if (!id.isNullOrEmpty()) ids.add(id)
        if (ids.isEmpty()) return unresolved("no-genre-ids")

        for ((child, parent) in parentById) {
            if (!ids.contains(child)) return unresolved("parent-for-unobserved-child", listOf(child))
            if (parent == null || !ids.contains(parent)) {
                return unresolved("missing-parent-node", listOfNotNull(parent))
            }
        }

        val children = LinkedHashMap<String, MutableList<String>>()
        for (id in ids) children[id] = ArrayList()
        val roots = ArrayList<String>()
        for (id in ids) {
            val parent = parentById[id]
            if (parent == null) roots.add(id) else children[parent]?.add(id)
        }

        if (hasCycle(ids, parentById)) return unresolved("genre-cycle")
        if (roots.size != 1) {
            return unresolved(if (roots.isEmpty()) "no-root-genre" else "multiple-root-genres", roots)
        }

        val root = roots[0]
        var main: String? = null
        for (id in ids) if (id != root) { main = id; break }
        if (main == null) main = root

        val ancestors = LinkedHashSet<String>()
        var parent = parentById[main]
        while (parent != null) {
            ancestors.add(parent)
            if (parent == root) break
            parent = parentById[parent]
        }
        if (main != root && !ancestors.contains(root)) {
            return unresolved("main-not-under-root", roots)
        }

        val descendants = LinkedHashSet<String>()
        collectDescendants(main, children, descendants)
        descendants.remove(main)

        val significant = LinkedHashSet<String>()
        for (id in ids) if (id != root) significant.add(id)
        if (significant.isEmpty()) significant.add(root)

        val tree = GenreTree(
            mainId = main,
            descendantIds = descendants,
            significantIds = significant,
            rootId = root,
            ancestorIds = ancestors,
        )
        return Result(reason = "resolved", tree = tree, roots = roots.toList())
    }

    private fun unresolved(reason: String, roots: Collection<String> = emptyList()): Result =
        Result(reason = reason, tree = null, roots = roots.toList())

    private fun hasCycle(ids: Set<String>, parentById: Map<String, String?>): Boolean {
        for (id in ids) {
            val seen = HashSet<String>()
            var node: String? = id
            while (node != null) {
                if (!seen.add(node)) return true
                node = parentById[node]
            }
        }
        return false
    }

    private fun collectDescendants(
        id: String,
        children: Map<String, List<String>>,
        output: MutableSet<String>,
    ) {
        if (!output.add(id)) return
        for (child in children[id].orEmpty()) collectDescendants(child, children, output)
    }
}

/**
 * Exact port of TahoeGenreRule.java (mode2 52 ALLOWED / 89 DENIED) plus the four
 * TahoePlanner27.allowsStrategy family mode-0 rules.
 */
object GenreRule {
    val ALLOWED: Set<String> = setOf(
        "4", "6", "7", "100007", "8", "14", "15", "17", "18", "19", "24",
        "27", "29", "41", "42", "44", "45", "50", "52", "53", "1032", "1054",
        "1096", "1097", "1100", "1116", "1117", "1119", "100000", "1174", "1176",
        "1177", "1178", "1185", "1229", "1286", "100018", "100019", "100020",
        "100033", "100035", "100036", "100039", "100040", "100041", "100042",
        "100049", "100050", "100051", "100053", "100054", "100055"
    )

    val DENIED: Set<String> = setOf(
        "3", "5", "11", "1160", "1169", "22", "23", "28", "30", "1003", "1005",
        "1016", "1290", "1067", "1079", "1081", "1082", "1083", "1084", "1088",
        "1090", "1092", "1106", "1107", "1108", "1109", "1110", "1112",
        "1113", "1114", "1120", "1125", "1126", "1127", "1128", "1129", "1130",
        "1131", "1140", "1158", "1163", "1165", "1166", "1168", "1172", "1180",
        "1181", "1189", "1191", "1192", "1196", "1197", "1198", "1199", "1200",
        "1201", "1202", "1203", "1204", "1205", "1206", "1232", "1243", "1257",
        "1262", "1271", "1275", "1282", "1283", "1288", "1291", "1293", "1295",
        "1296", "1297", "1298", "1299", "1300", "100021", "100022", "100023",
        "100029", "100032", "100082", "100083", "100084", "100103", "50000061",
        "50000063"
    )

    /** Single-track mode2 predicate (TahoeGenreRule.allows(GenreTree)). */
    fun allows(track: GenreTree?): Boolean {
        if (track == null || track.significantIds.isEmpty()) return false
        if (track.significantIds.none { it in DENIED }) return true
        if (track.significantIds.none { it in ALLOWED }) return false
        return (track.mainId != null && track.mainId in ALLOWED) ||
            track.descendantIds.any { it in ALLOWED }
    }

    fun allows(out: GenreTree?, incoming: GenreTree?): Boolean =
        allows(out) && allows(incoming)

    fun allows(algorithm: PolicyAlgorithm, out: GenreTree?, incoming: GenreTree?): Boolean =
        allows(out, incoming) &&
            (algorithm != PolicyAlgorithm.BEAT_MATCHED || allowsBeatAdditional(out, incoming))

    fun allowsBeatAdditional(out: GenreTree?, incoming: GenreTree?): Boolean =
        out != null && incoming != null &&
            out.significantIds.any { it in ALLOWED } &&
            incoming.significantIds.any { it in ALLOWED }

    fun allowsAbsent(algorithm: PolicyAlgorithm, core27: Boolean = false): Boolean =
        core27 && algorithm == PolicyAlgorithm.FALLBACK

    /** TahoePlanner27.treeFromFlatIds (flat-id adapter; online callers should prefer resolved trees). */
    fun treeFromFlatIds(ids: Set<Int>?): GenreTree? {
        if (ids.isNullOrEmpty()) return null
        val significant = ids.mapNotNull { it?.toString() }.toSet()
        return if (significant.isEmpty()) null
        else GenreTree(mainId = null, descendantIds = emptySet(), significantIds = significant)
    }

    /** Exact TahoePlanner27.allowsStrategy (lines 104-126): mode2 first, then family mode0. */
    fun allowsStrategy(family: StrategyFamily, treeA: GenreTree?, treeB: GenreTree?): Boolean {
        if (!allows(treeA, treeB)) return false
        val a = treeA ?: return false
        val b = treeB ?: return false
        return when (family) {
            StrategyFamily.BEAT_MATCHED_DANCE -> matchesModeZero(a, b, setOf("17"))
            StrategyFamily.BEAT_MATCHED_FILTERED_CROSSFADE ->
                allowsBeatAdditional(a, b) && !matchesModeZero(a, b, setOf("14"))
            StrategyFamily.BEAT_MATCHED_HIPHOP -> matchesModeZero(a, b, setOf("15", "18"))
            StrategyFamily.BEAT_MATCHED_POP -> matchesModeZero(a, b, setOf("14"))
        }
    }

    private fun matchesModeZero(lead: GenreTree?, follow: GenreTree?, allowed: Set<String>): Boolean =
        lead != null && follow != null &&
            lead.significantIds.any { it in allowed } &&
            follow.significantIds.any { it in allowed }
}
