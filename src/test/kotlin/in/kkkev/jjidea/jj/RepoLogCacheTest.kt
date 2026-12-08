package `in`.kkkev.jjidea.jj

import com.intellij.openapi.project.Project
import `in`.kkkev.jjidea.settings.JujutsuSettings
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class RepoLogCacheTest {
    private lateinit var repo: JujutsuRepository
    private lateinit var logService: LogService
    private lateinit var project: Project
    private lateinit var cache: RepoLogCache

    @BeforeEach
    fun setup() {
        logService = mockk()
        // project must be a relaxed mock so that the RepoLogCache init block's
        // messageBus.connect().subscribe() calls succeed without a real platform.
        project = mockk<Project>(relaxed = true)
        repo = mockk {
            every { this@mockk.project } returns this@RepoLogCacheTest.project
            every { this@mockk.logService } returns this@RepoLogCacheTest.logService
            every { displayName } returns "test-repo"
        }
        cache = RepoLogCache(repo)
    }

    /** Stubs [JujutsuSettings.getInstance] for tests that exercise the [LogCache.all] path. */
    private fun stubSettings(logRevset: String = "", logChangeLimit: Int = 100): JujutsuSettings =
        mockk<JujutsuSettings>(relaxed = true).also { settings ->
            every { settings.logRevset(repo) } returns logRevset
            every { settings.logChangeLimit(repo) } returns logChangeLimit
            every { project.getService(JujutsuSettings::class.java) } returns settings
        }

    // ─── helpers ─────────────────────────────────────────────────────────────

    private fun entry(
        id: String,
        commitId: String = "commit-$id",
        bookmarks: List<Bookmark> = emptyList(),
        immutable: Boolean = false,
        parentIds: List<String> = emptyList(),
        hidden: Boolean = false
    ) = LogEntry(
        repo = repo,
        id = ChangeId(id, id, null),
        commitId = CommitId(commitId),
        underlyingDescription = "desc $id",
        bookmarks = bookmarks,
        parentIds = parentIds.map { ChangeId(it, it, null) },
        immutable = immutable,
        isHidden = hidden
    )

    private fun bookmark(name: String) = Bookmark(name, tracked = true)

    // ─── store / get ─────────────────────────────────────────────────────────

    @Test
    fun `get by change id returns stored entry`() {
        val e = entry("aaa")
        cache.store(listOf(e))

        cache[e.id] shouldBe e
    }

    @Test
    fun `get by commit id returns stored entry`() {
        val e = entry("aaa")
        cache.store(listOf(e))

        cache[e.commitId] shouldBe e
    }

    @Test
    fun `storing a hidden commit does not replace the visible commit with the same change id`() {
        val visible = entry("aaa", commitId = "visible")
        val hidden = entry("aaa", commitId = "hidden", hidden = true)
        cache.store(listOf(visible))

        cache.store(listOf(hidden))

        cache[visible.id] shouldBe visible
        cache[visible.commitId] shouldBe visible
    }

    @Test
    fun `a commit id miss is fetched by its full id, not its possibly ambiguous short form`() {
        val hidden = entry("aaa", commitId = "d1ad588478f0", hidden = true)
        val shortId = CommitId("d1ad588478f0", "d1")
        every { logService.getLog(revset = RevisionExpression("d1ad588478f0"), quiet = true) } returns
            Result.success(listOf(hidden))

        cache[shortId] shouldBe hidden
    }

    @Test
    fun `get by bookmark name returns stored entry`() {
        val bm = bookmark("main")
        val e = entry("aaa", bookmarks = listOf(bm))
        cache.store(listOf(e))

        cache[bm.name] shouldBe e
    }

    @Test
    fun `get by change id falls back to logService on miss and stores result`() {
        val e = entry("zzz")
        every { logService.getLog(revset = e.id, quiet = true) } returns Result.success(listOf(e))

        val result = cache[e.id]

        result shouldBe e
        // second call should be served from cache — no extra logService calls
        cache[e.id] shouldBe e
        verify(exactly = 1) { logService.getLog(revset = e.id, quiet = true) }
    }

    @Test
    fun `get by change id throws when logService returns empty`() {
        val id = ChangeId("missing", "missing", null)
        every { logService.getLog(revset = id, quiet = true) } returns Result.success(emptyList())

        shouldThrow<IllegalArgumentException> { cache[id] }
    }

    @Test
    fun `all throws when logService returns failure`() {
        val cause = RuntimeException("jj not found")
        stubSettings()
        // cache is empty → snapshot() is null → all calls fetch(Revset.Default, limit=100)
        every { logService.getLog(revset = Revset.Default, limit = 100) } returns Result.failure(cause)

        val thrown = shouldThrow<RuntimeException> { cache.all }
        thrown.message shouldBe "jj not found"
    }

    @Test
    fun `get throws original exception when logService returns failure`() {
        val id = ChangeId("aaa", "aaa", null)
        val cause = RuntimeException("jj not found")
        every { logService.getLog(revset = id, quiet = true) } returns Result.failure(cause)

        val thrown = shouldThrow<RuntimeException> { cache[id] }
        thrown.message shouldBe "jj not found"
    }

    // ─── bookmark index correctness ───────────────────────────────────────────

    @Test
    fun `bookmark index updated when bookmark moves to another entry`() {
        val bm = bookmark("main")
        val entryA = entry("aaa", bookmarks = listOf(bm))
        val entryB = entry("bbb", bookmarks = listOf(bm))

        cache.store(listOf(entryA))
        cache[bm.name] shouldBe entryA

        // bookmark moves: re-store a fresh batch where main is on B, A has no bookmarks
        cache.store(listOf(entry("aaa"), entryB))
        cache[bm.name] shouldBe entryB
    }

    @Test
    fun `bookmark index cleared when bookmark is removed from immutable entry`() {
        val bm = bookmark("trunk")
        val entryA = entry("aaa", immutable = true, bookmarks = listOf(bm))
        cache.store(listOf(entryA))

        // re-store the same change id without the bookmark (e.g. after jj bookmark delete + refresh)
        cache.store(listOf(entry("aaa", immutable = true)))

        // byBookmark should no longer point at entryA; fallback hits logService, returns empty → throws
        every { logService.getLog(revset = bm.name, quiet = true) } returns Result.success(emptyList())
        shouldThrow<IllegalArgumentException> { cache[bm.name] }
    }

    // ─── clear ───────────────────────────────────────────────────────────────

    @Nested
    inner class `clear` {
        @Test
        fun `evicts mutable and immutable entries alike`() {
            val mutableE = entry("mut", immutable = false)
            val immutableE = entry("imm", immutable = true)
            cache.store(listOf(mutableE, immutableE))

            cache.clear()

            // After clear both fall through to logService; stub them to return empty → throws
            every { logService.getLog(revset = mutableE.id, quiet = true) } returns Result.success(emptyList())
            every { logService.getLog(revset = immutableE.id, quiet = true) } returns Result.success(emptyList())

            shouldThrow<IllegalArgumentException> { cache[mutableE.id] }
            shouldThrow<IllegalArgumentException> { cache[immutableE.id] }
        }

        @Test
        fun `get by bookmark throws after clear (no stale index)`() {
            val bm = bookmark("main")
            val e = entry("aaa", immutable = true, bookmarks = listOf(bm))
            cache.store(listOf(e))

            cache.clear()

            every { logService.getLog(revset = bm.name, quiet = true) } returns Result.success(emptyList())
            shouldThrow<IllegalArgumentException> { cache[bm.name] }
        }

        @Test
        fun `get by commit id throws after clear (no stale index)`() {
            val e = entry("aaa", immutable = true)
            cache.store(listOf(e))

            cache.clear()

            every { logService.getLog(revset = RevisionExpression(e.commitId.full), quiet = true) } returns
                Result.success(emptyList())
            shouldThrow<IllegalArgumentException> { cache[e.commitId] }
        }

        @Test
        fun `after clear, re-stored entry is returned correctly`() {
            val e = entry("aaa")
            cache.store(listOf(e))
            cache.clear()

            val fresh = entry("aaa", commitId = "commit-aaa-fresh")
            cache.store(listOf(fresh))

            cache[e.id]?.commitId shouldBe fresh.commitId
        }
    }

    // ─── ordering / deduplication ─────────────────────────────────────────────

    @Test
    fun `all topologically sorts a cold fetch, children before parents, even if jj log emitted parent first`() {
        // Root/immutable commit intentionally listed FIRST, as if jj log CLI output (or the
        // configured revset) didn't already put children first - all() must not trust that
        // order as-is, since UnifiedJujutsuLogDataLoader's warm-cache path always re-sorts
        // before storing, and every consumer of logCache.all (RebaseDialog, DuplicateDialog,
        // etc.) relies on the same "children before parents" guarantee for both display order
        // and CommitGraphBuilder's layout.
        val root = entry("root", immutable = true)
        val child = entry("child", parentIds = listOf("root"))
        stubSettings()
        every { logService.getLog(revset = Revset.Default, limit = 100) } returns Result.success(listOf(root, child))

        val result = cache.all

        result shouldBe listOf(child, root)
    }

    @Test
    fun `store deduplicates orderedIds when same entry is re-stored`() {
        val e = entry("aaa")
        cache.store(listOf(e))
        val updated = entry("aaa", commitId = "commit-aaa-v2")
        cache.store(listOf(updated))

        // Should return the latest version
        cache[e.id] shouldNotBe null
        cache[e.id]?.commitId shouldBe updated.commitId
    }

    @Test
    fun `re-storing a cached entry keeps its position but refreshes its data`() {
        val a = entry("a")
        val b = entry("b")
        val c = entry("c")
        cache.store(listOf(a, b, c))
        val a2 = entry("a", commitId = "commit-a-v2")
        cache.store(listOf(a2))

        cache.all shouldBe listOf(a2, b, c)
    }

    @Test
    fun `fetching the working copy by revision does not move it`() {
        val wc = entry("wc", parentIds = listOf("p"))
        val p = entry("p")
        cache.store(listOf(wc, p))
        val wc2 = entry("wc", commitId = "commit-wc-v2", parentIds = listOf("p"))
        every { logService.getLog(revset = WorkingCopy, quiet = true) } returns Result.success(listOf(wc2))

        cache[WorkingCopy] shouldBe wc2

        cache.all shouldBe listOf(wc2, p)
    }

    @Test
    fun `replace swaps contents and order and drops old indexes`() {
        val old = entry("old", bookmarks = listOf(bookmark("gone")))
        cache.store(listOf(old))
        val x = entry("x")
        val y = entry("y")

        cache.replace(listOf(y, x))

        cache.all shouldBe listOf(y, x)
        every { logService.getLog(revset = any<Revision>(), quiet = true) } returns Result.success(emptyList())
        shouldThrow<IllegalArgumentException> { cache[BookmarkName("gone")] }
    }

    // ─── loadContext ─────────────────────────────────────────────────────────

    @Test
    fun `loadContext builds its revset from the full id, not the short prefix`() {
        // short is a shortest-unique-prefix computed at fetch time; it can stop being unique by
        // the time it's substituted into a later revset, which jj then rejects as ambiguous
        // (GitHub #76). The revset passed to logService must always use the full id, wrapped in
        // present(...) so a since-vanished id resolves to empty rather than erroring (also #76).
        val id = ChangeId(full = "qpvuntsmwlrtwvpypxzvwprnnpnqrkukntxp", short = "q")
        val target = "present(${id.full})"
        val expectedRevset = Expression(
            "ancestors($target, 5) | $target | descendants($target, 5)"
        )
        every { logService.getLog(revset = expectedRevset, quiet = false) } returns Result.success(emptyList())

        cache.loadContext(id, window = 5)

        verify(exactly = 1) { logService.getLog(revset = expectedRevset, quiet = false) }
    }

    @Test
    fun `loadContext with window 0 fetches only the target revision`() {
        // jj-idea-isnf: window 0 degenerates to the bare target id, skipping the
        // ancestors()/descendants() clauses entirely rather than calling them with 0.
        val id = ChangeId(full = "qpvuntsmwlrtwvpypxzvwprnnpnqrkukntxp", short = "q")
        val expectedRevset = Expression("present(${id.full})")
        every { logService.getLog(revset = expectedRevset, quiet = false) } returns Result.success(emptyList())

        cache.loadContext(id, window = 0)

        verify(exactly = 1) { logService.getLog(revset = expectedRevset, quiet = false) }
    }

    @Test
    fun `loadContext returns empty when the revision no longer exists`() {
        // GitHub #76: the change was abandoned/rewritten since it was rendered. present(...) in
        // the revset makes jj itself report success with an empty result rather than an error, so
        // this must not throw.
        val id = ChangeId(full = "qpvuntsmwlrtwvpypxzvwprnnpnqrkukntxp", short = "q")
        val target = "present(${id.full})"
        val expectedRevset = Expression("ancestors($target, 10) | $target | descendants($target, 10)")
        every { logService.getLog(revset = expectedRevset, quiet = false) } returns Result.success(emptyList())

        cache.loadContext(id) shouldBe emptyList()
    }

    // ─── reload ───────────────────────────────────────────────────────────────

    @Test
    fun `reload order is the fetched order even if an entry is stored during the fetch`() {
        val child = entry("child", parentIds = listOf("p"))
        val p = entry("p", immutable = true)
        stubSettings()
        every { logService.getLog(revset = Revset.Default, limit = 100) } answers {
            cache.store(listOf(child)) // concurrent store (e.g. a working-copy refresh) mid-fetch
            Result.success(listOf(p, child))
        }

        cache.reload() shouldBe listOf(child, p)

        cache.all shouldBe listOf(child, p)
    }

    @Test
    fun `reload evicts existing entries and re-fetches from logService`() {
        val old = entry("aaa")
        cache.store(listOf(old))

        val fresh = entry("bbb")
        stubSettings()
        // cache is empty after clear → all calls fetch(Revset.Default, limit=100) via stubbed settings
        every { logService.getLog(revset = Revset.Default, limit = 100) } returns Result.success(listOf(fresh))

        val result = cache.reload()

        // Returns the freshly fetched entries and has stored them
        result shouldBe listOf(fresh)
        cache[fresh.id] shouldBe fresh
        // Old entry was evicted (clear was called before re-fetch)
        cache.all.none { it.id == old.id } shouldBe true
        verify(exactly = 1) { logService.getLog(revset = Revset.Default, limit = 100, filePaths = emptyList()) }
    }
}
