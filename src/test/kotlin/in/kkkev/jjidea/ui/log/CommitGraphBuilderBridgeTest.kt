package `in`.kkkev.jjidea.ui.log

import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.ui.log.graph.ParentState
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * A plain stub, not a mockk: every ChangeKey hash/equals in a 20k-row layout would otherwise be a recorded mock
 * invocation, which exhausted the test JVM's heap when run with the rest of the suite.
 */
internal val BRIDGE_TEST_REPO: JujutsuRepository = object : JujutsuRepository {
    override val displayName get() = throw UnsupportedOperationException()
    override val project get() = throw UnsupportedOperationException()
    override val directory get() = throw UnsupportedOperationException()
    override val commandExecutor get() = throw UnsupportedOperationException()
    override val logService get() = throw UnsupportedOperationException()
    override val logCache get() = throw UnsupportedOperationException()
    override val mergeEmptiness get() = throw UnsupportedOperationException()
    override val isInitialised get() = throw UnsupportedOperationException()
    override val gitRemotes get() = throw UnsupportedOperationException()
    override val cachedGitRemotes get() = throw UnsupportedOperationException()
    override val workingCopy get() = throw UnsupportedOperationException()
    override fun getLogEntry(revision: `in`.kkkev.jjidea.jj.Revision) = throw UnsupportedOperationException()
    override fun getLogEntry(contentLocator: `in`.kkkev.jjidea.jj.ContentLocator) =
        throw UnsupportedOperationException()
    override fun revisionNumberFor(filePath: com.intellij.openapi.vcs.FilePath) = throw UnsupportedOperationException()
    override fun createContentRevision(
        filePath: com.intellij.openapi.vcs.FilePath,
        contentLocator: `in`.kkkev.jjidea.jj.ContentLocator
    ) = throw UnsupportedOperationException()
    override fun createContentRevision(filePath: com.intellij.openapi.vcs.FilePath, logEntry: LogEntry) =
        throw UnsupportedOperationException()
    override fun createContentRevision(fileAtVersion: `in`.kkkev.jjidea.jj.FileAtVersion) =
        throw UnsupportedOperationException()
    override fun createDiffSideFor(fileAtVersion: `in`.kkkev.jjidea.jj.FileAtVersion?) =
        throw UnsupportedOperationException()
    override fun getVirtualFile(fileAtVersion: `in`.kkkev.jjidea.jj.FileAtVersion) =
        throw UnsupportedOperationException()
    override fun getRelativePath(filePath: com.intellij.openapi.vcs.FilePath) = throw UnsupportedOperationException()
    override fun getRelativePath(file: com.intellij.openapi.vfs.VirtualFile) = throw UnsupportedOperationException()
}

/**
 * jj-idea-5syz (GitHub #131): parents the log *revset* excludes are never loaded, so jj-supplied "bridges" (nearest
 * in-revset ancestors) re-point the child at them with an elided edge - on every graph path, not just the filtered one.
 */
class CommitGraphBuilderBridgeTest {
    private val repo: JujutsuRepository = BRIDGE_TEST_REPO

    private fun id(name: String) = ChangeId(name, name, null)
    private fun key(name: String) = ChangeKey(repo, id(name))

    private fun entry(name: String, vararg parents: String) = LogEntry(
        repo = repo,
        id = id(name),
        commitId = CommitId(name.padEnd(40, '0')),
        underlyingDescription = "entry $name",
        parentIds = parents.map { id(it) }
    )

    private fun bridges(vararg pairs: Pair<String, List<String>>) =
        pairs.associate { (excluded, targets) -> key(excluded) to targets.map { key(it) } }

    // The reporter's shape: v's parent "p" is excluded by the revset; zv is the nearest included ancestor.
    private val reporterLog = listOf(entry("v", "p"), entry("k", "zv"), entry("zv"))

    @Test
    fun `an excluded parent is re-pointed at its bridge target with an elided edge`() {
        val nodes = CommitGraphBuilder().buildGraph(reporterLog, bridges("p" to listOf("zv")))

        val v = nodes.getValue(key("v"))
        v.elidedParents shouldBe setOf(key("zv"))
        v.unresolvedParents.shouldBeEmpty()
        v.parentLanes shouldHaveSize 1
    }

    @Test
    fun `no bridges leaves the not-loaded stub`() {
        val v = CommitGraphBuilder().buildGraph(reporterLog).getValue(key("v"))

        v.elidedParents.shouldBeEmpty()
        v.unresolvedParents[key("p")] shouldBe ParentState.NOT_LOADED
    }

    @Test
    fun `an empty bridge keeps the stub`() {
        val v = CommitGraphBuilder().buildGraph(reporterLog, bridges("p" to emptyList())).getValue(key("v"))

        v.elidedParents.shouldBeEmpty()
        v.unresolvedParents[key("p")] shouldBe ParentState.NOT_LOADED
    }

    @Test
    fun `a target that is already a direct parent is not marked elided`() {
        val log = listOf(entry("m", "p", "zv"), entry("zv"))

        val m = CommitGraphBuilder().buildGraph(log, bridges("p" to listOf("zv"))).getValue(key("m"))

        m.elidedParents.shouldBeEmpty()
        m.unresolvedParents.shouldBeEmpty()
    }

    @Test
    fun `a merge with one excluded parent keeps its solid edge and gains an elided one`() {
        val log = listOf(entry("m", "a", "p"), entry("a", "zv"), entry("zv"))

        val m = CommitGraphBuilder().buildGraph(log, bridges("p" to listOf("zv"))).getValue(key("m"))

        m.elidedParents shouldBe setOf(key("zv"))
        m.parentLanes shouldHaveSize 2
    }

    @Test
    fun `a bridge to a not-yet-loaded target stubs it and resolves when the page arrives`() {
        val builder = CommitGraphBuilder()
        val bridges = bridges("p" to listOf("zv"))
        val page1 = listOf(entry("v", "p"), entry("k", "zv"))

        builder.buildGraph(page1, bridges).getValue(key("v")).unresolvedParents[key("zv")] shouldBe
            ParentState.NOT_LOADED
        val appended = builder.appendGraph(listOf(entry("zv")), bridges)

        appended.getValue(key("v")).unresolvedParents.shouldBeEmpty()
        appended.getValue(key("v")).elidedParents shouldBe setOf(key("zv"))
    }

    @Test
    fun `paging with appendGraph gives the same layout as one buildGraph`() {
        val bridges = bridges("p" to listOf("zv"))
        val whole = CommitGraphBuilder().buildGraph(reporterLog, bridges)

        val paged = CommitGraphBuilder()
        paged.buildGraph(reporterLog.take(2), bridges)
        val result = paged.appendGraph(reporterLog.drop(2), bridges)

        result shouldBe whole
    }

    @Test
    fun `relayoutGraph keeps elided edges`() {
        val builder = CommitGraphBuilder()
        val bridges = bridges("p" to listOf("zv"))
        builder.buildGraph(reporterLog, bridges)

        val relaid = builder.relayoutGraph(listOf(entry("new", "v")) + reporterLog, bridges)

        relaid.getValue(key("v")).elidedParents shouldBe setOf(key("zv"))
    }

    @Test
    fun `a changed bridge alone changes the relaid-out graph`() {
        val builder = CommitGraphBuilder()
        builder.buildGraph(reporterLog)

        val relaid = builder.relayoutGraph(reporterLog, bridges("p" to listOf("zv")))

        relaid.getValue(key("v")).elidedParents shouldBe setOf(key("zv"))
        relaid.getValue(key("v")).unresolvedParents.shouldBeEmpty()
    }

    @Test
    fun `resetIncremental drops elided edges`() {
        val builder = CommitGraphBuilder()
        builder.buildGraph(reporterLog, bridges("p" to listOf("zv")))
        builder.resetIncremental()

        builder.appendGraph(reporterLog).getValue(key("v")).elidedParents.shouldBeEmpty()
    }

    @Test
    fun `the filtered path bridges an excluded parent too`() {
        val all = reporterLog
        val visible = listOf(entry("v", "p"), entry("zv"))

        val nodes = CommitGraphBuilder().buildGraph(visible, all, bridges("p" to listOf("zv")))

        nodes.shouldContainKey(key("v"))
        nodes.getValue(key("v")).elidedParents shouldBe setOf(key("zv"))
    }

    @Test
    fun `remap work stays linear in rows and edges`() {
        val rows = 20_000
        val log = (0 until rows).map { entry("c$it", if (it % 100 == 0) "gap$it" else "c${it + 1}") }
        val bridges = (0 until rows step 100).associate { key("gap$it") to listOf(key("c${it + 50}")) }
        val builder = CommitGraphBuilder()

        builder.buildGraph(log, bridges)

        builder.remapOperationCount shouldBeLessThan 3L * (rows + rows)
    }
}
