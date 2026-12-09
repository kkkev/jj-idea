package `in`.kkkev.jjidea.vcs

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.vcs.AbstractVcs
import com.intellij.testFramework.junit5.TestApplication
import `in`.kkkev.jjidea.actions.git.GitFetchAction
import `in`.kkkev.jjidea.actions.git.GitPushAction
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Tag as JupiterTag

/**
 * Guards the stable action ids users override/keymap (GitHub #135) and the VCS Operations popup contribution
 * (jj-idea-plpa).
 */
@JupiterTag("platform")
@TestApplication
class JujutsuQuickListContentProviderTest {
    private val manager get() = ActionManager.getInstance()

    @Test
    fun `Fetch and Push keep their registered ids and classes`() {
        manager.getAction("Jujutsu.GitFetch").shouldBeInstanceOf<GitFetchAction>()
        manager.getAction("Jujutsu.GitPush").shouldBeInstanceOf<GitPushAction>()
    }

    private fun vcsNamed(name: String) = mockk<AbstractVcs> { every { getName() } returns name }

    @Test
    fun `contributes the registered actions for the Jujutsu VCS`() {
        val ids = JujutsuQuickListContentProvider().getVcsActions(null, vcsNamed(JujutsuVcsBase.VCS_NAME), null)
            .orEmpty().map { manager.getId(it) }

        ids shouldBe JujutsuQuickListContentProvider.ACTION_IDS
    }

    @Test
    fun `contributes nothing for another VCS or none`() {
        JujutsuQuickListContentProvider().getVcsActions(null, vcsNamed("Git"), null) shouldBe null
        JujutsuQuickListContentProvider().getVcsActions(null, null, null) shouldBe null
    }
}
