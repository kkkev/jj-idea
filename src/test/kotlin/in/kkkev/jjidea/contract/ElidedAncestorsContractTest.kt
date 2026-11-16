package `in`.kkkev.jjidea.contract

import com.intellij.openapi.vfs.VirtualFile
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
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

    private fun setUp() {
        jj = JjCli(tempDir)
        jj.init()
        val root = mockk<VirtualFile> { every { path } returns tempDir.toString() }
        val repo = mockk<JujutsuRepository> {
            every { commandExecutor } returns CliExecutor(root)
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
