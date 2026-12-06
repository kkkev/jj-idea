package `in`.kkkev.jjidea.ui.log.graph

/**
 * Nearest-visible-ancestor remap for a filtered log (jj-idea-hlu3): when a filter hides intermediate
 * commits, each visible commit is re-pointed at the nearest *visible* ancestors reached through its
 * hidden parents, the way jj draws an indirect edge for elided revisions.
 *
 * Generic over the node id so it is testable without `LogEntry`. [visible] are the laid-out nodes;
 * [parentsOf] returns a node's parents, or null when the node isn't loaded at all (the walk can't see
 * past it); [isVisible] says whether a parent is in the visible set.
 *
 * Complexity: each hidden node is expanded exactly once (memoised, shared across all visible nodes) with
 * an explicit stack - no recursion, so a very long hidden chain can't overflow - and doesn't rely on
 * [parentsOf] being topologically ordered. O(nodes + edges) visits, plus the set unions of merge-rich
 * hidden regions (each bounded by the number of visible nodes; size 1 on linear history).
 *
 * jj-idea-a5lo (GitHub #167): a hidden region can fan out to many visible ancestors, nearly all of them
 * ancestors of the node's other parents - each would become a long parallel lane. Like jj's
 * `remove_transitive_edges`, an elided edge whose target is reachable through another parent is dropped.
 * Direct (solid) edges are never dropped. The reachability walk is bounded by the farthest elided target's
 * row and by [MAX_REDUCTION_VISITS] per node (running out only keeps more edges - never fewer than needed).
 * Not applied to the revset-excluded bridges in `CommitGraphBuilder.remapExcluded`: jj already reduces those
 * per edge, and their targets may be unloaded so reachability can't be tested.
 */
class ElidedAncestors<I : Any>(
    visible: List<I>,
    private val parentsOf: (I) -> List<I>?,
    private val isVisible: (I) -> Boolean
) {
    /** Visible-node -> its parents after the remap; only for nodes with at least one hidden parent. */
    val effectiveParents: Map<I, List<I>>

    /** Visible-node -> the subset of [effectiveParents] reached through at least one hidden node. */
    val elided: Map<I, Set<I>>

    /** Node and edge visits performed - for the scale test. */
    var operationCount: Long = 0
        private set

    private val memo = HashMap<I, Set<I>>()

    init {
        val effective = HashMap<I, List<I>>()
        val elidedByNode = HashMap<I, Set<I>>()
        for (node in visible) {
            val parents = parentsOf(node) ?: continue
            operationCount++
            if (parents.all(isVisible)) continue
            val direct = parents.filterTo(HashSet(), isVisible)
            val result = LinkedHashSet<I>()
            val viaHidden = LinkedHashSet<I>()
            for (parent in parents) {
                operationCount++
                if (isVisible(parent)) {
                    result += parent
                    continue
                }
                val ancestors = visibleAncestorsOfHidden(parent)
                // A hidden parent with nothing visible above it stays as itself, so the layout still
                // classifies it HIDDEN and draws today's stub.
                if (ancestors.isEmpty()) {
                    result += parent
                    continue
                }
                for (ancestor in ancestors) {
                    if (result.add(ancestor) && ancestor !in direct) viaHidden += ancestor
                }
            }
            effective[node] = result.toList()
            if (viaHidden.isNotEmpty()) elidedByNode[node] = viaHidden
        }
        reduceTransitive(visible, effective, elidedByNode)
        effectiveParents = effective
        elided = elidedByNode
    }

    /** Drops elided edges whose target is also reachable through another of the node's parents. */
    private fun reduceTransitive(
        visible: List<I>,
        effective: MutableMap<I, List<I>>,
        elidedByNode: MutableMap<I, Set<I>>
    ) {
        if (elidedByNode.isEmpty()) return
        val rowOf = HashMap<I, Int>(visible.size * 2)
        visible.forEachIndexed { index, node -> rowOf[node] = index }
        for (node in elidedByNode.keys.toList()) {
            val parents = effective.getValue(node)
            if (parents.size < 2) continue
            val candidates = elidedByNode.getValue(node)
            // Parents sit at larger rows (newest first); anything past the farthest candidate can't reach one.
            val bound = candidates.maxOf { rowOf[it] ?: Int.MAX_VALUE }
            val redundant = HashSet<I>()
            val visited = HashSet<I>()
            val stack = ArrayDeque<I>()
            var budget = MAX_REDUCTION_VISITS
            for (parent in parents) {
                if (isVisible(parent)) stack.addLast(parent)
            }
            // Start from the parents themselves but only mark what lies strictly above them.
            while (stack.isNotEmpty() && budget > 0 && redundant.size < candidates.size) {
                val current = stack.removeLast()
                budget--
                operationCount++
                val next = effective[current] ?: parentsOf(current).orEmpty()
                for (ancestor in next) {
                    if (!isVisible(ancestor)) continue
                    if (ancestor in candidates) redundant += ancestor
                    if ((rowOf[ancestor] ?: Int.MAX_VALUE) <= bound && visited.add(ancestor)) {
                        stack.addLast(ancestor)
                    }
                }
            }
            if (redundant.isEmpty()) continue
            effective[node] = parents.filter { it !in redundant }
            val kept = candidates.filterTo(LinkedHashSet()) { it !in redundant }
            if (kept.isEmpty()) elidedByNode.remove(node) else elidedByNode[node] = kept
        }
    }

    private companion object {
        const val MAX_REDUCTION_VISITS = 10_000
    }

    /** The nearest visible ancestors above the hidden [start], memoised per hidden node. */
    private fun visibleAncestorsOfHidden(start: I): Set<I> {
        memo[start]?.let { return it }
        // Post-order DFS: a node resolves once all its hidden parents have.
        val stack = ArrayDeque<I>()
        val onStack = HashSet<I>()
        stack.addLast(start)
        onStack += start
        while (stack.isNotEmpty()) {
            val node = stack.last()
            operationCount++
            val parents = parentsOf(node).orEmpty()
            val pending = parents.firstOrNull { !isVisible(it) && it !in memo && onStack.add(it) }
            if (pending != null) {
                stack.addLast(pending)
                continue
            }
            val found = LinkedHashSet<I>()
            for (parent in parents) {
                operationCount++
                if (isVisible(parent)) found += parent else memo[parent]?.let(found::addAll)
            }
            memo[node] = found
            stack.removeLast()
            onStack -= node
        }
        return memo.getValue(start)
    }
}
