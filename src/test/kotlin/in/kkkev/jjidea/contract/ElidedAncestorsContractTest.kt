package `in`.kkkev.jjidea.contract

import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vfs.VirtualFile
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommandExecutor
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.OperationId
import `in`.kkkev.jjidea.jj.Revset
import `in`.kkkev.jjidea.jj.cli.CliExecutor
import `in`.kkkev.jjidea.jj.cli.CliLogService
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Real-jj test for [CliLogService.getElidedAncestors] (jj-idea-5syz, GitHub #131): the nearest in-revset ancestors
 * of a parent the log revset excludes - the targets of jj's own `~ (elided revisions)` edges.
 */
@Tag("contract")
@RequiresJj
class ElidedAncestorsContractTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var jj: JjCli
    private lateinit var logService: CliLogService

    /** Counts `jj log` invocations; MockK can't match the Revset value class, so this delegates by hand. */
    private class CountingExecutor(private val real: CommandExecutor) : CommandExecutor by real {
        var logCalls = 0
        val operations = mutableListOf<OperationId?>()

        override fun log(
            revset: Revset,
            template: String?,
            filePaths: List<FilePath>,
            limit: Int?,
            quiet: Boolean,
            atOperation: OperationId?
        ): CommandExecutor.CommandResult {
            logCalls++
            operations += atOperation
            return real.log(revset, template, filePaths, limit, quiet, atOperation)
        }
    }

    private lateinit var executor: CountingExecutor

    private fun setUp() {
        jj = JjCli(tempDir)
        jj.init()
        val root = mockk<VirtualFile> { every { path } returns tempDir.toString() }
        executor = CountingExecutor(CliExecutor(root))
        val repo = mockk<JujutsuRepository> {
            every { commandExecutor } returns executor
            every { directory } returns root
        }
        logService = CliLogService(repo)
    }

    private fun idOf(revision: String): ChangeId =
        logService.getChangeIds(Expression(revision)).getOrThrow().single()

    @Test
    fun `an excluded parent maps to its nearest included ancestor`() {
        setUp()
        jj.newChange("low")
        jj.bookmarkCreate("low")
        repeat(3) { jj.newChange("gap $it") }
        val gapTop = idOf("@")
        jj.newChange("high")
        jj.bookmarkCreate("high")

        val result = logService.getElidedAncestors(Expression("low | high"), listOf(gapTop)).getOrThrow()

        result.shouldContainExactly(mapOf(gapTop to listOf(idOf("low"))))
    }

    @Test
    fun `ids the scope includes are absent`() {
        setUp()
        jj.newChange("low")
        jj.bookmarkCreate("low")
        jj.newChange("gap")
        val gap = idOf("@")
        jj.newChange("high")
        jj.bookmarkCreate("high")

        val result = logService.getElidedAncestors(Expression("low | high"), listOf(idOf("low"), gap)).getOrThrow()

        result.keys shouldBe setOf(gap)
    }

    @Test
    fun `an excluded id with no included ancestor maps to an empty list`() {
        setUp()
        jj.newChange("gap")
        val gap = idOf("@")
        jj.newChange("high")
        jj.bookmarkCreate("high")

        // Root is excluded too, so the gap has nothing above it in scope.
        val result = logService.getElidedAncestors(Expression("high"), listOf(gap)).getOrThrow()

        result.shouldContainExactly(mapOf(gap to emptyList()))
    }

    @Test
    fun `several excluded parents are bridged independently in one call`() {
        setUp()
        jj.newChange("base")
        jj.bookmarkCreate("base")
        val base = "base"
        jj.run("new", base)
        jj.newChange("x gap")
        jj.bookmarkCreate("xtip")
        val xGap = idOf("@")
        jj.run("new", base)
        jj.newChange("y gap")
        val yGap = idOf("@")

        val result = logService.getElidedAncestors(Expression("base"), listOf(xGap, yGap)).getOrThrow()

        result.shouldContainExactly(mapOf(xGap to listOf(idOf("base")), yGap to listOf(idOf("base"))))
    }

    @Test
    fun `more excluded ids than one bridge call and the old total cap are all answered`() {
        setUp()
        jj.newChange("base")
        jj.bookmarkCreate("base")
        val count = 300 // > 256, the old per-invocation cap, and > 64 per jj call
        val gaps = (0 until count).map { i ->
            jj.run("new", "base", "-m", "gap $i")
            idOf("@")
        }

        val result = logService.getElidedAncestors(Expression("base"), gaps).getOrThrow()

        result.keys shouldBe gaps.toSet()
        val base = idOf("base")
        result.values.all { it == listOf(base) } shouldBe true
    }

    @Test
    fun `jj is called once to classify plus once per 64 excluded ids`() {
        setUp()
        jj.newChange("base")
        jj.bookmarkCreate("base")
        val gaps = (0 until 150).map { i ->
            jj.run("new", "base", "-m", "gap $i")
            idOf("@")
        }
        executor.logCalls = 0
        executor.operations.clear()

        logService.getElidedAncestors(Expression("base"), gaps).getOrThrow()

        // Scale (CLAUDE.md): one classify call (<= 500 ids) + ceil(150 / 64) = 3 bridge calls, whatever the page size.
        executor.logCalls shouldBe 1 + 3
        // jj-idea-dpdd: all of them read one operation, so a write between two calls can't mix repo states.
        executor.operations.toSet().size shouldBe 1
        (executor.operations.first() != null) shouldBe true
    }

    @Test
    fun `a write between the queries does not leak into an already-pinned answer`() {
        setUp()
        jj.newChange("base")
        jj.bookmarkCreate("base")
        jj.run("new", "base", "-m", "gap")
        val gap = idOf("@")
        val before = logService.getElidedAncestors(Expression("base"), listOf(gap)).getOrThrow()

        // An --at-operation read of an old operation sees the old repo even after the repo moves on.
        val oldOp = (executor.opLog(1, "id") as CommandExecutor.CommandResult.Success).stdout.trim()
        jj.run("new", "-m", "moved on")
        val pinned = executor.log(
            Expression("@"),
            "change_id.short() ++ \"\\n\"",
            emptyList(),
            null,
            false,
            OperationId(oldOp)
        ) as CommandExecutor.CommandResult.Success

        val unpinned = executor.log(
            Expression("@"),
            "change_id.short() ++ \"\\n\""
        ) as CommandExecutor.CommandResult.Success

        gap.full.startsWith(pinned.stdout.trim()) shouldBe true // still the old working copy
        gap.full.startsWith(unpinned.stdout.trim()) shouldBe false // the repo did move on
        before.keys shouldBe setOf(gap)
    }

    @Test
    fun `a scope containing quotes and backslashes is escaped`() {
        setUp()
        jj.newChange("low")
        jj.bookmarkCreate("low")
        jj.newChange("gap")
        val gap = idOf("@")
        jj.newChange("high")
        jj.bookmarkCreate("high")

        val scope = Expression("low | high | description(substring:\"a \\\\ \\\"b\")")
        val result = logService.getElidedAncestors(scope, listOf(gap)).getOrThrow()

        result.shouldContainExactly(mapOf(gap to listOf(idOf("low"))))
    }

    @Test
    fun `all() scope costs nothing and excludes nothing`() {
        setUp()
        jj.newChange("a")
        val result = logService.getElidedAncestors(Expression.ALL, listOf(idOf("@"))).getOrThrow()
        result shouldBe emptyMap()
    }

    @Test
    fun `the default revset resolves through revsets dot log config`() {
        setUp()
        jj.newChange("low")
        jj.bookmarkCreate("low")
        jj.newChange("gap")
        val gap = idOf("@")
        jj.newChange("high")
        jj.bookmarkCreate("high")
        jj.run("config", "set", "--repo", "revsets.log", "low | high")

        val result = logService.getElidedAncestors(Revset.Default, listOf(gap)).getOrThrow()

        result.shouldContainExactly(mapOf(gap to listOf(idOf("low"))))
    }
}
