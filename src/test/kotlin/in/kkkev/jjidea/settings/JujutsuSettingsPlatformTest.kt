package `in`.kkkev.jjidea.settings

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import `in`.kkkev.jjidea.jj.JujutsuRepository
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("platform")
@TestApplication
class JujutsuSettingsPlatformTest {
    private val project = projectFixture()

    @Test
    fun `settings service is available and has default state`() {
        val settings = JujutsuSettings.getInstance(project.get())
        settings.state.logChangeLimit shouldBe 500
    }

    @Test
    fun `application settings service is available and has default state`() {
        val appSettings = JujutsuApplicationSettings.getInstance()
        appSettings.state.jjExecutablePath shouldBe "jj"
    }

    // ── disableIgnoredFileScanning global-default fallback (jj-idea-ixju) ───────

    @AfterEach
    fun resetAppSettings() {
        JujutsuApplicationSettings.getInstance().state.disableIgnoredFileScanning = false
    }

    @Test
    fun `disableIgnoredFileScanning returns false when no override and no global default`() {
        val settings = JujutsuSettings.getInstance(project.get())
        settings.disableIgnoredFileScanning(mockRepo("/repo")) shouldBe false
    }

    @Test
    fun `disableIgnoredFileScanning falls back to global default when no repo override exists`() {
        JujutsuApplicationSettings.getInstance().state.disableIgnoredFileScanning = true
        val settings = JujutsuSettings.getInstance(project.get())
        settings.disableIgnoredFileScanning(mockRepo("/repo")) shouldBe true
    }

    @Test
    fun `disableIgnoredFileScanning per-repo false override wins over global default true`() {
        JujutsuApplicationSettings.getInstance().state.disableIgnoredFileScanning = true
        val settings = JujutsuSettings.getInstance(project.get())
        val repo = mockRepo("/repo")
        settings.state.repositoryOverrides["/repo"] = RepositoryConfig(disableIgnoredFileScanning = false)
        settings.disableIgnoredFileScanning(repo) shouldBe false
    }

    @Test
    fun `disableIgnoredFileScanning uses defaults provider between per-repo override and global default`() {
        val disposable = Disposer.newDisposable()
        try {
            val provider = object : JujutsuSettingsDefaultsProvider {
                override fun defaultDisableIgnoredFileScanning(
                    project: Project,
                    repo: JujutsuRepository
                ): Boolean? = if (repo.directory.path == "/managed") true else null
            }
            ExtensionTestUtil.maskExtensions(
                JujutsuSettingsDefaultsProvider.EP_NAME,
                listOf(provider),
                disposable
            )
            val settings = JujutsuSettings.getInstance(project.get())
            settings.state.repositoryOverrides.clear()

            settings.disableIgnoredFileScanning(mockRepo("/managed")) shouldBe true
            settings.disableIgnoredFileScanning(mockRepo("/plain")) shouldBe false

            // Explicit per-repo override wins over the provider default.
            settings.state.repositoryOverrides["/managed"] =
                RepositoryConfig(disableIgnoredFileScanning = false)
            settings.disableIgnoredFileScanning(mockRepo("/managed")) shouldBe false
        } finally {
            JujutsuSettings.getInstance(project.get()).state.repositoryOverrides.clear()
            Disposer.dispose(disposable)
        }
    }

    // ── diffbaseStrategy / customDiffbaseRevset (jj-idea-fwea) ──────────────────
    // The resolver itself has no ApplicationManager dependency (see JujutsuSettingsTest for the
    // full override/fallback matrix); this just confirms the service exposes it end-to-end.

    @Test
    fun `diffbaseStrategy defaults to WORKING_COPY_PARENT via the real settings service`() {
        val settings = JujutsuSettings.getInstance(project.get())
        settings.diffbaseStrategy(mockRepo("/repo")) shouldBe DiffbaseStrategy.WORKING_COPY_PARENT
    }

    @Test
    fun `diffbaseStrategy per-repo override wins over the project default via the real settings service`() {
        val settings = JujutsuSettings.getInstance(project.get())
        val repo = mockRepo("/repo")
        settings.state.repositoryOverrides["/repo"] =
            RepositoryConfig(diffbaseStrategy = DiffbaseStrategy.IMMUTABLE_ANCESTOR)
        settings.diffbaseStrategy(repo) shouldBe DiffbaseStrategy.IMMUTABLE_ANCESTOR
    }

    private fun mockRepo(path: String): JujutsuRepository {
        val dir = mockk<VirtualFile>()
        every { dir.path } returns path
        val repo = mockk<JujutsuRepository>()
        every { repo.directory } returns dir
        return repo
    }
}
