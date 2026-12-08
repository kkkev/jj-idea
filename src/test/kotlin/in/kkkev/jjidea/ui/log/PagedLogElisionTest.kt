package `in`.kkkev.jjidea.ui.log

import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogCache
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.LogService
import `in`.kkkev.jjidea.jj.Revset
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.common.CommitTablePanel
import `in`.kkkev.jjidea.util.drainBackgroundLoads
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * jj-idea-p5pq (GitHub #131 follow-up): elided edges on rows that page in after the first page.
 *
 * The fake log is a chain `r0..r(n-1)` in which every row's only parent `x<i>` is excluded by the log revset;
 * jj's nearest in-revset ancestor of `x<i>` is the next row `r<i+1>` - the shape of a trunk with a branch point
 * per row. Every excluded id is answered, as `CliLogService.getElidedAncestors` now does however many it is given
 * (ElidedAncestorsContractTest covers that against real jj); this test is the loader's side - rows on later pages are
 * bridged, and each parent is asked about once.
 */
@Tag("platform")
@TestApplication
@RunInEdt
class PagedLogElisionTest {
    private val projectFx = projectFixture()
    private val pageSize = 10

    @AfterEach
    fun cleanup() {
        JujutsuSettings.getInstance(projectFx.get()).state.logRevset = "all()"
        drainBackgroundLoads(2_000)
    }

    private fun row(i: Int) = ChangeId("r$i", "r$i")

    private fun excluded(i: Int) = ChangeId("x$i", "x$i")

    private class FakeLogService(private val chain: List<LogEntry>) :
        LogService by mockk(relaxed = true) {
        val asked = mutableListOf<ChangeId>()

        override fun getLogHeads(revset: Revset, quiet: Boolean): Result<List<ChangeId>> =
            Result.success(listOf(chain.first().id))

        // A page is the chain from the earliest wanted row; an excluded id x<i> stands for its nearest in-revset
        // ancestor r<i+1>, as `base & (frontier | ancestors(frontier))` does in jj.
        override fun getLog(
            revset: Revset,
            filePaths: List<FilePath>,
            limit: Int?,
            quiet: Boolean
        ): Result<List<LogEntry>> {
            val ids = Regex("""present\(([^)]+)\)""").findAll(revset.toString()).map { it.groupValues[1] }.toSet()
            val start = ids.mapNotNull { id ->
                when {
                    id.startsWith("x") -> id.drop(1).toIntOrNull()?.plus(1)
                    else -> chain.indexOfFirst { it.id.full == id }.takeIf { it >= 0 }
                }
            }.minOrNull() ?: return Result.success(emptyList())
            return Result.success(chain.drop(start).take(limit ?: chain.size))
        }

        override fun getElidedAncestors(
            scope: Revset,
            ids: Collection<ChangeId>
        ): Result<Map<ChangeId, List<ChangeId>>> {
            asked += ids
            return Result.success(
                ids.associateWith {
                    listOf(ChangeId("r${it.full.drop(1).toInt() + 1}", "r${it.full.drop(1).toInt() + 1}"))
                }
            )
        }
    }

    private class Fake(val repo: JujutsuRepository, val service: FakeLogService)

    private fun fakeRepo(length: Int): Fake {
        val repo = mockk<JujutsuRepository>(relaxed = true)
        every { repo.displayName } returns "a"
        every { repo.directory } returns mockk<VirtualFile>(relaxed = true) { every { path } returns "/fake/a" }
        val chain = (0 until length).map { i ->
            LogEntry(
                repo = repo,
                id = row(i),
                commitId = CommitId("commit-r$i"),
                underlyingDescription = "desc $i",
                parentIds = if (i == length - 1) emptyList() else listOf(excluded(i))
            )
        }
        val service = FakeLogService(chain)
        every { repo.logService } returns service
        every { repo.logCache } returns mockk<LogCache>(relaxed = true)
        return Fake(repo, service)
    }

    private var published: UnifiedJujutsuLogDataLoader.Data? = null

    private fun loaded(fake: Fake): UnifiedJujutsuLogDataLoader {
        JujutsuSettings.getInstance(projectFx.get()).state.logRevset = "present(@)" // explicit, so the log pages
        val panel = mockk<CommitTablePanel<UnifiedJujutsuLogDataLoader.Data>>(relaxed = true)
        every { panel.onDataLoaded(any()) } answers { published = firstArg() }
        val loader = UnifiedJujutsuLogDataLoader(projectFx.get(), { listOf(fake.repo) }, panel)
        loader.trickleEnabled = false
        loader.pageRows = pageSize
        loader.loadCommits()
        drainBackgroundLoads(1_000)
        return loader
    }

    private fun elidedTargetOf(fake: Fake, i: Int) =
        published!!.graphNodes[ChangeKey(fake.repo, row(i))]?.elidedParents

    @Test
    fun `a row on a later page gets its elided edge`() {
        val fake = fakeRepo(length = 80)
        val loader = loaded(fake)

        loader.loadMore()
        drainBackgroundLoads(1_000)

        (10 until 19).forEach { elidedTargetOf(fake, it) shouldBe setOf(ChangeKey(fake.repo, row(it + 1))) }
    }

    @Test
    fun `every excluded parent is asked about once across pages`() {
        val fake = fakeRepo(length = 80)
        val loader = loaded(fake)

        loader.loadMore()
        drainBackgroundLoads(1_000)

        fake.service.asked.size shouldBe fake.service.asked.toSet().size
        (0 until 19).forEach { fake.service.asked shouldContain excluded(it) }
    }
}
