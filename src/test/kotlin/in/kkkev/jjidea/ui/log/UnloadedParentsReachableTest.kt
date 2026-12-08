package `in`.kkkev.jjidea.ui.log

import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** jj-idea-6qmm: which unloaded parents a filtered graph can reach, and that the walk stays linear. */
class UnloadedParentsReachableTest {
    // A plain stub, not a mockk: every ChangeKey hash in the 20k-row test would be a recorded mock call (heap).
    private val repo: JujutsuRepository = BRIDGE_TEST_REPO

    private fun id(name: String) = ChangeId(name, name)

    private fun key(name: String) = ChangeKey(repo, id(name))

    private fun entry(name: String, vararg parents: String) = LogEntry(
        repo = repo,
        id = id(name),
        commitId = CommitId("commit-$name"),
        underlyingDescription = name,
        parentIds = parents.map { id(it) }
    )

    @Test
    fun `an unloaded parent of a visible row is reachable`() {
        val rows = listOf(entry("v", "gone"), entry("k"))

        unloadedParentsReachableFrom(rows, setOf(key("v"))) shouldBe setOf(key("gone"))
    }

    @Test
    fun `the walk goes through loaded hidden rows to their unloaded parents`() {
        val rows = listOf(entry("v", "h1"), entry("h1", "h2"), entry("h2", "gone"))

        unloadedParentsReachableFrom(rows, setOf(key("v"))) shouldBe setOf(key("gone"))
    }

    @Test
    fun `it stops at a visible parent and ignores hidden rows no visible row reaches`() {
        val rows = listOf(entry("v", "w"), entry("w", "gone-below-visible"), entry("orphan", "gone-orphan"))

        // v -> w is a direct edge to a visible row; w's own parent is reached because w is itself visible.
        unloadedParentsReachableFrom(rows, setOf(key("v"), key("w"))) shouldBe setOf(key("gone-below-visible"))
    }

    @Test
    fun `a hidden row no visible row reaches contributes nothing`() {
        val rows = listOf(entry("v"), entry("orphan", "gone-orphan"))

        unloadedParentsReachableFrom(rows, setOf(key("v"))) shouldBe emptySet()
    }

    @Test
    fun `a long hidden chain is walked once, not once per visible row`() {
        val length = 20_000
        val chain = (0 until length).map { i ->
            if (i ==
                length - 1
            ) {
                entry("h$i", "gone")
            } else {
                entry("h$i", "h${i + 1}")
            }
        }
        val visibleRows = (0 until 50).map { entry("v$it", "h0") }

        val reached = unloadedParentsReachableFrom(visibleRows + chain, visibleRows.mapTo(HashSet()) { it.key })

        reached shouldBe setOf(key("gone"))
    }
}
