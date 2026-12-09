package `in`.kkkev.jjidea.actions.git

import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

class RemoteActionScopeTest {
    private val repoA = mockk<JujutsuRepository>()
    private val repoB = mockk<JujutsuRepository>()
    private val all = listOf(repoA, repoB)

    private fun entry(repo: JujutsuRepository, id: String) = LogEntry(
        repo = repo,
        id = ChangeId(id, id.take(2)),
        commitId = CommitId("c$id", "c"),
        underlyingDescription = ""
    )

    @Test
    fun `outside a context menu covers every repo unscoped even with a selection`() {
        val e = entry(repoA, "mzvwutvl")
        remoteActionScope(all, listOf(e), fromContextMenu = false) shouldBe RemoteActionScope(all, null)
    }

    @Test
    fun `context menu with no selection covers every repo unscoped`() {
        remoteActionScope(all, emptyList(), fromContextMenu = true) shouldBe RemoteActionScope(all, null)
    }

    @Test
    fun `context menu on a single change scopes to its repo and revision`() {
        val e = entry(repoB, "mzvwutvl")
        remoteActionScope(all, listOf(e), fromContextMenu = true) shouldBe RemoteActionScope(listOf(repoB), e.id)
    }

    @Test
    fun `context menu on several changes in one repo scopes the repo but not the revision`() {
        val a = entry(repoA, "mzvwutvl")
        val b = entry(repoA, "rlvkpnrz")
        remoteActionScope(all, listOf(a, b), fromContextMenu = true) shouldBe RemoteActionScope(listOf(repoA), null)
    }

    @Test
    fun `context menu on a cross-repo selection falls back to every repo unscoped`() {
        val a = entry(repoA, "mzvwutvl")
        val b = entry(repoB, "rlvkpnrz")
        remoteActionScope(all, listOf(a, b), fromContextMenu = true) shouldBe RemoteActionScope(all, null)
    }

    @Test
    fun `no remotes to use only once loaded and every repo lacks one`() {
        val withRemote = mockk<JujutsuRepository> { every { cachedGitRemotes } returns listOf(mockk()) }
        val without = mockk<JujutsuRepository> { every { cachedGitRemotes } returns emptyList() }

        noRemotesToUse(listOf(without), remotesLoaded = true) shouldBe true
        noRemotesToUse(listOf(without, without), remotesLoaded = true) shouldBe true
        noRemotesToUse(listOf(without, withRemote), remotesLoaded = true) shouldBe false
        // cold cache looks the same as "no remotes" - must not disable yet
        noRemotesToUse(listOf(without), remotesLoaded = false) shouldBe false
    }
}
