package `in`.kkkev.jjidea.jj

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** jj-idea-po2d (#159): probe timeout is reported distinctly, and each candidate is probed once per check. */
class JjExecutableFinderTest {
    @TempDir
    lateinit var dir: Path

    private fun script(name: String, body: String): Path {
        val f = dir.resolve(name)
        Files.writeString(f, "#!/bin/sh\n$body\n")
        f.toFile().setExecutable(true)
        return f
    }

    @Test
    fun `a probe that outlives the timeout is reported as TIMED_OUT`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val slow = script("jj-slow", "sleep 5; echo 'jj 0.40.0'")

        val result = JjExecutableFinder(probeTimeoutMs = 300).validatePath(slow.toString())

        val invalid = result as JjExecutableFinder.ValidationResult.Invalid
        invalid.reason shouldBe JjExecutableFinder.InvalidReason.TIMED_OUT
    }

    @Test
    fun `search probes a too-old candidate exactly once`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val counter = dir.resolve("count")
        val old = script("jj-old", "echo x >> '$counter'; echo 'jj 0.1.0'")

        val result = JjExecutableFinder().search(old.toString())

        // Any real jj on PATH is a further candidate, so assert on the fake only: it is the first
        // candidate and is "any" (valid but too old), probed exactly once.
        result.any?.path shouldBe old
        Files.readAllLines(counter).size shouldBe 1
    }
}
