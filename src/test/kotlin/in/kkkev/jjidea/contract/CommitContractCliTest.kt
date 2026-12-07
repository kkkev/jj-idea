package `in`.kkkev.jjidea.contract

import `in`.kkkev.jjidea.diffedit.DiffEditTool
import `in`.kkkev.jjidea.jj.Description
import `in`.kkkev.jjidea.jj.cli.commitArgs
import `in`.kkkev.jjidea.jj.cli.commitInteractiveArgs
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * `jj commit` contracts behind the Commit… action (jj-idea-1ylp, GitHub #157). Runs only against
 * real jj, driving the production argument builders: the stub backend doesn't model `commit`/`--tool`.
 */
@Tag("contract")
@RequiresJj
class CommitContractCliTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var jj: JjCli

    @BeforeEach
    fun setUp() {
        jj = JjCli(tempDir)
        jj.init()
    }

    private fun changeId(revset: String) = jj.run("log", "-r", revset, "--no-graph", "-T", "change_id").stdout.trim()

    private fun authorTimestamp(revset: String) =
        jj.run("log", "-r", revset, "--no-graph", "-T", "author.timestamp().format('%H:%M')").stdout.trim()

    private fun commitWithStaging(perFileContent: Map<String, String?>, deletedPaths: Set<String> = emptySet()) =
        DiffEditTool.withStagingTree(perFileContent, deletedPaths) { configArgs, tool ->
            jj.run(*commitInteractiveArgs(Description("committed"), configArgs, tool).args.toTypedArray())
        }

    @Test
    fun `file-level commit keeps the ticked files on the original change id with the description`() {
        jj.createFile("a.txt", "a\n")
        jj.createFile("b.txt", "b\n")
        jj.describe("wip")
        val originalId = changeId("@")

        val result = jj.run(*commitArgs(listOf("a.txt"), Description("add a")).args.toTypedArray())
        check(result.isSuccess) { "jj commit failed: ${result.stderr}" }

        changeId("@-") shouldBe originalId
        changeId("@") shouldNotBe originalId
        jj.run("log", "-r", "@-", "--no-graph", "-T", "description").stdout shouldBe "add a\n"
        jj.run("log", "-r", "@", "--no-graph", "-T", "description").stdout shouldBe ""
        jj.run("diff", "-r", "@-", "--summary").stdout shouldContain "A a.txt"
        jj.run("diff", "-r", "@-", "--summary").stdout shouldNotContain "b.txt"
        jj.run("diff", "-r", "@", "--summary").stdout shouldContain "A b.txt"
    }

    @Test
    fun `commit with no fileset commits everything and leaves an empty working copy`() {
        jj.createFile("a.txt", "a\n")
        jj.createFile("b.txt", "b\n")
        val originalId = changeId("@")

        val result = jj.run(*commitArgs(description = Description("all")).args.toTypedArray())
        check(result.isSuccess) { "jj commit failed: ${result.stderr}" }

        changeId("@-") shouldBe originalId
        jj.run("diff", "-r", "@-", "--summary").stdout shouldContain "b.txt"
        jj.run("diff", "-r", "@", "--summary").stdout.trim() shouldBe ""
    }

    @Test
    fun `commit --tool writes the staging tree into the committed change, the rest moves to the new working copy`() {
        jj.createFile("a.txt", "one\ntwo\nthree\n")
        jj.describe("base")
        jj.newChange("to commit")
        jj.createFile("a.txt", "ONE\ntwo\nTHREE\n")
        val originalId = changeId("@")

        val result = commitWithStaging(mapOf("a.txt" to "ONE\ntwo\nthree\n"))
        check(result.isSuccess) { "jj commit --tool failed: ${result.stderr}" }

        changeId("@-") shouldBe originalId
        jj.run("log", "-r", "@-", "--no-graph", "-T", "description").stdout shouldBe "committed\n"
        jj.run("file", "show", "-r", "@-", "a.txt").stdout shouldBe "ONE\ntwo\nthree\n"
        jj.run("file", "show", "-r", "@", "a.txt").stdout shouldBe "ONE\ntwo\nTHREE\n"
    }

    @Test
    fun `commit --tool writes a ticked deletion as a real deletion`() {
        jj.createFile("a.txt", "one\ntwo\nthree\n")
        jj.createFile("gone.txt", "doomed\n")
        jj.describe("base")
        jj.newChange("to commit")
        jj.createFile("a.txt", "ONE\ntwo\nTHREE\n")
        tempDir.resolve("gone.txt").toFile().delete()

        val result = commitWithStaging(
            mapOf("a.txt" to "ONE\ntwo\nthree\n", "gone.txt" to null),
            deletedPaths = setOf("gone.txt")
        )
        check(result.isSuccess) { "jj commit --tool failed: ${result.stderr}" }

        val committed = jj.run("diff", "-r", "@-", "--summary").stdout
        committed shouldContain "D gone.txt"
        committed shouldContain "M a.txt"
        jj.run("file", "list", "-r", "@-").stdout.lines().contains("gone.txt") shouldBe false
    }

    @Test
    fun `the new working copy gets a fresh author timestamp, unlike split -B`() {
        jj.timestamp = "2026-01-01T08:00:00Z"
        jj.run("status")
        jj.timestamp = "2026-01-01T09:00:00Z"
        jj.createFile("a.txt", "a\n")
        jj.createFile("b.txt", "b\n")
        jj.run("status") // snapshot at 09:00

        jj.timestamp = "2026-01-01T12:00:00Z"
        val result = jj.run(*commitArgs(listOf("a.txt"), Description("add a")).args.toTypedArray())
        check(result.isSuccess) { "jj commit failed: ${result.stderr}" }

        authorTimestamp("@-") shouldBe "09:00"
        authorTimestamp("@") shouldBe "12:00"
    }
}
