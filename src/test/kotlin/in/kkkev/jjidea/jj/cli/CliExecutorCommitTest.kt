package `in`.kkkev.jjidea.jj.cli

import `in`.kkkev.jjidea.jj.Description
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Tests for [commitArgs] and [commitInteractiveArgs] - the argument builders behind `jj commit` (GitHub #157). */
class CliExecutorCommitTest {
    @Test
    fun `commit with no files commits everything`() {
        commitArgs(description = Description("msg")).args shouldBe listOf("commit", "--message=msg")
    }

    @Test
    fun `commit passes each file as a fileset after the message`() {
        commitArgs(listOf("src/a.kt", "b.kt"), Description("msg")).args shouldBe
            listOf("commit", "--message=msg", "cwd:\"src/a.kt\"", "cwd:\"b.kt\"")
    }

    @Test
    fun `commit has no -r, -B or --parallel`() {
        val args = commitArgs(listOf("a.kt"), Description("msg")).args
        args.none { it == "-r" || it == "-B" || it == "--parallel" } shouldBe true
    }

    @Test
    fun `interactive commit emits config before the subcommand and no filesets`() {
        commitInteractiveArgs(Description("msg"), listOf("a=b", "c=d"), "my-tool").args shouldBe
            listOf("--config", "a=b", "--config", "c=d", "commit", "--message=msg", "--tool=my-tool")
    }

    @Test
    fun `commit and interactive commit are reversible`() {
        commitArgs(description = Description("m")).reversibility shouldBe Reversibility.REVERSIBLE
        commitInteractiveArgs(Description("m"), tool = "t").reversibility shouldBe Reversibility.REVERSIBLE
    }
}
