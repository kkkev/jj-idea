package `in`.kkkev.jjidea.actions

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.vcs.VcsDataKeys
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** [contextRepo] and [unavailableReason]: the shared "which repository is this action about" mechanism. */
class RepoChoiceTest {
    private val repoA = mockk<JujutsuRepository>(relaxed = true)
    private val repoB = mockk<JujutsuRepository>(relaxed = true)
    private lateinit var event: AnActionEvent

    @BeforeEach
    fun setup() {
        event = mockk(relaxed = true)
        every { event.project } returns null
        every { event.getData(JujutsuDataKeys.LOG_ENTRY) } returns null
        every { event.getData(JujutsuDataKeys.LOG_ENTRIES) } returns null
        every { event.getData(JujutsuDataKeys.DETAILS_ENTRIES) } returns null
        every { event.getData(VcsDataKeys.SELECTED_CHANGES) } returns null
        every { event.getData(VcsDataKeys.CHANGES) } returns null
        every { event.getData(CommonDataKeys.VIRTUAL_FILE) } returns null
        every { event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) } returns null
        every { event.getData(PlatformDataKeys.CONTEXT_COMPONENT) } returns null
    }

    private fun entry(repo: JujutsuRepository, short: String) = LogEntry(
        repo = repo,
        id = ChangeId("${short}123456789012", short),
        commitId = CommitId("${short}00000000000000000000000000000000000000"),
        underlyingDescription = ""
    )

    @Test
    fun `no context says nothing`() {
        event.contextRepo shouldBe null
    }

    @Test
    fun `the focused log row names the repo`() {
        every { event.getData(JujutsuDataKeys.LOG_ENTRY) } returns entry(repoB, "bb")
        event.contextRepo shouldBe repoB
    }

    @Test
    fun `a log selection within one repo names it, one spanning repos does not`() {
        every { event.getData(JujutsuDataKeys.LOG_ENTRIES) } returns listOf(entry(repoA, "aa"), entry(repoA, "ab"))
        event.contextRepo shouldBe repoA

        every { event.getData(JujutsuDataKeys.LOG_ENTRIES) } returns listOf(entry(repoA, "aa"), entry(repoB, "bb"))
        event.contextRepo shouldBe null
    }

    @Test
    fun `a context-less multi-repo project is ambiguous, never the first repo`() {
        chooseRepo(event.contextRepo, listOf(repoA, repoB)) shouldBe RepoChoice.Ambiguous
        chooseRepo(event.contextRepo, listOf(repoA)) shouldBe RepoChoice.Chosen(repoA)
    }

    @Test
    fun `only an unchosen repo has a reason to be unavailable`() {
        RepoChoice.Chosen(repoA).unavailableReason() shouldBe null
        RepoChoice.None.unavailableReason() shouldBe "No Jujutsu repository in this project"
        (RepoChoice.Ambiguous.unavailableReason() ?: "").startsWith("Several Jujutsu repositories") shouldBe true
    }
}
