package `in`.kkkev.jjidea.vcs.history

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsConfiguration
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.FileChange
import `in`.kkkev.jjidea.jj.FileRevision
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.LogService
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

class JujutsuHistoryProviderTest {
    private val filePath = mockk<FilePath> {
        every { path } returns "/repo/file.kt"
    }

    private fun setupRepo(logService: LogService): JujutsuRepository = mockk {
        every { this@mockk.logService } returns logService
        every { gitRemotes } returns emptyList()
    }

    private fun sampleRevision(repo: JujutsuRepository): FileRevision = FileRevision(
        logEntry = LogEntry(
            repo = repo,
            id = ChangeId("abc12345", "ab"),
            commitId = CommitId("def67890", "de"),
            underlyingDescription = "Edit file"
        ),
        fileChangeStatus = FileChange.Status.MODIFIED
    )

    @Test
    fun `createSessionFor queries ALL_ANCESTORS with VcsConfiguration limit`() {
        val vcsConfig = VcsConfiguration().apply {
            LIMIT_HISTORY = true
            MAXIMUM_HISTORY_ROWS = 250
        }
        val project = mockk<Project> {
            every { getService(VcsConfiguration::class.java) } returns vcsConfig
        }
        val logService = mockk<LogService>()
        val repo = setupRepo(logService)
        every {
            logService.getLogAndFileStatuses(Expression.ALL_ANCESTORS, filePath, 250)
        } returns Result.success(listOf(sampleRevision(repo)))

        val provider = JujutsuHistoryProvider(project) { repo }
        val session = provider.createSessionFor(filePath)

        session.shouldNotBeNull()
        session.revisionList.size shouldBe 1
        verify(exactly = 1) {
            logService.getLogAndFileStatuses(Expression.ALL_ANCESTORS, filePath, 250)
        }
    }

    @Test
    fun `createSessionFor omits limit when VcsConfiguration LIMIT_HISTORY is disabled`() {
        val vcsConfig = VcsConfiguration().apply {
            LIMIT_HISTORY = false
            MAXIMUM_HISTORY_ROWS = 250
        }
        val project = mockk<Project> {
            every { getService(VcsConfiguration::class.java) } returns vcsConfig
        }
        val logService = mockk<LogService>()
        val repo = setupRepo(logService)
        every {
            logService.getLogAndFileStatuses(Expression.ALL_ANCESTORS, filePath, null)
        } returns Result.success(listOf(sampleRevision(repo)))

        val provider = JujutsuHistoryProvider(project) { repo }
        val session = provider.createSessionFor(filePath)

        session.shouldNotBeNull()
        verify(exactly = 1) {
            logService.getLogAndFileStatuses(Expression.ALL_ANCESTORS, filePath, null)
        }
    }

    @Test
    fun `historyLimitFor returns null when VcsConfiguration service is absent or non-positive`() {
        val noServiceProject = mockk<Project> {
            every { getService(VcsConfiguration::class.java) } returns null
        }
        historyLimitFor(noServiceProject) shouldBe null

        val zeroLimitConfig = VcsConfiguration().apply {
            LIMIT_HISTORY = true
            MAXIMUM_HISTORY_ROWS = 0
        }
        val zeroLimitProject = mockk<Project> {
            every { getService(VcsConfiguration::class.java) } returns zeroLimitConfig
        }
        historyLimitFor(zeroLimitProject) shouldBe null
    }
}
