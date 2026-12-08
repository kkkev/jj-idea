package `in`.kkkev.jjidea.ui.log

import com.intellij.concurrency.SensitiveProgressWrapper
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.util.concurrency.AppExecutorUtil
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.common.BackgroundDataLoader
import `in`.kkkev.jjidea.ui.common.CommitTablePanel
import `in`.kkkev.jjidea.ui.services.JujutsuNotifications
import `in`.kkkev.jjidea.util.runInBackground
import `in`.kkkev.jjidea.util.runLater
import kotlinx.datetime.Instant
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Loads commit log data from multiple repositories in parallel and updates the table model on EDT.
 *
 * Unified loader that:
 * - Loads commits from all provided repositories concurrently
 * - Merges results using topological sort (children before parents) with timestamp as tiebreaker
 * - Updates the table model and graph on EDT
 * - Subscribes to changeSelection for handling selection requests
 *
 * jj-idea-2c8k (GitHub #69): the main window is loaded a page at a time via [PagedLogWindow] instead of one full-limit
 * fetch — see docs/design/jj-idea-2c8k-paged-log-loading.md for the mechanism, its correctness
 * invariant, and validation data. [refresh] (the post-write path) only ever refetches page 1;
 * [forceRefresh] (explicit Refresh) re-walks every currently-loaded page, preserving scroll
 * depth; [loadMore] (scroll) fetches exactly one more page. Falls back to today's full
 * [LogCache.reload] per repo whenever paging isn't viable for that repo (the configured
 * revset is [Revset.Default], [PagedLogWindow.FRONTIER_CAP] would be exceeded, or a fetch fails).
 */
class UnifiedJujutsuLogDataLoader(
    private val project: Project,
    private val repositories: () -> Collection<JujutsuRepository>,
    private val panel: CommitTablePanel<Data>
) : BackgroundDataLoader(project, "Loading Jujutsu Commits") {
    private val graphBuilder = CommitGraphBuilder()

    data class Data(
        val entries: List<LogEntry>,
        val graphNodes: Map<ChangeKey, GraphNode>,
        val limit: Int,
        /** True when at least one repo is paged: [limit] is then a page size, not a hard cap. */
        val paged: Boolean = false,
        /**
         * Keys of the rows jj matched for the active filter (jj-idea-ehwm.3), or null when no filter
         * is active or nothing has been resolved yet. The log tab shows exactly these rows.
         */
        val filterMatches: Set<ChangeKey>? = null,
        /**
         * jj-idea-5syz: for each parent the log revset excludes, its nearest in-revset ancestors - see
         * [CommitGraphBuilder.buildGraph]. The panel feeds them back when it re-lays out a filtered view.
         */
        val elidedBridges: Map<ChangeKey, List<ChangeKey>> = emptyMap(),
        /**
         * jj-idea-6qmm: like [elidedBridges], but against the active filter's revset (Scope, search, chips) instead
         * of the log revset - the nearest in-filter ancestors of parents a filtered view cannot see. Empty without a
         * filter. The panel lays out its filtered graph with these layered over [elidedBridges].
         */
        val filterBridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
    )

    @Volatile
    private var lastLimit: Int = 0

    /**
     * jj-idea-5syz (GitHub #131): per repo, which parents the log revset excludes and where jj's `~` edge from each
     * leads. [classified] holds every parent already asked about (excluded or not), so each id costs one jj query
     * per generation; [targets] is the bridge destinations, which [chaseBaseStubs] must page towards even though
     * the paging frontier never lists them (it holds the excluded parent instead). Reset on [loadCommits],
     * [forceRefresh] and a revset change; deliberately not on [refresh], which would re-query up to a frontier's
     * worth of parents per post-write refresh. Written under [mergeLock]; concurrent collections because
     * [chaseBaseStubs] reads [targets] without it.
     */
    private class BridgeState(val scope: Revset) {
        val classified: MutableSet<ChangeId> = ConcurrentHashMap.newKeySet()
        val bridges = ConcurrentHashMap<ChangeId, List<ChangeId>>()
        val targets: MutableSet<ChangeId> = ConcurrentHashMap.newKeySet()
    }

    private val bridgeStateByRepo = ConcurrentHashMap<JujutsuRepository, BridgeState>()

    /**
     * Asks jj about the not-yet-classified parents of [newRows] that aren't [isLoaded], then returns every repo's
     * bridges as graph keys. Only needs a jj call when the log revset can exclude commits (never for `all()`) and
     * a new unresolved parent has appeared, so a steady-state merge costs O(new rows). Must run under [mergeLock].
     * A failed query leaves those parents on today's NOT_LOADED stubs.
     */
    private fun resolveBridges(
        newRows: List<LogEntry>,
        isLoaded: (ChangeKey) -> Boolean
    ): Map<ChangeKey, List<ChangeKey>> {
        val settings = JujutsuSettings.getInstance(project)
        for ((repo, rows) in newRows.groupBy { it.repo }) {
            val scope = settings.resolvedLogRevset(repo)
            val state = bridgeStateByRepo[repo]?.takeIf { it.scope == scope }
                ?: BridgeState(scope).also { bridgeStateByRepo[repo] = it }
            val candidates = rows.asSequence().flatMap { it.parentKeys.asSequence() }
                .filter { !isLoaded(it) }
                .mapNotNull { it.revision as? ChangeId }
                .filter { it !in state.classified }
                .distinct()
                .toList()
            bridgeCandidates(repo, state, candidates)
        }
        return bridgesAsKeys(bridgeStateByRepo)
    }

    /**
     * Asks jj about [candidates] (parents not yet in [state]) and records the answers in [state]. Every candidate is
     * recorded as asked, whatever jj answers, so it costs one query per generation. Cosmetic enrichment: whatever
     * goes wrong here (a jj failure, an unreadable revsets.log) must never fail the merge it decorates - those
     * parents just keep today's NOT_LOADED stubs.
     */
    private fun bridgeCandidates(repo: JujutsuRepository, state: BridgeState, candidates: List<ChangeId>) {
        if (candidates.isEmpty()) return
        val found = try {
            repo.logService.getElidedAncestors(state.scope, candidates).getOrElse {
                log.info("Elided-ancestor lookup failed for ${repo.displayName}: ${it.message}")
                emptyMap()
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            log.warn("Elided-ancestor lookup threw for ${repo.displayName}", e)
            emptyMap()
        }
        state.classified += candidates
        found.forEach { (excluded, ancestors) ->
            if (ancestors.isEmpty()) return@forEach
            state.bridges[excluded] = ancestors
            state.targets += ancestors
        }
    }

    private fun bridgesAsKeys(states: Map<JujutsuRepository, BridgeState>): Map<ChangeKey, List<ChangeKey>> =
        states.entries.flatMap { (repo, state) ->
            state.bridges.map { (excluded, ancestors) ->
                ChangeKey(repo, excluded) to ancestors.map { ChangeKey(repo, it) }
            }
        }.toMap()

    /** jj-idea-6qmm: per repo, the filter revset's bridge state; see [resolveFilterBridges]. Under [mergeLock]. */
    private val filterBridgeStateByRepo = ConcurrentHashMap<JujutsuRepository, BridgeState>()

    /**
     * jj-idea-6qmm (GitHub #131): the filtered view's elided edges. A visible (filter-matching) row's parent is often
     * neither visible nor loaded - the filter excludes it and only matches were paged in - so, as for the log revset,
     * only jj knows the nearest in-filter ancestor ([LogService.getElidedAncestors] against the compiled filter
     * revset). The parents worth asking about are the unloaded ones the filtered graph can reach: those of visible
     * rows, and of loaded hidden rows on a path from a visible row ([unloadedParentsReachableFrom]).
     *
     * Costs one walk over the loaded rows and one jj query per new unloaded parent per filter generation (the state is
     * replaced when the compiled revset changes), in ceil(n / 64) calls. Empty without a filter or before its first
     * result. Must run under [mergeLock].
     */
    private fun resolveFilterBridges(
        entries: List<LogEntry>,
        matches: Set<ChangeKey>?
    ): Map<ChangeKey, List<ChangeKey>> {
        val filter = filterState
        if (filter == null || matches == null) {
            filterBridgeStateByRepo.clear()
            return emptyMap()
        }
        val settings = JujutsuSettings.getInstance(project)
        val reachable = unloadedParentsReachableFrom(entries, matches)
        for ((repo, parents) in reachable.groupBy({
            it.repo
        }, { it.revision }).mapValues { (_, v) -> v.filterIsInstance<ChangeId>() }) {
            val scope = compileLogFilterRevset(settings.resolvedLogRevset(repo), filter) ?: continue
            val state = filterBridgeStateByRepo[repo]?.takeIf { it.scope == scope }
                ?: BridgeState(scope).also { filterBridgeStateByRepo[repo] = it }
            bridgeCandidates(repo, state, parents.filter { it !in state.classified }.distinct())
        }
        return bridgesAsKeys(filterBridgeStateByRepo)
    }

    // Per-repo expansion entries accumulated by navigation; keyed by repo identity.
    // Never discarded by loadCommits (which merges them back in, jj-idea-7rxm) — only cleared on
    // explicit Refresh (clearExpansions).
    private val expansionEntriesByRepo = ConcurrentHashMap<JujutsuRepository, List<LogEntry>>()

    // jj-idea-ehwm.3: the log tab's filters (search, chips, scope) compile to one revset per repo, which
    // is paged like the base log (see FilterPageCursor for why not with a PagedLogWindow). filterCursorByRepo
    // holds each repo's cursor (absent when the result came from the unpaged fallback), filterEntriesByRepo
    // an immutable snapshot of the rows fetched so far (what the merge reads, so it needn't touch the
    // thread-unsafe cursor). Both are replaced wholesale by applyFilter and re-walked by refresh; neither
    // is cleared by clearExpansions.
    private val filterCursorByRepo = ConcurrentHashMap<JujutsuRepository, FilterPageCursor>()
    private val filterEntriesByRepo = ConcurrentHashMap<JujutsuRepository, List<LogEntry>>()

    /** The filter the buckets above answer; null when none is active. */
    @Volatile
    private var filterState: LogFilterState? = null

    // Bumped by every applyFilter so a superseded run drops its result instead of overwriting a newer one.
    private val filterGeneration = AtomicInteger()

    // jj-idea-2c8k: per-repo paged-loading window state, present only for a repo currently being
    // paged (absent means "not paging this repo" - paging disabled, an unpageable revset, or a
    // fallback already happened - see loadPagedOrFallback/tryPagedForceRefresh).
    private val pagedWindowByRepo = ConcurrentHashMap<JujutsuRepository, PagedLogWindow>()

    // jj-idea-2570.9: the row limit [PageSizePolicy] chose for each repo's next page, from its last fetch.
    // Only read for pages after the first, so a stale value after a window reset is never used for page 1.
    private val nextLimitByRepo = ConcurrentHashMap<JujutsuRepository, Int>()

    // jj-idea-2c8k: PagedLogWindow is not thread-safe, and refresh()/forceRefresh()/loadMore()
    // can each be triggered from a different thread with no ordering guarantee between them
    // (a write's post-write refresh(), the toolbar's forceRefresh(), and the scroll listener's
    // loadMore() firing repeatedly in quick succession) - all three read-modify-write the same
    // per-repo PagedLogWindow. Without serialization this is a real ConcurrentModificationException
    // (found via manual testing: rapid scroll events each spawned an independent runInBackground
    // task racing on the same window's backing list). One lock per repo (not a single global
    // lock) so unrelated repos in a multi-root project don't serialize against each other.
    private val repoLocks = ConcurrentHashMap<JujutsuRepository, ReentrantLock>()
    private fun lockFor(repo: JujutsuRepository): ReentrantLock = repoLocks.computeIfAbsent(repo) { ReentrantLock() }

    // jj-idea-jnqi: serializes every read-modify-write of [snapshot] and graphBuilder's shared,
    // non-thread-safe layout engines (see CommitGraphBuilder.incrementalEngine's doc - "one
    // instance lays out one graph at a time" is a caller contract, not enforced). Every one of
    // mergeAndNotify()'s callers (loadMore, refresh, forceRefresh, loadExpanding,
    // applyFilter) runs on raw runInBackground (not BackgroundDataLoader's coalesced
    // executeInBackground - see that class's doc), so several merges can be in flight with no
    // ordering guarantee between them - AND loadCommits() itself must take this same lock
    // around its own snapshot/graphBuilder writes (bugfix: it originally didn't, so an eager
    // loadMore() prefetch firing before the initial load finished could race it on the same
    // graphBuilder instance).
    private val mergeLock = ReentrantLock()

    // jj-idea-jnqi: the merged entry set from the last mergeAndNotify() call, kept so a
    // loadMore()-shaped append can extend it instead of re-flattening every repo's logCache
    // and re-sorting/re-laying-out the whole thing from scratch. Mutated only under mergeLock.
    private var snapshot: MergedSnapshot? = null

    override fun load() = loadCommits()

    /** Seam for tests; production shows the per-root-deduped stale-workspace balloon (jj-idea-vwxu). */
    @Volatile
    internal var notifyStale: (Project, JujutsuRepository, RepositoryHealth) -> Unit =
        JujutsuNotifications::notifyUnreadableRoot

    /**
     * A stale working copy is an expected user condition (jj-idea-dndo, jj-idea-vwxu): log at INFO and offer the
     * "Update stale workspace" remedy via the balloon [notifyStale] shows, which is deduped per root and re-armed by
     * the next successful working-copy read. Any other failure keeps its WARN.
     */
    private fun reportRepoFailure(repo: JujutsuRepository, what: String, error: Throwable) {
        val health = classifyRepositoryFailure(error.message.orEmpty())
        if (health is RepositoryHealth.Stale) {
            log.info("$what for ${repo.displayName}: working copy is stale")
            runLater { notifyStale(project, repo, health) }
        } else {
            log.warn("$what for ${repo.displayName}: ${error.message}")
        }
    }

    /**
     * Hands [data] to the panel on the EDT. [readyAtNanos] is when the background work finished
     * (from [System.nanoTime]); logging the gap to this call separates "the EDT was busy" (project
     * open, indexing) from our own apply cost, which `perf: log-apply` measures on its own.
     */
    private fun notify(data: Data, readyAtNanos: Long? = null) {
        lastLimit = data.limit
        if (readyAtNanos != null) {
            val waitedMs = (System.nanoTime() - readyAtNanos) / 1_000_000
            log.info("perf: log-edt-wait took ${waitedMs}ms [rows=%,d]".format(data.entries.size))
        }
        panel.onDataLoaded(data)
        ensureTrickle()
        log.info("Table updated with ${data.entries.size} commits and graph layout")
    }

    /**
     * Load commits from all repositories in the background.
     */
    fun loadCommits() {
        val repos = repositories()
        val settings = JujutsuSettings.getInstance(project)
        val defaultLimit = settings.state.logChangeLimit

        if (repos.isEmpty()) {
            log.info("No repositories to load commits from")
            // jj-idea-jnqi bugfix: both snapshot and graphBuilder mutations must go through
            // mergeLock - see the doc on mergeLock's field and on graphBuilder's use below.
            mergeLock.withLock {
                snapshot = null
                graphBuilder.resetIncremental()
            }
            notify(Data(emptyList(), emptyMap(), defaultLimit))
            return
        }

        val entriesByRepo = ConcurrentHashMap<JujutsuRepository, List<LogEntry>>()
        val errors = ConcurrentHashMap<JujutsuRepository, Throwable>()
        var allEntries: List<LogEntry> = emptyList()
        var graphNodes: Map<ChangeKey, GraphNode> = emptyMap()
        var bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
        var filterBridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
        var readyAtNanos = System.nanoTime()

        executeInBackground(
            run = { indicator ->
                indicator.text = "Loading commits from ${repos.size} repositories..."
                indicator.isIndeterminate = false

                val latch = CountDownLatch(repos.size)

                repos.forEachIndexed { index, repo ->
                    runInBackground {
                        try {
                            // Each pooled thread runs under its own SensitiveProgressWrapper, not
                            // the parent indicator itself: that is already owned by this
                            // Task.Backgroundable's thread, and binding it again from these threads
                            // made CoreProgressManager report "already running under this
                            // indicator" as a data race. The wrapper is cancelled with the parent,
                            // so cancelling the load also kills the in-flight `jj log`
                            // (jj-idea-innq), not just the repos that haven't started yet.
                            ProgressManager.getInstance().runProcess(
                                {
                                    indicator.checkCanceled()
                                    indicator.text2 = "Loading from ${repo.displayName}..."
                                    indicator.fraction = index.toDouble() / repos.size

                                    val loadedEntries = loadFirstPageOrFallback(repo, settings)
                                    entriesByRepo[repo] = loadedEntries
                                    log.info("Loaded ${loadedEntries.size} commits from ${repo.displayName}")
                                },
                                SensitiveProgressWrapper(indicator)
                            )
                        } catch (e: ProcessCanceledException) {
                            log.info("Loading commits from $repo cancelled")
                        } catch (e: Exception) {
                            errors[repo] = e
                            reportRepoFailure(repo, "Exception loading commits", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                }

                if (!awaitCancellably(latch, indicator, TimeUnit.MINUTES.toMillis(5))) {
                    log.info("Loading commits cancelled while waiting for repositories")
                    throw ProcessCanceledException()
                }

                if (entriesByRepo.isEmpty() && errors.isNotEmpty()) {
                    val allStale = errors.values.all {
                        classifyRepositoryFailure(it.message.orEmpty()) is RepositoryHealth.Stale
                    }
                    val summary = "All repositories failed to load: ${errors.values.first().message}"
                    if (allStale) log.info(summary) else log.warn(summary)
                    return@executeInBackground
                }

                // The base rows were just reloaded from scratch, so bring any active filter's rows up to date too.
                rewalkFilters(repos)
                val filterRows = filterEntriesByRepo.values.flatten()
                // The expansions too (jj-idea-7rxm, GitHub #140): dropping them here made an annotation
                // click's target row vanish on any reload, scrolling the log back to a recent change.
                val expansionRows = expansionEntriesByRepo.values.flatten()
                val sorted = logOrder(
                    (entriesByRepo.values.flatten() + expansionRows + filterRows).distinctBy { it.key }
                )
                // jj-idea-jnqi bugfix: graphBuilder.buildGraph() and the snapshot write must be
                // one atomic unit under mergeLock, exactly like fastMergeAndNotify/
                // fullMergeAndNotify already do - loadCommits() previously called buildGraph()
                // (which mutates graphBuilder's shared incremental-engine state) *outside* the
                // lock, so a concurrently-running mergeAndNotify() (e.g. an eager loadMore()
                // prefetch firing before this initial load finishes) could race it on the same
                // engine instance.
                //
                // jj-idea-dii4: the corrections read and enrichment are under mergeLock too, so a
                // reapplyBookmarkCorrections() racing this load can't merge fresh references only
                // for this load to then overwrite the snapshot with the stale ones it read earlier.
                mergeLock.withLock {
                    val correctionsByRepo = bookmarkCorrectionsByRepo()
                    allEntries = sorted.map { entry ->
                        enrichBookmarks(entry, correctionsByRepo[entry.repo] ?: EMPTY_CORRECTIONS)
                    }
                    log.info("Merged ${allEntries.size} commits from ${entriesByRepo.size} repositories")
                    allEntries.groupBy { it.repo }.forEach { (repo, entries) -> repo.logCache.store(entries) }
                    // buildGraph() also reseeds graphBuilder's incremental engine (jj-idea-jnqi)
                    // for a later loadMore()'s appendGraph() to build on.
                    val loadedKeys = allEntries.mapTo(HashSet()) { it.key }
                    bridgeStateByRepo.clear()
                    filterBridgeStateByRepo.clear()
                    bridges = resolveBridges(allEntries) { it in loadedKeys }
                    filterBridges = resolveFilterBridges(allEntries, currentFilterMatches())
                    graphNodes = graphBuilder.buildGraph(allEntries, bridges)
                    snapshot = MergedSnapshot(
                        allEntries,
                        loadedKeys,
                        allEntries.minOfOrNull { it.sortTimestamp() } ?: Instant.DISTANT_FUTURE,
                        correctionsByRepo,
                        graphNodes = graphNodes,
                        filterMatches = currentFilterMatches(),
                        bridges = bridges,
                        filterBridges = filterBridges
                    )
                }
                readyAtNanos = System.nanoTime()
            },
            onSuccess = {
                // A cancelled wait throws ProcessCanceledException above, which routes to onCancel()
                // instead of here - so reaching onSuccess means the load actually completed.
                if (entriesByRepo.isEmpty() && errors.isNotEmpty()) return@executeInBackground
                notify(
                    Data(
                        allEntries,
                        graphNodes,
                        defaultLimit,
                        pagedWindowByRepo.isNotEmpty(),
                        currentFilterMatches(),
                        bridges,
                        filterBridges
                    ),
                    readyAtNanos
                )
            }
        )
    }

    /**
     * The initial page-1 load for one repo (also reused by [loadCommits] itself): a fresh
     * [PagedLogWindow] seeded and fetched for exactly one page when paging is enabled and viable
     * for this repo, else today's full [LogCache.reload]. Always leaves [repo]'s [LogCache] in
     * sync with whatever was loaded (paged or not), so [in.kkkev.jjidea.jj.LogCache.loadContext]
     * and friends keep working unchanged.
     */
    private fun loadFirstPageOrFallback(repo: JujutsuRepository, settings: JujutsuSettings): List<LogEntry> =
        lockFor(repo).withLock { loadFirstPageOrFallbackLocked(repo, settings) }

    private fun loadFirstPageOrFallbackLocked(repo: JujutsuRepository, settings: JujutsuSettings): List<LogEntry> {
        val revset = settings.resolvedLogRevset(repo)
        if (revset == Revset.Default) {
            // heads() of an *implicit* default revset has no revset syntax to express - can't
            // seed a frontier for it. Rare (the setting defaults to the explicit "all()").
            pagedWindowByRepo.remove(repo)
            return repo.logCache.reload()
        }
        val window = PagedLogWindow(revset, pageRows)
        val entries = fetchOnePage(repo, window)
        if (entries == null) {
            pagedWindowByRepo.remove(repo)
            return repo.logCache.reload()
        }
        pagedWindowByRepo[repo] = window
        repo.logCache.replace(entries)
        return entries
    }

    /**
     * Fetches exactly one more page into [window] — seeding first if it has no pages yet.
     * Returns `null` (leaving [window] unusable for this attempt) if the seed/fetch fails or the
     * frontier has grown too wide to safely query (jj-idea-2c8k's safety valve — see
     * [PagedLogWindow.FRONTIER_CAP] and docs/design/jj-idea-2c8k-paged-log-loading.md § "Where
     * it actually breaks"). Callers must fall back to a full reload for this repo on `null`.
     */
    private fun fetchOnePage(repo: JujutsuRepository, window: PagedLogWindow): List<LogEntry>? {
        if (window.pageCount == 0) {
            val heads = repo.logService.getLogHeads(window.baseRevset).getOrElse {
                reportRepoFailure(repo, "Failed to compute log heads", it)
                return null
            }
            window.seed(heads)
        }
        if (window.isExhausted) return window.entries
        if (window.frontierTooWide(PagedLogWindow.FRONTIER_CAP)) {
            log.warn(
                "Log frontier for ${repo.displayName} exceeded ${PagedLogWindow.FRONTIER_CAP} ids - " +
                    "falling back to a full reload for this refresh (see " +
                    "docs/design/jj-idea-2c8k-paged-log-loading.md § \"Where it actually breaks\")"
            )
            return null
        }
        // jj-idea-2570.9: page 1 is always the fixed first-page size; later pages are sized from how long
        // the previous fetch took (PageSizePolicy), so the budget holds on slow hardware and wide graphs.
        val limit = if (window.pageCount == 0) pageRows else nextLimitByRepo[repo] ?: pageRows
        val startNanos = clockNanos()
        val page = repo.logService.getLog(revset = window.pageRevset(), limit = limit).getOrElse {
            reportRepoFailure(repo, "Failed to fetch log page", it)
            return null
        }
        val fetchMs = (clockNanos() - startNanos) / 1_000_000
        window.recordPage(page, complete = page.size < limit)
        // A short page is the end of history, not a measurement of how fast `limit` rows fetch.
        if (page.size >= limit) {
            val next = PageSizePolicy.next(limit, fetchMs, pageRows, maxPageRows)
            nextLimitByRepo[repo] = next
            loadMoreDistance = next
            log.info("perf: log-page took ${fetchMs}ms [limit=%,d, next=%,d] (${repo.displayName})".format(limit, next))
        }
        return window.entries
    }

    // onMissing (GitHub #76): loadContext returns empty when changeId no longer exists (abandoned
    // or rewritten outside the currently loaded log window). Without a way to signal that back,
    // the caller has nothing to distinguish "still loading" from "gone", and JujutsuLogTable would
    // keep re-requesting the same dead id on every refresh. Called on EDT via runLater so it can
    // safely touch UI state (e.g. clearing a pending selection).
    //
    // jj-idea-2c8k: this is also the existing mechanism that transparently covers a paged
    // refresh() whose cheap page-1-only reconcile didn't happen to include a write's target
    // (e.g. a bookmark moved on a commit deep in history) — JujutsuLogTable.requestSelection
    // already falls back to loadExpanding when the requested key isn't in the table, so no
    // separate "select missing" escalation is needed in refresh() itself.
    fun loadExpanding(repo: JujutsuRepository, changeId: ChangeId, onMissing: () -> Unit = {}) {
        val window = JujutsuSettings.getInstance(project).logContextWindow(repo)
        runInBackground {
            val expansion = try {
                repo.logCache.loadContext(changeId, window)
            } catch (e: VcsException) {
                reportRepoFailure(repo, "Failed to load log context", e)
                return@runInBackground
            }
            if (expansion.isEmpty()) {
                runLater { onMissing() }
            } else {
                expansionEntriesByRepo[repo] = expansion
                mergeAndNotify()
            }
        }
    }

    /**
     * Applies [state] as the log's filter (jj-idea-ehwm.3): per repo, compiles it with the repo-level
     * revset ([compileLogFilterRevset]) and fetches the first page of matches, wherever they are in
     * history - not just in the loaded window. Per repo: `getLogHeads` to seed, one `getLog` for the page and,
     * if the page is full, `getLogHeads` for what remains ([FilterPageCursor]); more pages follow from [loadMore]. An inactive [state] drops the filter's rows.
     *
     * A repo whose revset fails (e.g. a typo in the scope) keeps its previous rows and is reported in
     * [onComplete]'s map (message by repo, empty on success) - the table holds its last result rather
     * than flashing. [onComplete] runs on EDT, and not at all if a newer call superseded this one.
     */
    internal fun applyFilter(state: LogFilterState, onComplete: (Map<JujutsuRepository, String>) -> Unit = {}) {
        val generation = filterGeneration.incrementAndGet()
        filterState = state.takeIf { it.isActive }
        filterMembership.clear()
        val repos = repositories()
        val settings = JujutsuSettings.getInstance(project)
        runInBackground {
            val errors = LinkedHashMap<JujutsuRepository, String>()
            for (repo in repos) {
                if (generation != filterGeneration.get()) return@runInBackground
                lockFor(repo).withLock {
                    loadFilterLocked(repo, settings, state, 1) { generation == filterGeneration.get() }
                        ?.let { errors[repo] = it }
                }
            }
            if (generation != filterGeneration.get()) return@runInBackground
            mergeAndNotify()
            runLater { if (generation == filterGeneration.get()) onComplete(errors) }
        }
    }

    /**
     * Fetches [pages] pages of [state]'s matches for [repo] into a fresh window and publishes them.
     * Returns jj's error message on failure (leaving the previous rows in place), else null. Must hold
     * [lockFor]. [isCurrent] is checked after the fetch so a superseded call never publishes.
     */
    private fun loadFilterLocked(
        repo: JujutsuRepository,
        settings: JujutsuSettings,
        state: LogFilterState,
        pages: Int,
        isCurrent: () -> Boolean
    ): String? {
        val firstCompiled = compileLogFilterRevset(settings.resolvedLogRevset(repo), state)
        if (firstCompiled == null) {
            if (isCurrent()) {
                filterCursorByRepo.remove(repo)
                filterEntriesByRepo.remove(repo)
            }
            return null
        }
        var compiled: Revset = firstCompiled
        var cursor = FilterPageCursor(compiled, pageRows)
        var retriedWithoutIds = false
        var i = 0
        while (i < pages) {
            if (cursor.isExhausted) break
            val failure = cursor.fetchNextPage(repo.logService).exceptionOrNull()
            if (failure == null) {
                i++
                continue
            }
            // A one-letter search is an ambiguous id prefix, which fails the whole revset even inside
            // present(): search the text alone instead. Only for plain text, never a user's own revset.
            if (!retriedWithoutIds &&
                !state.revsetMode &&
                state.searchText.isNotBlank() &&
                isAmbiguousIdPrefix(failure)
            ) {
                retriedWithoutIds = true
                compiled = compileLogFilterRevset(settings.resolvedLogRevset(repo), state, matchIds = false) ?: compiled
                cursor = FilterPageCursor(compiled, pageRows)
                i = 0
                continue
            }
            if (failure !is FrontierTooWide) {
                log.info("Failed to page the log filter of ${repo.displayName}: ${failure.message}")
                return failure.message ?: failure.toString()
            }
            // Too many matching branches to page safely: take one capped, unpaged fetch instead.
            val rows = repo.logService.getLog(compiled, limit = settings.logChangeLimit(repo), quiet = true)
                .getOrElse { return it.message ?: it.toString() }
            if (isCurrent()) {
                filterCursorByRepo.remove(repo)
                publishFilterRows(repo, rows)
            }
            return null
        }
        if (isCurrent()) {
            filterCursorByRepo[repo] = cursor
            publishFilterRows(repo, cursor.entries)
        }
        return null
    }

    private fun publishFilterRows(repo: JujutsuRepository, rows: List<LogEntry>) {
        repo.logCache.store(rows)
        filterEntriesByRepo[repo] = rows
    }

    /**
     * Re-fetches the active filter's rows for every repo in [repos], each for as many pages as it had
     * (at least one), so a write or Refresh shows up in the filtered view and scroll depth survives.
     * Same cost envelope as [forceRefresh]. Failures keep the previous rows. No-op without a filter.
     */
    private fun rewalkFilters(repos: Collection<JujutsuRepository>) {
        val state = filterState ?: return
        val generation = filterGeneration.get()
        val settings = JujutsuSettings.getInstance(project)
        for (repo in repos) {
            lockFor(repo).withLock {
                val pages = (filterCursorByRepo[repo]?.pageCount ?: 1).coerceAtLeast(1)
                loadFilterLocked(repo, settings, state, pages) { generation == filterGeneration.get() }
                    ?.let { log.info("Re-applying the log filter failed for ${repo.displayName}: $it") }
            }
        }
    }

    /** Keys of every row the active filter matched; null without a filter or before the first result. */
    private fun currentFilterMatches(): Set<ChangeKey>? =
        if (filterState == null || filterEntriesByRepo.isEmpty()) {
            null
        } else {
            filterEntriesByRepo.values.flatMapTo(HashSet()) { rows -> rows.map { it.key } }
        }

    /**
     * Rebuilds the merged (loaded + expansion + filter) entry set for every repo, sorts it, and
     * notifies the panel on EDT. The single choke point for every post-initial-load path
     * ([loadMore], [refresh], [forceRefresh], [loadExpanding], [applyFilter]) — all accumulate
     * additive per-repo buckets on top of [JujutsuRepository.logCache], never discarded except by
     * [clearExpansions] on an explicit Refresh. Must be called from a background thread, since it
     * reads [JujutsuRepository.logCache].
     *
     * jj-idea-jnqi: [delta] is the append-only fast path, supplied only by [loadMore] - whose
     * pages are always fetched strictly older than everything already merged, in per-repo
     * topological order. When every guard in [appendGuardHolds] passes, this extends the
     * previous [snapshot] (an O(delta)-ish sort + [CommitGraphBuilder.appendGraph]'s O(delta +
     * bounded window) layout) instead of re-flattening every repo's cache and recomputing from
     * scratch. `null` (every other caller) always takes the full-recompute path below, which
     * also reseeds the incremental engine (via [CommitGraphBuilder.buildGraph]) so a later
     * append has a valid base to build on. Any guard failing falls back to the same full
     * recompute - never incorrect, only slower.
     *
     * Applies [enrichBookmarks] here too (jj-idea-lc43, GitHub #110) — [loadCommits]'s own
     * application at its `allEntries` assignment only covers the very first load; every path that
     * lands here (a paged "Load more", a post-write refresh, a search) would otherwise leave a
     * remote-tracking row's post-deletion garbage ahead/behind count, or a stale divergence
     * number (jj-idea-ks5k), uncorrected.
     * [bookmarkCorrectionsByRepo] is resolved once for every repo, not once per entry.
     */
    private fun mergeAndNotify(delta: List<LogEntry>? = null) = mergeLock.withLock {
        val correctionsByRepo = bookmarkCorrectionsByRepo()
        val current = snapshot
        val hasExpansionOrSearch = expansionEntriesByRepo.isNotEmpty() || filterEntriesByRepo.isNotEmpty()
        val failure = when {
            delta == null -> "no delta"
            current == null -> "no snapshot"
            else -> appendGuardFailure(delta, current, correctionsByRepo, hasExpansionOrSearch)
        }
        log.debug("log merge: ${if (failure == null) "append" else "full ($failure)"}")
        val data = if (failure == null) {
            fastMergeAndNotify(delta!!, current!!, correctionsByRepo)
        } else {
            // null = nothing changed since the last notify (jj-idea-43qg): no relayout, no table apply.
            // The panel still has to learn the refresh is over, or its deferred selections never run (jj-idea-7rxm).
            fullMergeAndNotify(correctionsByRepo) ?: run {
                runLater { panel.onRefreshUnchanged() }
                return@withLock
            }
        }
        // jj-idea-2570.8: start fetching the emptiness of any immutable merges that just landed (the template skips
        // it), so the "calculating" rows resolve without waiting to be painted. Only the new rows on an append.
        (if (failure == null) delta!! else data.entries).filter { it.emptyDeferred }.groupBy { it.repo }
            .forEach { (repo, entries) -> repo.mergeEmptiness.prefetch(entries) }
        val readyAt = System.nanoTime()
        runLater { notify(data, readyAt) }
    }

    private fun fastMergeAndNotify(
        delta: List<LogEntry>,
        current: MergedSnapshot,
        correctionsByRepo: Map<JujutsuRepository, BookmarkCorrections>
    ): Data {
        // Same order logOrder would give the whole set: a no-op for one repo, a timestamp
        // interleave of the per-repo pages for several.
        val enrichedDelta = mergeByTimestamp(
            delta.map { enrichBookmarks(it, correctionsByRepo[it.repo] ?: EMPTY_CORRECTIONS) }
                .groupByTo(LinkedHashMap()) { it.repo }.values.toList()
        )
        val mergedEntries = current.entries + enrichedDelta
        val deltaKeys = enrichedDelta.mapTo(HashSet()) { it.key }
        val bridges = resolveBridges(enrichedDelta) { it in current.keys || it in deltaKeys }
        val graphNodes = graphBuilder.appendGraph(enrichedDelta, bridges)
        val deltaMinTimestamp = enrichedDelta.minOfOrNull { it.sortTimestamp() } ?: current.minTimestamp
        snapshot = MergedSnapshot(
            mergedEntries,
            current.keys + enrichedDelta.mapTo(HashSet()) { it.key },
            minOf(current.minTimestamp, deltaMinTimestamp),
            correctionsByRepo,
            graphNodes = graphNodes,
            repos = current.repos + enrichedDelta.mapTo(HashSet()) { it.repo },
            filterMatches = currentFilterMatches(),
            bridges = bridges
        )
        val matches = currentFilterMatches()
        return Data(mergedEntries, graphNodes, lastLimit, pagedWindowByRepo.isNotEmpty(), matches, bridges)
    }

    /**
     * Recomputes the merged set from every repo's cache. Returns `null` when it is identical to the
     * last published [snapshot] - the caller then skips the notify entirely (jj-idea-43qg). When only
     * row contents changed (same keys, same parents, same order: describe, edit, bookmark move), the
     * previous [MergedSnapshot.graphNodes] are reused and the O(rows x lanes) layout is skipped
     * (jj-idea-2570.13); layout depends only on `(key, parentKeys)`, and the incremental engine's inputs
     * are unchanged so it stays a valid base for a later append. When the topology changed (`jj new`
     * prepends a row), only the changed top and a convergence window are re-laid out (jj-idea-2570.14).
     */
    private fun fullMergeAndNotify(correctionsByRepo: Map<JujutsuRepository, BookmarkCorrections>): Data? {
        val allEntries = repositories().flatMap { r ->
            val regular = try {
                r.logCache.all
            } catch (e: VcsException) {
                // Keep the last published rows rather than a partial merge (jj-idea-dndo).
                reportRepoFailure(r, "Failed to read log", e)
                return null
            }
            val expanded = expansionEntriesByRepo[r] ?: emptyList()
            val filtered = filterEntriesByRepo[r] ?: emptyList()
            (regular + expanded + filtered).map { entry ->
                enrichBookmarks(entry, correctionsByRepo[r] ?: EMPTY_CORRECTIONS)
            }
        }
        val merged = logOrder(allEntries.distinctBy { it.key })
        val previous = snapshot
        val matches = currentFilterMatches()
        val mergedKeys = merged.mapTo(HashSet()) { it.key }
        val bridges = resolveBridges(merged) { it in mergedKeys }
        val filterBridges = resolveFilterBridges(merged, matches)
        if (previous != null &&
            previous.entries == merged &&
            previous.filterMatches == matches &&
            previous.bridges == bridges &&
            previous.filterBridges == filterBridges
        ) {
            snapshot = MergedSnapshot(
                previous.entries,
                previous.keys,
                previous.minTimestamp,
                correctionsByRepo,
                graphNodes = previous.graphNodes,
                filterMatches = matches,
                bridges = bridges,
                filterBridges = filterBridges
            )
            return null
        }
        // jj-idea-5syz: bridges are layout input too - a change in them alone must not reuse the old nodes.
        val graphNodes = if (previous != null &&
            previous.bridges == bridges &&
            sameTopology(previous.entries, merged)
        ) {
            previous.graphNodes
        } else {
            log.debug("log merge: relayout (${topologyDifference(previous?.entries, merged)})")
            // The engine always holds the previous snapshot's rows (every snapshot write goes through
            // buildGraph/appendGraph on the unfiltered list, under mergeLock), so only the changed top
            // plus a convergence window is re-laid out (jj-idea-2570.14). replace() diffs against the
            // engine's own rows, so it is correct even if that ever stops holding - only slower.
            if (previous !=
                null
            ) {
                graphBuilder.relayoutGraph(merged, bridges)
            } else {
                graphBuilder.buildGraph(merged, bridges)
            }
        }
        snapshot = MergedSnapshot(
            merged,
            mergedKeys,
            merged.minOfOrNull { it.sortTimestamp() } ?: Instant.DISTANT_FUTURE,
            correctionsByRepo,
            graphNodes = graphNodes,
            filterMatches = matches,
            bridges = bridges,
            filterBridges = filterBridges
        )
        return Data(merged, graphNodes, lastLimit, pagedWindowByRepo.isNotEmpty(), matches, bridges, filterBridges)
    }

    /**
     * [BookmarkCorrections] per repo, off the already-cached
     * [in.kkkev.jjidea.jj.JujutsuStateModel.references] state (BGT only — see
     * [in.kkkev.jjidea.util.NotifiableState.immediateValue]). Fetched as a single whole-map read,
     * not one [in.kkkev.jjidea.util.NotifiableState.immediateValue] call per repo: on a cold cache
     * that accessor's synchronous load only sets its `hasLoaded` flag, not its cached `value` — a
     * second call in the same pass would see `hasLoaded = true` and return the still-empty start
     * value instead of the just-loaded data.
     */
    private fun bookmarkCorrectionsByRepo(): Map<JujutsuRepository, BookmarkCorrections> =
        project.stateModel.references.immediateValue.mapValues { (_, refs) ->
            val bookmarks = refs.bookmarks.map { it.bookmark }
            BookmarkCorrections(bookmarks.deletedLocalNames(), bookmarks.associateBy { it.name })
        }

    /**
     * Re-merges the already-loaded entries against the latest
     * [in.kkkev.jjidea.jj.JujutsuStateModel.references] (jj-idea-dii4, GitHub #128). A Refresh
     * reloads the log rows and `references` in parallel, and [mergeAndNotify]/[loadCommits] bake
     * whatever `references` held *at merge time* into each row's bookmark chips - so when the log
     * finished first, its ↑n/↓m numbers were the previous load's, and stayed that way until a
     * second Refresh found the (by then fresh) value. Called whenever `references` publishes.
     *
     * No jj calls: a no-op unless an initial load has happened and the corrections actually
     * differ from the ones the current [snapshot] was built with, else one [mergeAndNotify] full
     * recompute - the same O(loaded entries) cost as any post-write merge.
     */
    fun reapplyBookmarkCorrections() {
        runInBackground {
            mergeLock.withLock {
                val current = snapshot ?: return@runInBackground
                if (current.correctionsByRepo == bookmarkCorrectionsByRepo()) return@runInBackground
                mergeAndNotify()
            }
        }
    }

    // The filter's rows are deliberately kept: they are re-walked by the Refresh that calls this.
    override fun clearExpansions() {
        expansionEntriesByRepo.clear()
    }

    /**
     * Post-write refresh (jj-idea-2c8k): the cheap path. When paging is viable for every
     * currently-paging repo, refetches *only page 1* per repo (reseeding the frontier fresh) and
     * splices it ahead of whatever deeper pages were already loaded — O(page size), never O(total
     * scrolled depth). This is the fix for GitHub #69. Falls back to [loadCommits] (today's full
     * reload) for any repo that isn't currently being paged (unpageable revset, or a
     * previous fallback already happened).
     */
    override fun refresh() {
        log.info("Refreshing unified log")
        val settings = JujutsuSettings.getInstance(project)
        val repos = repositories()
        val pagedRepos = repos.filter { pagedWindowByRepo.containsKey(it) }
        if (pagedRepos.isEmpty()) {
            // No repo is currently paged (first load hasn't happened yet, or every repo already
            // fell back) - loadCommits() re-establishes paging where viable.
            loadCommits()
            return
        }
        runInBackground {
            var anyUpdated = false
            for (repo in pagedRepos) {
                if (lockFor(repo).withLock { refreshOneRepoLocked(repo, settings) }) anyUpdated = true
            }
            if (anyUpdated) {
                rewalkFilters(repos)
                mergeAndNotify()
            } else {
                // Every previously-paged repo fell back this round - a full reload is the only
                // remaining option for a coherent view.
                runLater { loadCommits() }
            }
        }
    }

    /**
     * The per-repo body of [refresh], run while holding [lockFor]. Returns whether it updated.
     *
     * Re-validates [refresh]'s unlocked `containsKey` candidate filter here inside the lock (the
     * `?: return false` below) rather than trusting it - that filter can go stale between being
     * read and the lock being acquired (e.g. a concurrent [loadMoreOneRepoLocked] removing the
     * window on a fetch failure).
     *
     * jj-idea-vqpn bugfix: [window]'s [PagedLogWindow.baseRevset] is fixed at construction
     * ([loadFirstPageOrFallbackLocked]'s call to `PagedLogWindow(...)`) and never changes on its
     * own - so the cheap splice-in-a-fresh-page-1 path below, if taken unconditionally, would
     * keep serving the *old* repo-level revset forever after a Settings change (the page size is
     * the constant [PagedLogWindow.PAGE_ROWS], not a setting, so only the revset can go stale), even once [JujutsuConfigurable.apply] correctly notifies [refresh] to run.
     * Only an explicit Refresh ([forceRefresh], which always builds a brand-new window from
     * current settings) would ever pick it up - exactly the staleness a maintainer found via
     * manual testing of this same bead. When [settings] no longer agrees with [window], treat this
     * repo like a first load instead: re-seed via [loadFirstPageOrFallbackLocked], same cost as
     * the initial load (one `getLogHeads` + one page fetch) - not [forceRefresh]'s O(pages
     * already loaded) re-walk, which is unnecessary here since only page 1 needs to reflect the
     * new revset for the splice to be correct.
     */
    private fun refreshOneRepoLocked(repo: JujutsuRepository, settings: JujutsuSettings): Boolean {
        val window = pagedWindowByRepo[repo] ?: return false
        val staleConfig = window.baseRevset != settings.resolvedLogRevset(repo)
        if (staleConfig) {
            return try {
                loadFirstPageOrFallbackLocked(repo, settings)
                true
            } catch (e: Exception) {
                log.warn(
                    "Failed to reseed paged log window for ${repo.displayName} after a revset/limit " +
                        "config change: ${e.message}"
                )
                pagedWindowByRepo.remove(repo)
                false
            }
        }
        val olderPages = window.pages.drop(1)
        window.reset()
        val freshPage1 = fetchOnePage(repo, window)
        if (freshPage1 == null) {
            pagedWindowByRepo.remove(repo)
            return false
        }
        olderPages.forEach { window.recordPage(it) }
        repo.logCache.replace(window.entries)
        return true
    }

    /**
     * Explicit Refresh (jj-idea-2c8k): paged re-verification. Re-walks *every currently-loaded
     * page* per repo from scratch (fresh seed, page 1, page 2, ... up to however many pages were
     * loaded before), preserving scroll depth instead of collapsing back to page 1. Cost is
     * O(pages already loaded) — same order as today's single fetch for that total, decomposed
     * into flat per-page calls — paid only on a deliberate Refresh click, never on a write.
     * Falls back to [loadCommits] if paging isn't viable for every repo (kept simple —
     * a partial per-repo fallback would be a fragile hybrid for a rare edge case).
     */
    override fun forceRefresh() {
        log.info("Force-refreshing unified log (explicit Refresh)")
        // jj-idea-5syz: trunk/immutable heads may have moved, which changes what the revset excludes.
        mergeLock.withLock {
            bridgeStateByRepo.clear()
            filterBridgeStateByRepo.clear()
        }
        val settings = JujutsuSettings.getInstance(project)
        val repos = repositories()
        if (repos.isEmpty()) {
            loadCommits()
            return
        }
        runInBackground {
            val freshWindows = tryPagedForceRefresh(repos, settings)
            if (freshWindows == null) {
                runLater { loadCommits() }
            } else {
                freshWindows.forEach { (repo, window) ->
                    lockFor(repo).withLock {
                        pagedWindowByRepo[repo] = window
                        repo.logCache.replace(window.entries)
                    }
                }
                rewalkFilters(repos)
                mergeAndNotify()
            }
        }
    }

    /**
     * Attempts a full paged re-verification of every repo, each re-walked for as many pages as
     * it had loaded before (at least 1). Returns the fresh windows on success, or `null` if any
     * repo can't be paged (an unpageable revset, a fetch failure, or the safety valve) — the
     * whole multi-repo refresh falls back together in that case, rather than mixing paged and
     * fallback repos in one view.
     *
     * Builds each repo's replacement window as a fresh, not-yet-shared object — the only touch
     * of shared state during the build is reading the *old* window's [PagedLogWindow.pageCount]
     * (to match how many pages to re-walk), locked per repo so it can't race a concurrent
     * mutation of that same old window by [refresh]/[loadMore].
     */
    private fun tryPagedForceRefresh(
        repos: Collection<JujutsuRepository>,
        settings: JujutsuSettings
    ): Map<JujutsuRepository, PagedLogWindow>? {
        val freshWindows = mutableMapOf<JujutsuRepository, PagedLogWindow>()
        for (repo in repos) {
            val revset = settings.resolvedLogRevset(repo)
            if (revset == Revset.Default) return null
            // Re-walk to at least the depth already loaded (pages grow, so count rows, not pages).
            val targetRows = lockFor(repo).withLock {
                (pagedWindowByRepo[repo]?.loadedCount ?: 0).coerceAtLeast(1)
            }
            val window = PagedLogWindow(revset, pageRows)
            while (!window.isExhausted && (window.pageCount == 0 || window.loadedCount < targetRows)) {
                if (fetchOnePage(repo, window) == null) return null
            }
            freshWindows[repo] = window
        }
        return freshWindows
    }

    /**
     * Load one more page (jj-idea-2c8k) — scroll-triggered, or called eagerly ahead of the
     * visible viewport (see the panel's scroll listener). No-op if paging is off, or for any
     * repo not currently being paged or already exhausted.
     *
     * The scroll listener can fire many times in quick succession before the first `loadMore()`
     * finishes, each spawning an independent background task — without per-repo serialization
     * these raced on the same [PagedLogWindow]'s backing list, a real
     * `ConcurrentModificationException` found via manual testing. Uses [ReentrantLock.tryLock]
     * (skip, don't block) rather than [withLock] deliberately: an in-flight fetch for a repo
     * means the *next* scroll event (or this same eager-prefetch check re-running once it
     * completes) will simply try again — no need to queue up redundant work behind a busy repo.
     */
    override fun loadMore() {
        // While a filter is active the user is scrolling its matches, so page those, not the base log.
        if (filterState != null) {
            loadMoreFilter()
            return
        }
        loadMoreFrom(repositories().filter { pagedWindowByRepo[it]?.let { w -> !w.isExhausted } == true })
    }

    /** [loadMore] for an active filter: one more page of matches for each repo that has more (jj-idea-ehwm.3). */
    private fun loadMoreFilter() {
        val candidates = repositories().filter { filterCursorByRepo[it]?.isExhausted == false }
        if (candidates.isEmpty()) return
        runInBackground {
            var loaded = false
            for (repo in candidates) {
                val lock = lockFor(repo)
                if (!lock.tryLock()) continue
                try {
                    if (loadMoreFilterOneLocked(repo)) loaded = true
                } finally {
                    lock.unlock()
                }
            }
            if (loaded) mergeAndNotify()
        }
    }

    private fun loadMoreFilterOneLocked(repo: JujutsuRepository): Boolean {
        val cursor = filterCursorByRepo[repo] ?: return false
        if (cursor.isExhausted) return false
        val before = cursor.pageCount
        if (cursor.fetchNextPage(repo.logService).isFailure || cursor.pageCount <= before) return false
        publishFilterRows(repo, cursor.entries)
        return true
    }

    /**
     * Shared body of [loadMore]: fetches one more page for each of [candidates] in the background
     * (skipping any repo already mid-fetch, see [loadMore]) and merges the combined delta through
     * [mergeAndNotify]'s append fast path.
     */
    private fun loadMoreFrom(candidates: List<JujutsuRepository>) {
        if (candidates.isEmpty()) return
        runInBackground { fetchAndMerge(candidates) }
    }

    /**
     * Synchronous core of [loadMoreFrom], also driven by the idle [trickleTick]. Returns the number
     * of rows loaded (0 if every candidate was skipped as busy or had nothing new).
     */
    private fun fetchAndMerge(candidates: List<JujutsuRepository>): Int {
        // jj-idea-jnqi: collect every repo's newly fetched page into one delta and pass it
        // to mergeAndNotify's append-only fast path, instead of a bare re-merge signal.
        val delta = mutableListOf<LogEntry>()
        for (repo in candidates) {
            val lock = lockFor(repo)
            if (!lock.tryLock()) continue
            try {
                loadMoreOneRepoLocked(repo)?.let { delta += it }
            } finally {
                lock.unlock()
            }
        }
        if (delta.isNotEmpty()) mergeAndNotify(delta)
        return delta.size
    }

    // jj-idea-2570.5: idle-time "trickle". Besides the demand path ([loadMore], fired when the
    // user nears the bottom, unthrottled), a low-duty background loop keeps paging the log in
    // order until it is fully loaded or [TricklePolicy.ROW_CAP] rows are in memory, so a faded
    // NOT_LOADED stub's parent normally arrives without the user having to scroll or click.
    // Throttled by [TricklePolicy.delayAfter] so it never hogs the CPU; it shares the per-repo
    // lock with the demand path, so the two can't collide (a busy repo just skips that tick).
    private val trickleScheduled = AtomicBoolean(false)

    // A flag, not a Disposer child: loaders are plain objects owned by their panel, and a
    // Disposer registration would leak (and fail the platform leak check) wherever one is dropped
    // without close().
    @Volatile
    private var closed = false

    // Kept as a cached value (not derived from a window) because the scroll listener reads it on the EDT
    // without the repo lock, and a window is not thread-safe.
    @Volatile
    override var loadMoreDistance: Int = PagedLogWindow.PAGE_ROWS
        private set

    /** Off switch for tests that count fetches and don't want background paging interleaved. */
    @Volatile
    internal var trickleEnabled = true

    /** [PagedLogWindow.PAGE_ROWS]; a var only so tests can page a short fake chain. */
    @Volatile
    internal var pageRows = PagedLogWindow.PAGE_ROWS

    /** [PageSizePolicy.MAX_PAGE_ROWS]; a var only so tests can reach the ceiling on a short fake chain. */
    @Volatile
    internal var maxPageRows = PageSizePolicy.MAX_PAGE_ROWS

    /** Time source for fetch timing; a var only so tests can fake slow and fast fetches. */
    @Volatile
    internal var clockNanos: () -> Long = System::nanoTime

    /** [TricklePolicy.ROW_CAP]; a var only so tests can reach it without a 10,000-row fake. */
    @Volatile
    internal var trickleRowCap = TricklePolicy.ROW_CAP

    /** Starts the trickle if it isn't already running. Idempotent; every load path ends in [notify]. */
    private fun ensureTrickle() {
        if (!trickleEnabled) return
        if (trickleScheduled.compareAndSet(false, true)) scheduleTrickle(TricklePolicy.MIN_DELAY_MS)
    }

    private fun scheduleTrickle(delayMs: Long) {
        if (closed) return
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            if (closed || project.isDisposed) {
                trickleScheduled.set(false)
                return@schedule
            }
            val next = trickleTick()
            if (next == null) trickleScheduled.set(false) else scheduleTrickle(next)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /**
     * One trickle step: loads one page for every still-pageable repo unless the whole log is
     * loaded or [TricklePolicy.ROW_CAP] rows are already in memory. Returns the delay before the
     * next step, or `null` when the trickle is finished (restarted by the next load via
     * [ensureTrickle]). Synchronous so tests can drive it directly.
     */
    internal fun trickleTick(): Long? {
        // A filtered view pages its own matches on demand; extra base pages would only churn the merge.
        if (filterState != null) return null
        val windows = repositories().mapNotNull { r -> pagedWindowByRepo[r]?.let { r to it } }
        val candidates = windows.filter { !it.second.isExhausted }.map { it.first }
        if (!TricklePolicy.wantsMore(windows.sumOf { it.second.loadedCount }, candidates.isNotEmpty(), trickleRowCap)) {
            return null
        }
        val start = System.nanoTime()
        val rows = fetchAndMerge(candidates)
        val workMs = (System.nanoTime() - start) / 1_000_000
        log.debug("log trickle: loaded $rows rows in $workMs ms")
        return TricklePolicy.delayAfter(workMs)
    }

    // jj-idea-ytvh: the stub chase. Besides the scroll trigger, a visible row whose parent is not
    // loaded yet drives paging until the parent arrives. One page per call; the panel re-checks its
    // viewport after each page lands, so the chase stops by itself once the stub is gone, scrolls out
    // of view, or the filter changes. Bounded by [chaseRowCap] (the heap ceiling, same as the trickle).
    private val chaseInFlight = AtomicBoolean(false)

    // Whether a parent matches the active filter, so paging its cursor can ever reach it. Cleared by
    // applyFilter; a parent the filter excludes costs one query and is then never chased.
    private val filterMembership = ConcurrentHashMap<ChangeKey, Boolean>()

    /** [TricklePolicy.ROW_CAP]; a var only so tests can reach it without a 10,000-row fake. */
    @Volatile
    internal var chaseRowCap = TricklePolicy.ROW_CAP

    override fun loadUntilLoaded(parents: Collection<ChangeKey>) {
        if (closed || parents.isEmpty() || !chaseInFlight.compareAndSet(false, true)) return
        val idsByRepo = parents.groupBy({ it.repo }, { it.revision }).mapValues { (_, revisions) ->
            revisions.filterIsInstance<ChangeId>().toSet()
        }
        runInBackground {
            try {
                if (filterState != null) chaseFilterStubs(idsByRepo) else chaseBaseStubs(idsByRepo)
            } finally {
                chaseInFlight.set(false)
            }
        }
    }

    /** [loadUntilLoaded] without a filter: one page for each repo whose frontier holds a wanted parent. */
    internal fun chaseBaseStubs(idsByRepo: Map<JujutsuRepository, Set<ChangeId>>) {
        val delta = mutableListOf<LogEntry>()
        for ((repo, ids) in idsByRepo) {
            val lock = lockFor(repo)
            if (!lock.tryLock()) continue
            try {
                val window = pagedWindowByRepo[repo] ?: continue
                // jj-idea-5syz: a bridge target (the commit a revset-elided edge leads to) is never in the frontier -
                // the excluded commit it hides is - so it counts as wanted for as long as there is more to page.
                val targets = bridgeStateByRepo[repo]?.targets
                if (window.isExhausted || ids.none { window.isPending(it) || targets?.contains(it) == true }) continue
                if (pagedWindowByRepo.values.sumOf { it.loadedCount } >= chaseRowCap) continue
                loadMoreOneRepoLocked(repo)?.let { delta += it }
            } finally {
                lock.unlock()
            }
        }
        if (delta.isNotEmpty()) mergeAndNotify(delta)
    }

    /**
     * [loadUntilLoaded] with a filter: a wanted parent is only worth paging for if it matches the
     * filter ([filterMembership], one `getChangeIds` per new parent), since the cursor never yields
     * a non-match.
     */
    internal fun chaseFilterStubs(idsByRepo: Map<JujutsuRepository, Set<ChangeId>>) {
        val generation = filterGeneration.get()
        var loaded = false
        for ((repo, ids) in idsByRepo) {
            val cursor = filterCursorByRepo[repo] ?: continue
            val lock = lockFor(repo)
            if (!lock.tryLock()) continue
            try {
                if (cursor.isExhausted) continue
                if (filterEntriesByRepo.values.sumOf { it.size } >= chaseRowCap) continue
                val unknown = ids.filter { !filterMembership.containsKey(ChangeKey(repo, it)) }
                if (unknown.isNotEmpty()) {
                    val terms = unknown.joinToString(" | ") { "present(${it.full})" }
                    val matched = repo.logService
                        .getChangeIds(Expression("(${cursor.revset}) & ($terms)"), quiet = true)
                        .getOrNull()?.toSet() ?: continue
                    if (generation != filterGeneration.get()) continue
                    unknown.forEach { filterMembership[ChangeKey(repo, it)] = it in matched }
                }
                if (ids.none { filterMembership[ChangeKey(repo, it)] == true }) continue
                if (loadMoreFilterOneLocked(repo)) loaded = true
            } finally {
                lock.unlock()
            }
        }
        if (loaded) mergeAndNotify()
    }

    /** Stops the idle trickle. Called when the owning panel is disposed. */
    override fun close() {
        closed = true
    }

    /**
     * The per-repo body of [loadMore], run while holding [lockFor]. Returns the newly fetched
     * page (jj-idea-jnqi: [loadMore]'s delta for [mergeAndNotify]'s append-only fast path), or
     * `null` if nothing new was fetched.
     *
     * Re-validates both of [loadMore]'s candidate-filter checks (`pagedWindowByRepo` still has
     * this repo, and the window isn't exhausted) here inside the lock, rather than trusting the
     * unlocked filter that built the candidate list - that filter can go stale between being
     * read and the lock being acquired (another thread's [refreshOneRepoLocked] could have
     * removed or replaced the window in between). [fetchOnePage] already no-ops on an exhausted
     * window and the `pageCount` comparison below already made this safe in practice, but the
     * explicit check makes the invariant hold without relying on that as an implementation
     * detail future callers would need to rediscover.
     */
    private fun loadMoreOneRepoLocked(repo: JujutsuRepository): List<LogEntry>? {
        val window = pagedWindowByRepo[repo] ?: return null
        if (window.isExhausted) return null
        val before = window.pageCount
        val entries = fetchOnePage(repo, window)
        if (entries == null) {
            pagedWindowByRepo.remove(repo)
            return null
        }
        if (window.pageCount <= before) return null
        val newPage = window.pages.last()
        repo.logCache.replace(entries)
        return newPage
    }
}

/**
 * Waits for [latch] to reach zero, polling [indicator] for cancellation instead of blocking for
 * the full [timeoutMs] (jj-idea-c4tp): a plain `latch.await(timeoutMs, ...)` inside a cancellable
 * [com.intellij.openapi.progress.Task.Backgroundable] ignores `indicator.isCanceled` entirely, so
 * closing the project while the log is still loading could stall for up to [timeoutMs].
 *
 * Returns `true` if the latch counted down in time, `false` if cancelled or the deadline passed.
 */
internal fun awaitCancellably(
    latch: CountDownLatch,
    indicator: ProgressIndicator,
    timeoutMs: Long,
    pollMs: Long = 100
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (latch.await(pollMs, TimeUnit.MILLISECONDS)) return true
        if (indicator.isCanceled) return false
    }
    return latch.count == 0L
}

/**
 * Runs [revset] against each of [repos] via `jj log -r`, capped per-repo at [limitFor]. One
 * process invocation per repo — O(#repos), independent of the number of commits loaded or the
 * repo's total history size.
 *
 * `quiet = true` because a whole-repo search revset failing to resolve (e.g. the query happens
 * to look like a `present(...)` revision that doesn't exist) is an expected, user-triggered
 * outcome, not a bug — logged at INFO rather than WARN (same convention as
 * [in.kkkev.jjidea.jj.RepoLogCache.fetchOne]). A repo whose fetch fails is simply omitted from
 * the result map rather than failing the whole search.
 */
internal fun fetchSearchResults(
    repos: Collection<JujutsuRepository>,
    revset: Expression,
    limitFor: (JujutsuRepository) -> Int
): Map<JujutsuRepository, List<LogEntry>> = fetchSearchResults(repos, { revset }, limitFor)

/**
 * [fetchSearchResults] for a query that may be an ambiguous id prefix: [build] is called with
 * `matchIds = true` first and, if jj rejects that as ambiguous ([isAmbiguousIdPrefix]), once more with
 * `false` (a text-only search). The retry only costs a call for repos where the first one failed.
 */
internal fun fetchSearchResults(
    repos: Collection<JujutsuRepository>,
    build: (matchIds: Boolean) -> Expression?,
    limitFor: (JujutsuRepository) -> Int
): Map<JujutsuRepository, List<LogEntry>> = repos.mapNotNull { repo ->
    val limit = limitFor(repo)
    var result = repo.logService.getLog(revset = build(true) ?: return@mapNotNull null, limit = limit, quiet = true)
    if (result.exceptionOrNull()?.let(::isAmbiguousIdPrefix) == true) {
        result = repo.logService.getLog(revset = build(false) ?: return@mapNotNull null, limit = limit, quiet = true)
    }
    result.getOrNull()
        ?.takeUnless { it.isEmpty() }
        ?.let { repo to it }
}.toMap()

/**
 * jj-idea-jnqi: the merged (loaded + expansion + search) entry set from the last successful
 * [UnifiedJujutsuLogDataLoader.mergeAndNotify]/[UnifiedJujutsuLogDataLoader.loadCommits] call,
 * kept so a `loadMore()`-shaped append can extend it instead of re-flattening every repo's
 * [in.kkkev.jjidea.jj.JujutsuRepository.logCache] and re-sorting the whole thing from scratch.
 *
 * @param minTimestamp the lowest [sortTimestamp] across [entries] ([Instant.DISTANT_FUTURE] when empty) -
 *   an append guard for multi-repo sets only: a delta entry not older than this could be
 *   interleaved ahead of an already-merged entry by [logOrder]'s cross-repo timestamp merge.
 * @param repos the repositories contributing to [entries].
 */
internal class MergedSnapshot(
    val entries: List<LogEntry>,
    val keys: Set<ChangeKey>,
    val minTimestamp: Instant,
    val correctionsByRepo: Map<JujutsuRepository, BookmarkCorrections>,
    val repos: Set<JujutsuRepository> = entries.mapTo(HashSet()) { it.repo },
    /** The layout published with [entries]; reused when a refresh leaves the topology unchanged. */
    val graphNodes: Map<ChangeKey, GraphNode> = emptyMap(),
    /** The filter matches published with [entries] (jj-idea-ehwm.3); part of "did anything change". */
    val filterMatches: Set<ChangeKey>? = null,
    /** The revset-elision bridges [graphNodes] was laid out with (jj-idea-5syz); part of "did the layout input change". */
    val bridges: Map<ChangeKey, List<ChangeKey>> = emptyMap(),
    /** The filter-scoped bridges published with [entries] (jj-idea-6qmm); part of "did anything change". */
    val filterBridges: Map<ChangeKey, List<ChangeKey>> = emptyMap()
)

/**
 * jj-idea-6qmm: the unloaded parents a filtered graph over [entries] can reach - those of every [visible] row and of
 * every loaded hidden row on a path down from one (the walk [in.kkkev.jjidea.ui.log.graph.ElidedAncestors] makes).
 * O(rows + parent edges): each loaded row is expanded once.
 */
internal fun unloadedParentsReachableFrom(entries: List<LogEntry>, visible: Set<ChangeKey>): Set<ChangeKey> {
    val byKey = HashMap<ChangeKey, LogEntry>(entries.size * 2)
    entries.forEach { byKey[it.key] = it }
    val seen = HashSet<ChangeKey>()
    val stack = ArrayDeque<ChangeKey>()
    visible.forEach { if (it in byKey && seen.add(it)) stack.addLast(it) }
    val unloaded = LinkedHashSet<ChangeKey>()
    while (stack.isNotEmpty()) {
        val node = byKey.getValue(stack.removeLast())
        for (parent in node.parentKeys) {
            if (parent in visible) continue
            if (parent in byKey) {
                if (seen.add(parent)) stack.addLast(parent)
            } else {
                unloaded += parent
            }
        }
    }
    return unloaded
}

/** Why [old] and [new] lay out differently, for the relayout debug log: sizes and the first differing row. */
internal fun topologyDifference(old: List<LogEntry>?, new: List<LogEntry>): String {
    if (old == null) return "no previous snapshot"
    val i = (0 until minOf(old.size, new.size)).firstOrNull {
        old[it].key != new[it].key || old[it].parentKeys != new[it].parentKeys
    }
    return "rows ${old.size} -> ${new.size}, first difference at " +
        (i?.let { "row $it: ${old[it].id.short} vs ${new[it].id.short}" } ?: "none within common prefix")
}

/** Whether [a] and [b] lay out identically: same keys and parent keys in the same order. O(rows). */
internal fun sameTopology(a: List<LogEntry>, b: List<LogEntry>): Boolean =
    a.size == b.size && a.indices.all { a[it].key == b[it].key && a[it].parentKeys == b[it].parentKeys }

/** The timestamp [logOrder] interleaves repositories by. */
internal fun LogEntry.sortTimestamp(): Instant = authorTimestamp ?: committerTimestamp ?: Instant.DISTANT_PAST

/**
 * jj-idea-jnqi's [UnifiedJujutsuLogDataLoader.mergeAndNotify] append-only fast path guards -
 * any failing falls back to a full recompute (never incorrect, only slower). [delta]/[current]
 * compare raw (pre-enrichment) [ChangeKey]s - [enrichBookmarks] never touches those.
 * A top-level function (rather than a loader method) so it's directly unit-testable without
 * the platform dependencies [UnifiedJujutsuLogDataLoader] itself needs.
 *
 * @param hasExpansionOrSearch whether an expansion ([UnifiedJujutsuLogDataLoader.loadExpanding])
 *   or filter ([UnifiedJujutsuLogDataLoader.applyFilter]) bucket is in play -
 *   those can insert anywhere in history, not just at the tail, so their presence alone means
 *   the merged set isn't append-only.
 */
internal fun appendGuardHolds(
    delta: List<LogEntry>,
    current: MergedSnapshot,
    correctionsByRepo: Map<JujutsuRepository, BookmarkCorrections>,
    hasExpansionOrSearch: Boolean
): Boolean = appendGuardFailure(delta, current, correctionsByRepo, hasExpansionOrSearch) == null

/** The reason [appendGuardHolds] fails, or `null` when it holds. */
internal fun appendGuardFailure(
    delta: List<LogEntry>,
    current: MergedSnapshot,
    correctionsByRepo: Map<JujutsuRepository, BookmarkCorrections>,
    hasExpansionOrSearch: Boolean
): String? {
    if (hasExpansionOrSearch) return "expansion/search entries present"
    // Changes what enrichBookmarks does to *already-merged* entries too, not just delta - the
    // cached prefix would need re-enriching, which the fast path skips.
    if (correctionsByRepo != current.correctionsByRepo) return "bookmark corrections changed"
    // A delta entry that's a CHILD of an already-merged entry (one of its parents is already
    // in the snapshot) can't simply be appended - logOrder would need to place it
    // before that parent, not after everything.
    if (delta.any { entry -> entry.parentKeys.any { it in current.keys } }) {
        return "delta entry is a child of a merged entry"
    }
    // Within one repo logOrder keeps jj's own order, so a topologically-ordered page is
    // append-only whatever its timestamps. Across repos, logOrder interleaves by timestamp, so
    // a delta entry not older than the merged set's oldest could land ahead of a merged one.
    val multiRepo = (current.repos + delta.map { it.repo }).size > 1
    if (multiRepo && delta.any { it.sortTimestamp() >= current.minTimestamp }) {
        return "delta entry not older than snapshot"
    }
    return null
}

/**
 * Everything a log entry's bookmark chips need from [in.kkkev.jjidea.jj.JujutsuStateModel.references],
 * computed once per repo rather than once per entry: which local bookmark names are
 * pending-deletion (see [enrichBookmarks]'s first correction), and every bookmark's already-derived
 * ahead/behind ([byName], keyed by full name including `@remote`) from
 * [in.kkkev.jjidea.jj.withDerivedDivergence] — the same numbers the bookmarks panel renders
 * (jj-idea-ks5k, GitHub #110). Equality matters: it's the cache key [appendGuardHolds] compares to
 * decide whether the fast append-only path is still valid.
 */
internal data class BookmarkCorrections(val deletedLocalNames: Set<String>, val byName: Map<BookmarkName, Bookmark>)

internal val EMPTY_CORRECTIONS = BookmarkCorrections(emptySet(), emptyMap())

/**
 * Injects pending-deletion local bookmarks, zeroes out garbage ahead/behind counts, and overwrites
 * every bookmark's ahead/behind with [corrections]' already-derived numbers, so a log entry's chips
 * always agree with the bookmarks panel's for the same bookmark (jj-idea-ks5k, GitHub #110) instead
 * of each surface computing (or, for a local ref, failing to compute) its own.
 *
 * When a local bookmark is deleted (`jj bookmark delete foo`) but the remote `foo@origin` still exists,
 * `jj log` omits the deleted local from the entry (it has no target) while `foo@origin` reports a huge
 * `tracking_ahead_count` (distance from absent local to root). This function corrects both problems:
 * - Injects `Bookmark("foo", tracked=true, deleted=true)` at the entry that carries `foo@origin`
 * - Replaces `foo@origin` with zeroed ahead/behind counts (the original values are meaningless)
 */
internal fun enrichBookmarks(entry: LogEntry, corrections: BookmarkCorrections): LogEntry {
    val deletedNames = corrections.deletedLocalNames
    val remotes = entry.bookmarks.filter { it.isRemote && it.localName in deletedNames }
    // Idempotency (jj-idea-lc43): with mergeAndNotify() now also calling this, an entry that
    // already got a local injected by an earlier pass (or that genuinely has both a live local
    // and a stale remote-tracking row of the same name — jj allows that combination) must not
    // grow a second deleted-local Bookmark for the same name.
    val existingLocalNames = entry.bookmarks.filter { !it.isRemote }.mapTo(mutableSetOf()) { it.localName }
    val injectedLocals = remotes.map { it.localName }.distinct()
        .filter { it !in existingLocalNames }
        .map { Bookmark(it, tracked = true, deleted = true) }
    val cleanedRemotes = remotes.map { it.zeroedIfLocalDeleted(deletedNames) }
    val remaining = entry.bookmarks.filter { !it.isRemote || it.localName !in deletedNames }
    val bookmarks = (remaining + injectedLocals + cleanedRemotes).map { bookmark ->
        val derived = corrections.byName[bookmark.name] ?: return@map bookmark
        if (derived.aheadCount == bookmark.aheadCount && derived.behindCount == bookmark.behindCount) {
            bookmark
        } else {
            bookmark.copy(aheadCount = derived.aheadCount, behindCount = derived.behindCount)
        }
    }
    return if (bookmarks == entry.bookmarks) entry else entry.copy(bookmarks = bookmarks)
}

/**
 * Topologically sort log entries so children appear before parents.
 *
 * Uses Kahn's algorithm with timestamp as tiebreaker for unrelated entries.
 * This ensures the graph layout algorithm receives entries in the expected order
 * (children before parents) while maintaining a sensible visual ordering.
 *
 * @param entries List of log entries from one or more repositories
 * @return Entries sorted topologically (children before parents), with newer entries first among siblings
 */
internal fun topologicalSort(entries: List<LogEntry>): List<LogEntry> {
    if (entries.isEmpty()) return emptyList()

    // Build lookup maps
    val entryByKey = entries.associateBy(LogEntry::key)
    val entryKeys = entryByKey.keys

    // Count children for each entry (only counting children that are in our set)
    val childCount = mutableMapOf<ChangeKey, Int>()
    for (entry in entries) {
        childCount[entry.key] = 0
    }
    for (entry in entries) {
        for (parentKey in entry.parentKeys) {
            if (parentKey in entryKeys) {
                childCount[parentKey] = childCount.getValue(parentKey) + 1
            }
        }
    }

    // Priority queue ordered by timestamp (newest first) for tiebreaking
    val ready = PriorityQueue<LogEntry>(compareByDescending { it.authorTimestamp ?: it.committerTimestamp })

    // Start with entries that have no children in the set
    for (entry in entries) {
        if (childCount[entry.key] == 0) {
            ready.add(entry)
        }
    }

    // Process entries in topological order
    val result = mutableListOf<LogEntry>()
    while (ready.isNotEmpty()) {
        val entry = ready.poll()
        result.add(entry)

        // Decrement child count for each parent
        for (parentKey in entry.parentKeys) {
            if (parentKey in entryKeys) {
                val newCount = childCount.getValue(parentKey) - 1
                childCount[parentKey] = newCount
                if (newCount == 0) {
                    ready.add(entryByKey.getValue(parentKey))
                }
            }
        }
    }

    return result
}

/**
 * The order the log shows rows in: within each repository jj's own order (already topological -
 * children before parents), with ties and any out-of-order input (expansion/search entries
 * appended after the cache) resolved by input position via Kahn's algorithm; repositories are
 * then interleaved newest-first by [sortTimestamp] ([mergeByTimestamp]). Unlike [topologicalSort]
 * a single repo's order never depends on author timestamps, so paging an older page in is
 * append-only by construction (jj-idea-2570.7).
 */
internal fun logOrder(entries: List<LogEntry>): List<LogEntry> =
    mergeByTimestamp(entries.groupByTo(LinkedHashMap()) { it.repo }.values.map(::topologicalByPosition))

private fun topologicalByPosition(entries: List<LogEntry>): List<LogEntry> {
    val indexByKey = HashMap<ChangeKey, Int>(entries.size * 2)
    entries.forEachIndexed { i, e -> indexByKey[e.key] = i }
    val childCount = IntArray(entries.size)
    for (entry in entries) {
        for (parentKey in entry.parentKeys) indexByKey[parentKey]?.let { childCount[it]++ }
    }
    val ready = PriorityQueue<Int>()
    for (i in entries.indices) if (childCount[i] == 0) ready.add(i)
    val result = ArrayList<LogEntry>(entries.size)
    while (ready.isNotEmpty()) {
        val entry = entries[ready.poll()]
        result.add(entry)
        for (parentKey in entry.parentKeys) {
            val p = indexByKey[parentKey] ?: continue
            if (--childCount[p] == 0) ready.add(p)
        }
    }
    return result
}

/**
 * K-way merge of per-repo ordered lists: repeatedly takes the head with the newest
 * [sortTimestamp], earlier list winning ties. Order within each list is preserved, so a
 * topological list stays topological.
 */
internal fun mergeByTimestamp(lists: List<List<LogEntry>>): List<LogEntry> {
    if (lists.size <= 1) return lists.firstOrNull() ?: emptyList()
    val positions = IntArray(lists.size)
    val heads = PriorityQueue<Int>(
        compareByDescending<Int> { lists[it][positions[it]].sortTimestamp() }.thenBy { it }
    )
    lists.forEachIndexed { i, l -> if (l.isNotEmpty()) heads.add(i) }
    val result = ArrayList<LogEntry>(lists.sumOf { it.size })
    while (heads.isNotEmpty()) {
        val i = heads.poll()
        result.add(lists[i][positions[i]++])
        if (positions[i] < lists[i].size) heads.add(i)
    }
    return result
}
