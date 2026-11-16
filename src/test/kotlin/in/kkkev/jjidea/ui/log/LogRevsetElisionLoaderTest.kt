package `in`.kkkev.jjidea.ui.log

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
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * jj-idea-5syz (GitHub #131): a log revset that excludes commits leaves some loaded rows with an absent parent. The
 * loader asks jj for that parent's nearest in-revset ancestor (once per generation) and lays the edge out as elided.
 */
@Tag("platform")
@TestApplication
@RunInEdt
class LogRevsetElisionLoaderTest {
    private val projectFx = projectFixture()

    @AfterEach
    fun cleanup() {
        JujutsuSettings.getInstance(projectFx.get()).state.logRevset = "all()"
        drainBackgroundLoads(2_000)
    }

    private class FakeLogService(private val bridge: Map<ChangeId, List<ChangeId>>) :
        LogService by mockk(relaxed = true) {
        val asked = CopyOnWriteArrayList<Collection<ChangeId>>()

        override fun getElidedAncestors(
            scope: Revset,
            ids: Collection<ChangeId>
        ): Result<Map<ChangeId, List<ChangeId>>> {
            asked += ids.toList()
            return Result.success(ids.filter { it in bridge }.associateWith { bridge.getValue(it) })
        }
    }

    private fun id(name: String) = ChangeId(name, name)

    /** v's parent "gap" is excluded by the revset (never loaded); zv is the nearest included ancestor. */
    private fun setUp(): Triple<JujutsuRepository, FakeLogService, UnifiedJujutsuLogDataLoader> {
        val repo = mockk<JujutsuRepository>(relaxed = true)
        every { repo.displayName } returns "a"
        every { repo.directory } returns mockk<VirtualFile>(relaxed = true) { every { path } returns "/fake/a" }
        fun entry(name: String, vararg parents: String) = LogEntry(
            repo = repo,
            id = id(name),
            commitId = CommitId("commit-$name"),
            underlyingDescription = name,
            parentIds = parents.map { id(it) }
        )
        val rows = listOf(entry("v", "gap"), entry("k", "zv"), entry("zv"))
        val service = FakeLogService(mapOf(id("gap") to listOf(id("zv"))))
        every { repo.logService } returns service
        every { repo.logCache } returns mockk<LogCache>(relaxed = true) {
            every { reload() } returns rows
            every { all } returns rows
        }
        val panel = mockk<CommitTablePanel<UnifiedJujutsuLogDataLoader.Data>>(relaxed = true)
        every { panel.onDataLoaded(any()) } answers { published = firstArg() }
        val loader = UnifiedJujutsuLogDataLoader(projectFx.get(), { listOf(repo) }, panel)
            .also { it.trickleEnabled = false }
        return Triple(repo, service, loader)
    }

    private var published: UnifiedJujutsuLogDataLoader.Data? = null

    @Test
    fun `an excluded parent is bridged with an elided edge after the initial load`() {
        val settings = JujutsuSettings.getInstance(projectFx.get())
        settings.state.logRevset = "" // jj's own revsets.log: Revset.Default
        val (repo, service, loader) = setUp()

        loader.loadCommits()
        drainBackgroundLoads(1_000)

        val v = published!!.graphNodes.getValue(ChangeKey(repo, id("v")))
        v.elidedParents shouldBe setOf(ChangeKey(repo, id("zv")))
        v.unresolvedParents.shouldBeEmpty()
        service.asked shouldHaveSize 1
        service.asked.single().map { it.full } shouldBe listOf("gap")
    }

    @Test
    fun `a refresh that falls back to a full reload re-asks once and keeps the edge bridged`() {
        val settings = JujutsuSettings.getInstance(projectFx.get())
        settings.state.logRevset = ""
        val (repo, service, loader) = setUp()

        loader.loadCommits()
        drainBackgroundLoads(1_000)
        loader.refresh() // not paged (Revset.Default), so this is a full reload: a new bridge generation
        drainBackgroundLoads(1_000)

        service.asked shouldHaveSize 2 // one query per generation, never one per merge
        published!!.graphNodes.getValue(ChangeKey(repo, id("v"))).elidedParents shouldBe
            setOf(ChangeKey(repo, id("zv")))
    }

    @Test
    fun `an explicit refresh asks again`() {
        val settings = JujutsuSettings.getInstance(projectFx.get())
        settings.state.logRevset = ""
        val (_, service, loader) = setUp()

        loader.loadCommits()
        drainBackgroundLoads(1_000)
        loader.forceRefresh()
        drainBackgroundLoads(1_000)

        service.asked shouldHaveSize 2
    }
}
