package `in`.kkkev.jjidea.ui.services

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import `in`.kkkev.jjidea.util.SimpleNotifiableState
import `in`.kkkev.jjidea.util.drainBackgroundLoads
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** jj-idea-po2d (#159): the jj availability probe must start only once a Jujutsu root exists, and only once. */
@Tag("platform")
@TestApplication
@RunInEdt
class OnFirstRepositoriesTest {
    private val project = projectFixture()

    @Volatile
    private var loaded: Map<String, Int> = emptyMap()

    private fun state() = SimpleNotifiableState(
        project.get(),
        "Test Repos ${System.nanoTime()}",
        startValue = emptyMap<String, Int>(),
        equalityCheck = { a, b -> a == b }
    ) { loaded }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition() && System.currentTimeMillis() < deadline) drainBackgroundLoads(100)
    }

    @Test
    fun `does not fire for a project with no roots`() {
        loaded = emptyMap()
        val state = state()
        val calls = AtomicInteger()
        val d = Disposer.newDisposable()
        try {
            onFirstRepositories(state, d) { calls.incrementAndGet() }
            state.invalidate()
            drainBackgroundLoads()
            calls.get() shouldBe 0
        } finally {
            Disposer.dispose(d)
        }
    }

    @Test
    fun `fires once when roots appear later, not again on further changes`() {
        loaded = emptyMap()
        val state = state()
        val calls = AtomicInteger()
        val d = Disposer.newDisposable()
        try {
            onFirstRepositories(state, d) { calls.incrementAndGet() }

            loaded = mapOf("a" to 1)
            state.invalidate()
            waitUntil { calls.get() > 0 }
            calls.get() shouldBe 1

            loaded = mapOf("a" to 1, "b" to 2)
            state.invalidate()
            waitUntil { state.value.size == 2 }
            drainBackgroundLoads()
            calls.get() shouldBe 1
        } finally {
            Disposer.dispose(d)
        }
    }
}
