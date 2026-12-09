package `in`.kkkev.jjidea.ui.history

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.LogService
import `in`.kkkev.jjidea.settings.JujutsuSettings
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

class JujutsuFileHistoryDataLoaderTest {
    private val filePath = mockk<FilePath> {
        every { path } returns "/repo/file.kt"
    }

    @Test
    fun `loadFileHistoryEntries queries ALL_ANCESTORS with provided limit`() {
        val logService = mockk<LogService>()
        val repo = mockk<JujutsuRepository> {
            every { this@mockk.logService } returns logService
        }
        val entry = LogEntry(
            repo = repo,
            id = ChangeId("abc12345", "ab"),
            commitId = CommitId("def67890", "de"),
            underlyingDescription = "Update file"
        )
        every {
            logService.getLog(Expression.ALL_ANCESTORS, listOf(filePath), limit = 150)
        } returns Result.success(listOf(entry))

        val loaded = loadFileHistoryEntries(repo, filePath, limit = 150)

        loaded shouldBe listOf(entry)
        verify(exactly = 1) {
            logService.getLog(Expression.ALL_ANCESTORS, listOf(filePath), limit = 150)
        }
    }

    @Test
    fun `fileHistoryLimitFor reads per-repo logChangeLimit from JujutsuSettings`() {
        val settings = mockk<JujutsuSettings>()
        val project = mockk<Project> {
            every { getService(JujutsuSettings::class.java) } returns settings
        }
        val repo = mockk<JujutsuRepository> {
            every { this@mockk.project } returns project
        }
        every { settings.logChangeLimit(repo) } returns 300

        fileHistoryLimitFor(repo) shouldBe 300
    }

    @Test
    fun `fileHistoryLimitFor returns null when settings absent or limit non-positive`() {
        val noSettingsProject = mockk<Project> {
            every { getService(JujutsuSettings::class.java) } returns null
        }
        val repoWithoutSettings = mockk<JujutsuRepository> {
            every { project } returns noSettingsProject
        }
        fileHistoryLimitFor(repoWithoutSettings) shouldBe null

        val settings = mockk<JujutsuSettings>()
        val project = mockk<Project> {
            every { getService(JujutsuSettings::class.java) } returns settings
        }
        val repoWithZero = mockk<JujutsuRepository> {
            every { this@mockk.project } returns project
        }
        every { settings.logChangeLimit(repoWithZero) } returns 0
        fileHistoryLimitFor(repoWithZero) shouldBe null
    }
}
