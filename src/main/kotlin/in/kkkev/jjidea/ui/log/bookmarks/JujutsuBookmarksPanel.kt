package `in`.kkkev.jjidea.ui.log.bookmarks

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.BrowserUtil
import com.intellij.ide.CopyProvider
import com.intellij.ide.DefaultTreeExpander
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.IssueNavigationConfiguration
import com.intellij.ui.*
import com.intellij.ui.JBColor
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.update.MergingUpdateQueue
import com.intellij.util.ui.update.Update
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.BackgroundActionGroup
import `in`.kkkev.jjidea.actions.JujutsuDataKeys
import `in`.kkkev.jjidea.actions.ManagedActions
import `in`.kkkev.jjidea.actions.RefNameKind
import `in`.kkkev.jjidea.actions.bookmark.*
import `in`.kkkev.jjidea.actions.change.duplicateChangeAction
import `in`.kkkev.jjidea.actions.change.newChangeFromAction
import `in`.kkkev.jjidea.actions.copyRefNameAction
import `in`.kkkev.jjidea.actions.invokeEnterBoundAction
import `in`.kkkev.jjidea.actions.tag.deleteTagAction
import `in`.kkkev.jjidea.actions.tag.pushTagAction
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.ChangeKey
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.FetchTimes
import `in`.kkkev.jjidea.jj.HIDDEN_TARGET_LIMIT
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.RefItem
import `in`.kkkev.jjidea.jj.Revset
import `in`.kkkev.jjidea.jj.WorkingCopy
import `in`.kkkev.jjidea.jj.remoteEntriesFor
import `in`.kkkev.jjidea.jj.resolveEntry
import `in`.kkkev.jjidea.jj.stateModel
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.common.JujutsuColors
import `in`.kkkev.jjidea.ui.common.JujutsuIcons
import `in`.kkkev.jjidea.ui.common.RepositoryIcons
import `in`.kkkev.jjidea.ui.components.*
import `in`.kkkev.jjidea.util.fetchTimeLabel
import `in`.kkkev.jjidea.util.runLater
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URI
import java.util.Collections
import java.util.concurrent.Future
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The bookmarks panel (jj-idea-b2ae / GitHub #48): a tree of every repo's bookmarks and tags,
 * grouped hierarchically on `/` in the name, hosted in a splitter to the left of the log table
 * (see [in.kkkev.jjidea.ui.common.CommitTablePanel.installLeftComponent]).
 *
 * Modelled on git4idea's Branches dashboard: plain selection is inert (no filtering/navigation as
 * a side effect of clicking a row); [filterLogToBookmarkAction] and [navigateLogToBookmarkAction]
 * are explicit context-menu entries instead. The tree itself is a plain [Tree] +
 * [DefaultTreeModel] with [TreeSpeedSearch] rather than the platform's `FilteringTree` — this
 * codebase has no existing `FilteringTree`/`SimpleTree` usage to extend, and a plain tree gets the
 * same type-ahead search with far less machinery.
 */
class JujutsuBookmarksPanel(
    internal val project: Project,
    /**
     * Per-node expansion overrides, keyed by the `/`-joined path of [BookmarkNode.displayName]s
     * from the tree root (see [LogWindowConfig.bookmarkNodeExpanded]). Only entries that differ
     * from a node's own default (see [BookmarkNode.Category.defaultExpanded]) are stored. Mutated
     * in place by user expand/collapse gestures; the caller owns saving it back to settings via
     * [onExpansionChanged].
     */
    private val expansionState: MutableMap<String, Boolean> = mutableMapOf(),
    /**
     * Resolves a bookmark's [ChangeKey] to the real [LogEntry] the log table already has loaded,
     * so the panel can offer the log's change actions (New Change/Edit/Rebase/Duplicate,
     * jj-idea-p35f) on a bookmark row without a second `jj log` invocation. Defaults to always
     * missing (no change actions) for callers — tests included — that have no log table to ask.
     * `null` (a bookmark whose change fell outside the loaded window) is a real, expected outcome,
     * not an error: the panel then hydrates just the selected such leaves on demand through
     * [loadEntries] (jj-idea-6haf), see [hydrateSelection].
     */
    private val entryLookup: (ChangeKey) -> LogEntry? = { null },
    /**
     * Every currently-loaded entry across all repos, for [in.kkkev.jjidea.ui.dnd.DragContext]'s
     * guard state when a [in.kkkev.jjidea.ui.dnd.DragPayload.Commit] is dragged from the log onto
     * this panel (jj-idea-0rdm) - the same set the log table itself would build the guard from.
     * Defaults to empty for callers with no log table to ask, matching [entryLookup]'s default.
     */
    internal val allEntries: () -> List<LogEntry> = { emptyList() },
    /**
     * Loads the entries matching a revset in one `jj log`, for selected leaves outside the log's loaded
     * window (jj-idea-6haf). Runs on a pooled thread; a failure yields no entries.
     */
    private val loadEntries: (JujutsuRepository, Revset) -> List<LogEntry> = { repo, revset ->
        repo.logService.getLogBasic(revset).getOrNull().orEmpty()
    },
    private val onExpansionChanged: () -> Unit = {}
) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    val tree = object : Tree(treeModel) {
        override fun getExpandedDescendants(parent: TreePath?): java.util.Enumeration<TreePath>? {
            expandedDescendantsScans++
            return super.getExpandedDescendants(parent)
        }
    }.apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = BookmarkNodeRenderer(project)
    }

    // Coalesces a burst of reference/working-copy/closest-bookmark/dangling-head invalidations
    // (e.g. a bookmark create followed by the resulting log refresh) into a single tree rebuild,
    // the same pattern as UnifiedWorkingCopyPanel's reloadQueue (jj-idea-f21f).
    private val rebuildQueue = MergingUpdateQueue("bookmarksPanelRebuild", 200, true, null, this)

    /** Test seam for the rebuild fan-out scale guard: how many times [rebuild] actually ran. */
    var rebuildCount = 0
        private set

    /**
     * Test seam for the expansion scale guard (jj-idea-trqj): how many times the tree scanned its
     * expanded paths. Per-path `expandPath` makes this grow with E; a bulk expand keeps it constant.
     */
    internal var expandedDescendantsScans = 0

    /**
     * Guards [recordExpansion] while [rebuild] is programmatically replaying [expansionState] onto
     * the tree, so those replayed expand/collapse events aren't mistaken for user gestures and
     * written back to themselves.
     */
    private var applyingExpansionState = false

    /** A selected leaf's target, as [selectedLogEntries] needs it resolved. */
    private data class Want(val repo: JujutsuRepository, val id: ChangeId, val commitId: CommitId?)

    /**
     * Entries hydrated by [hydrateSelection] for leaves outside the log's loaded window (jj-idea-6haf), a small
     * LRU. Read from the background thread that builds [uiDataSnapshot], hence synchronized. Cleared whenever the
     * references or log change, so it never outlives the state it was loaded against.
     */
    private val hydrated: MutableMap<Want, LogEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<Want, LogEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Want, LogEntry>) =
                size > HYDRATED_CACHE_SIZE
        }
    )

    // The remaining hydration state is only touched on the EDT.
    @Volatile
    private var hydrationGeneration = 0
    private val inFlight = mutableSetOf<Want>()
    private val waiters = mutableListOf<Pair<MutableSet<Want>, () -> Unit>>()
    private var lastFetch: Future<*>? = null
    private var disposed = false

    init {
        add(createToolbar().component, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        TreeSpeedSearch.installOn(tree, true) { path ->
            ((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? BookmarkNode)?.displayName.orEmpty()
        }
        installPopupHandler()
        // Hydrate out-of-window targets as soon as they're selected, so keyboard shortcuts and toolbar actions
        // (which have no popup to wait on) see them after one re-evaluation - see hydrateSelection.
        tree.addTreeSelectionListener { hydrateSelection {} }
        installLinkHandler()
        installDoubleClickHandler()
        installTooltip()
        tree.addTreeExpansionListener(
            object : TreeExpansionListener {
                override fun treeExpanded(event: TreeExpansionEvent) = recordExpansion(event.path, true)
                override fun treeCollapsed(event: TreeExpansionEvent) = recordExpansion(event.path, false)
            }
        )
        // jj-idea-qr78: the View Options "Bookmark Ahead/Behind Counts" toggle broadcasts logRefresh;
        // cached row widths must be dropped so the chips re-measure without a full rebuild.
        project.stateModel.logRefresh.connect(this) {
            invalidateHydrated()
            tree.treeDidChange()
        }
        // Registered against this panel (not project.stateModel) so closing a log tab
        // unregisters these listeners along with everything else Disposer tears down for it,
        // rather than leaking them for the state model's project-wide lifetime.
        with(project.stateModel) {
            references.connect(this@JujutsuBookmarksPanel) {
                invalidateHydrated()
                queueRebuild()
            }
            workingCopies.connect(this@JujutsuBookmarksPanel) { queueRebuild() }
            closestBookmarks.connect(this@JujutsuBookmarksPanel) { queueRebuild() }
            danglingHeads.connect(this@JujutsuBookmarksPanel) { queueRebuild() }
        }
        // jj-idea-0rdm: bookmarks-panel drag source/target support (batch 4). This panel is its
        // own disposable parent for the DnD registration, mirroring JujutsuLogTable's own
        // installDragAndDrop(this) call.
        installDragAndDrop(this)
        rebuild()
    }

    /**
     * Expand All / Collapse All (jj-idea-a7a7, GitHub #48), wiring the previously-unused
     * `bookmarks.panel.expandall`/`collapseall` bundle keys to real actions rather than adding new
     * ones. Modelled on [in.kkkev.jjidea.ui.common.changesTreeToolbar]'s
     * `CommonActionsManager`-based pair, but with this panel's own labels since
     * `CommonActionsManager`'s come with fixed platform text.
     */
    private fun createToolbar(): ActionToolbar {
        val treeExpander = DefaultTreeExpander(tree)
        val group = DefaultActionGroup(
            object : AnAction(JujutsuBundle.message("bookmarks.panel.expandall"), null, AllIcons.Actions.Expandall) {
                override fun actionPerformed(e: AnActionEvent) = treeExpander.expandAll()
            },
            object : AnAction(
                JujutsuBundle.message("bookmarks.panel.collapseall"),
                null,
                AllIcons.Actions.Collapseall
            ) {
                override fun actionPerformed(e: AnActionEvent) = treeExpander.collapseAll()
            }
        )
        return ActionManager.getInstance()
            .createActionToolbar("Jujutsu.BookmarksPanel.Toolbar", group, true)
            .apply { targetComponent = tree }
    }

    private fun queueRebuild() {
        rebuildQueue.queue(Update.create("rebuild") { rebuild() })
    }

    /** Queues a rebuild the same way a state-model invalidation would (test seam). */
    fun scheduleRebuild() = queueRebuild()

    /** Forces the rebuild queue to process pending updates synchronously (test seam). */
    fun flushRebuildQueue() = rebuildQueue.flush()

    private fun rebuild() {
        rebuildCount++
        val nodes = buildBookmarkTree(
            project.stateModel.references.value,
            project.stateModel.workingCopies.value.values.associateBy { it.repo },
            project.stateModel.closestBookmarks.value,
            project.stateModel.danglingHeads.value
        )
        root.removeAllChildren()
        nodes.forEach { addChildren(root, it) }
        // A DefaultTreeModel structure-changed event (fired by reload()) resets Swing's own
        // per-path expansion tracking, so every rebuild must explicitly re-apply expansionState
        // instead of the old unconditional TreeUtil.expandAll (jj-idea-a7a7).
        treeModel.reload()
        applyExpansionState()
    }

    /**
     * Expands every node [expansionState] (falling back to the node's own default) says should be
     * open, in one [Tree.expandPaths] bulk operation (jj-idea-trqj, GitHub #141). Per-path
     * `expandPath` calls each fire `updateExpandedDescendants`, which scans every expanded path —
     * O(E²) per rebuild. Nodes that should be collapsed need no call: `reload()` already reset
     * the tree to all-collapsed.
     */
    internal fun applyExpansionState() {
        val toExpand = mutableListOf<TreePath>()
        for (i in 0 until root.childCount) {
            collectExpandedPaths(root.getChildAt(i) as DefaultMutableTreeNode, "", toExpand)
        }
        applyingExpansionState = true
        try {
            tree.expandPaths(toExpand)
        } finally {
            applyingExpansionState = false
        }
    }

    /**
     * Collects [treeNode] into [out] if it should be expanded, continuing into its children only
     * then — a collapsed node's descendants are left alone rather than force-expanded, since
     * [javax.swing.JTree] expanding a path also makes its ancestors visible.
     */
    private fun collectExpandedPaths(treeNode: DefaultMutableTreeNode, parentPath: String, out: MutableList<TreePath>) {
        val node = treeNode.userObject as? BookmarkNode ?: return
        if (treeNode.isLeaf) return
        val path = node.expansionPathKey(parentPath)
        if (expansionState[path] ?: node.defaultExpanded()) {
            out.add(TreePath(treeNode.path))
            for (i in 0 until treeNode.childCount) {
                collectExpandedPaths(treeNode.getChildAt(i) as DefaultMutableTreeNode, path, out)
            }
        }
    }

    private fun recordExpansion(treePath: TreePath, expanded: Boolean) {
        if (applyingExpansionState) return
        val node = (treePath.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? BookmarkNode ?: return
        val path = pathKeyFor(treePath) ?: return
        if (expanded == node.defaultExpanded()) {
            expansionState.remove(path)
        } else {
            expansionState[path] = expanded
        }
        onExpansionChanged()
    }

    private fun pathKeyFor(treePath: TreePath): String? {
        val nodes = treePath.path.drop(1) // drop the invisible root
        val names = nodes.map { (it as? DefaultMutableTreeNode)?.userObject as? BookmarkNode ?: return null }
        return names.joinToString("/") { it.displayName }
    }

    private fun addChildren(parent: DefaultMutableTreeNode, node: BookmarkNode) {
        val treeNode = DefaultMutableTreeNode(node)
        parent.add(treeNode)
        childrenOf(node).forEach { addChildren(treeNode, it) }
    }

    private fun childrenOf(node: BookmarkNode): List<BookmarkNode> = when (node) {
        is BookmarkNode.RepoGroup -> node.children
        is BookmarkNode.Category -> node.children
        is BookmarkNode.Prefix -> node.children
        is BookmarkNode.WorkingCopy, is BookmarkNode.Local, is BookmarkNode.Remote, is BookmarkNode.Tag,
        is BookmarkNode.DanglingHead -> emptyList()
    }

    /** The [BookmarkNode] a tree node's `userObject` wraps, or `null` for the invisible root/no path. */
    private fun nodeFor(path: TreePath?): BookmarkNode? =
        (path?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? BookmarkNode

    private fun installPopupHandler() {
        tree.addMouseListener(
            object : PopupHandler() {
                override fun invokePopup(comp: Component, x: Int, y: Int) {
                    val path = tree.getClosestPathForLocation(x, y) ?: return
                    // Only collapse to a single-node selection when the click landed outside the
                    // existing selection - a right-click inside an active Ctrl+Click multi-select
                    // must not clobber it (mirrors JujutsuLogTable's double-click handler), so a
                    // "New Change From These" issued from the menu still sees every selected row.
                    if (tree.selectionPaths?.contains(path) != true) {
                        tree.selectionPath = path
                    }
                    val node = nodeFor(path) ?: return
                    // Show once any out-of-window targets are hydrated (jj-idea-6haf), so the menu is built with
                    // their change actions; immediate when everything is already resolved.
                    hydrateSelection {
                        if (!comp.isShowing) return@hydrateSelection
                        val group = actionGroupFor(node) ?: return@hydrateSelection
                        val popupMenu =
                            ActionManager.getInstance().createActionPopupMenu("Jujutsu.BookmarksPanel", group)
                        popupMenu.setTargetComponent(tree)
                        popupMenu.component.show(comp, x, y)
                    }
                }
            }
        )
    }

    /**
     * Double-click routes through whichever action is bound to Enter (default: navigate to the
     * bookmark's change, `Jujutsu.Bookmark.Navigate`), mirroring `JujutsuLogTable`'s own handler
     * (jj-idea-th9h) via the shared [invokeEnterBoundAction] helper — jj-idea-ib1i. A click that
     * hits an issue-tracker link in the row keeps its existing behaviour (open in browser)
     * instead.
     *
     * A [BookmarkNode.DanglingHead] has no [JujutsuDataKeys.BOOKMARK_TARGET] (it isn't a bookmark,
     * see [selectedBookmarkTargets]), so the registered `Jujutsu.Bookmark.Navigate` can't see it
     * and [invokeEnterBoundAction] would no-op - navigate directly instead (jj-idea-lig7). Same
     * for a [BookmarkNode.WorkingCopy] row (jj-idea-uyu9) - it isn't a bookmark either, and before
     * this it double-clicked as a silent no-op.
     */
    private fun installDoubleClickHandler() {
        object : DoubleClickListener() {
            override fun onDoubleClick(e: MouseEvent) = handleDoubleClick(e.x, e.y)
        }.installOn(tree)
    }

    /**
     * Extracted from [installDoubleClickHandler] as a test seam - simulating a real Swing
     * double-click gesture through [DoubleClickListener] is brittle.
     */
    internal fun handleDoubleClick(x: Int, y: Int): Boolean {
        if (linkTargetAt(x, y) != null) return false
        val path = tree.getClosestPathForLocation(x, y) ?: return false
        if (tree.selectionPaths?.contains(path) != true) {
            tree.selectionPath = path
        }
        when (val node = nodeFor(path)) {
            is BookmarkNode.DanglingHead -> {
                performNavigateToBookmark(node.repo, node.id)
                return true
            }

            is BookmarkNode.WorkingCopy -> {
                val id = node.id ?: return false
                performNavigateToBookmark(node.repo, id)
                return true
            }

            else -> return invokeEnterBoundAction(tree)
        }
    }

    /**
     * A bookmark/tag name can itself contain an issue-tracker reference (e.g. a bookmark named
     * `JIRA-123-fix-thing`) — [BookmarkNodeRenderer] already linkifies it the same way the log
     * table does (via `appendBookmarkChip`/`appendTagChip`'s shared [appendLinkified]), so this
     * makes that link actually clickable: re-invoke the cell's own renderer at the click point
     * (the standard [SimpleColoredComponent.getFragmentTagAt] hit-test pattern) and open it in a
     * browser, mirroring [in.kkkev.jjidea.ui.log.LogClickTarget]'s `IssueLinkClick` handling for
     * the log table's own description/decoration links.
     */
    private fun installLinkHandler() {
        val handler = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                linkTargetAt(e.x, e.y)?.let { BrowserUtil.browse(it) }
            }

            override fun mouseMoved(e: MouseEvent) {
                tree.cursor = if (linkTargetAt(e.x, e.y) != null) {
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                } else {
                    Cursor.getDefaultCursor()
                }
            }
        }
        tree.addMouseListener(handler)
        tree.addMouseMotionListener(handler)
    }

    private fun linkTargetAt(x: Int, y: Int): URI? {
        val path = tree.getPathForLocation(x, y) ?: return null
        val bounds = tree.getPathBounds(path) ?: return null
        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return null
        val row = tree.getRowForPath(path)
        val renderer = tree.cellRenderer.getTreeCellRendererComponent(
            tree,
            node,
            tree.isRowSelected(row),
            tree.isExpanded(path),
            treeModel.isLeaf(node),
            row,
            false
        ) as? SimpleColoredComponent ?: return null
        return renderer.getFragmentTagAt(x - bounds.x) as? URI
    }

    /**
     * Hover tooltip explaining a row's state (jj-idea-uyu9, GitHub #110): every kind of node in
     * the tree gets one (see [bookmarkNodeTooltip]), shown via [installIconAwareTooltip] rather
     * than a plain Swing `toolTipText`/`getToolTipText` override — the tooltip HTML leads with
     * the row's own chip, which (like every chip in this codebase) is `icon:`/`unbreakable:`
     * `<img>` markup that only [in.kkkev.jjidea.ui.components.IconAwareHtmlPane] resolves
     * correctly (jj-idea-fmrj, jj-idea-2md7).
     *
     * Gated on the same [in.kkkev.jjidea.settings.JujutsuSettingsState.showLogHoverTooltip] flag
     * as the log table's own row tooltip (read live, so the toolbar's "Hover Tooltips" toggle
     * applies here too without a reinstall) - the plain [installIconAwareTooltip] this panel uses
     * has no `isEnabled` parameter the way [installIconAwareTableTooltip] does for a
     * [javax.swing.JTable], so the check is inlined here instead.
     *
     * [tree.getRowForLocation] (not [getClosestPathForLocation], unlike the popup/double-click
     * handlers above) is deliberately exact: hovering blank space below the last row must show no
     * tooltip rather than the last row's.
     */
    private fun installTooltip() {
        installIconAwareTooltip(
            owner = tree,
            project = project,
            cellKeyAt = { tree.getRowForLocation(it.x, it.y) },
            htmlAt = { point -> tooltipHtmlAt(point.x, point.y) }
        )
    }

    /**
     * Extracted from [installTooltip] as a test seam, mirroring [handleDoubleClick]'s precedent
     * for this same class - exercising the real [com.intellij.ide.IdeTooltip] hover machinery in a
     * test is brittle.
     */
    internal fun tooltipHtmlAt(x: Int, y: Int): String? {
        if (!JujutsuSettings.getInstance(project).state.showLogHoverTooltip) return null
        val node = nodeFor(tree.getPathForLocation(x, y)) ?: return null
        val isMultiRepo = project.stateModel.references.value.size > 1
        return bookmarkNodeTooltip(
            node,
            entryLookup,
            isMultiRepo,
            IssueLinkifier(IssueNavigationConfiguration.getInstance(project))
        ) { repo ->
            project.stateModel.references.value[repo]?.hiddenTargets.orEmpty()
        }
    }

    /** Text a node contributes to Cmd/Ctrl+C: its ref name or folder path; `null` for group nodes. */
    private fun BookmarkNode.copyText(): String? = when (this) {
        is BookmarkNode.Local -> item.bookmark.name.name
        is BookmarkNode.Remote -> item.bookmark.name.name
        is BookmarkNode.Tag -> item.tag.name
        is BookmarkNode.Prefix -> fullPath.trimEnd('/')
        else -> null
    }

    /**
     * The menu's copy entry, showing the platform Copy shortcut: Cmd/Ctrl+C is bound to `$Copy`, which reaches
     * [copyProvider] via [uiDataSnapshot], not to this entry, so the menu would otherwise not advertise it.
     */
    private fun copyNameAction(name: String?, kind: RefNameKind) = copyRefNameAction(name, kind).apply {
        copyShortcutFrom(ActionManager.getInstance().getAction(IdeActions.ACTION_COPY))
    }

    /** Cmd/Ctrl+C on the tree copies the selected names, one per line. */
    private val copyProvider = object : CopyProvider {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun isCopyEnabled(dataContext: DataContext) = selectedLeaves().any { it.copyText() != null }

        override fun isCopyVisible(dataContext: DataContext) = true

        override fun performCopy(dataContext: DataContext) {
            val text = selectedLeaves().mapNotNull { it.copyText() }.joinToString("\n")
            if (text.isNotEmpty()) CopyPasteManager.getInstance().setContents(StringSelection(text))
        }
    }

    /** The selected tree paths' [BookmarkNode] leaves — the only kinds a selection can meaningfully act on. */
    private fun selectedLeaves(): List<BookmarkNode> =
        tree.selectionPaths
            ?.mapNotNull { (it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? BookmarkNode }
            .orEmpty()

    /** [JujutsuDataKeys.BookmarkTarget]s for every selected local/remote bookmark leaf. */
    private fun selectedBookmarkTargets(): List<JujutsuDataKeys.BookmarkTarget> =
        selectedLeaves().mapNotNull { node ->
            when (node) {
                is BookmarkNode.Local -> JujutsuDataKeys.BookmarkTarget(
                    node.repo,
                    node.item.bookmark,
                    node.item.id,
                    node.item.hidden
                )
                is BookmarkNode.Remote -> JujutsuDataKeys.BookmarkTarget(
                    node.repo,
                    node.item.bookmark,
                    node.item.id,
                    node.item.hidden
                )
                else -> null
            }
        }

    /**
     * The entry behind [item]'s target: a hidden target (a remote bookmark left behind by a local amend,
     * jj-idea-wiz0) from the references' hidden-target entries, anything else from [entryLookup] - see
     * [resolveEntry].
     */
    private fun refEntry(repo: JujutsuRepository, item: RefItem): LogEntry? =
        item.resolveEntry(repo, entryLookup, project.stateModel.references.value[repo]?.hiddenTargets.orEmpty())

    /** The target [node] needs resolved, or `null` when it offers no change actions (hidden, or no target). */
    private fun wantOf(node: BookmarkNode): Want? {
        fun ofRef(repo: JujutsuRepository, item: RefItem): Want? =
            item.takeUnless { it.hidden }?.id?.let { Want(repo, it, item.commitId) }
        return when (node) {
            is BookmarkNode.Local -> ofRef(node.repo, node.item)
            is BookmarkNode.Remote -> ofRef(node.repo, node.item)
            is BookmarkNode.Tag -> ofRef(node.repo, node.item)
            is BookmarkNode.DanglingHead -> Want(node.repo, node.id, null)
            else -> null
        }
    }

    /** The entry for [want]: the log's loaded one, else one [hydrateSelection] fetched. */
    private fun resolve(want: Want): LogEntry? =
        entryLookup(ChangeKey(want.repo, want.id))
            ?.takeIf { want.commitId == null || it.commitId == want.commitId }
            ?: hydrated[want]

    private fun selectedWants(): List<Want?>? {
        val leaves = selectedLeaves().filter {
            it is BookmarkNode.Local ||
                it is BookmarkNode.Remote ||
                it is BookmarkNode.Tag ||
                it is BookmarkNode.DanglingHead
        }
        return leaves.takeIf { it.isNotEmpty() }?.map(::wantOf)
    }

    /**
     * The selection's bookmark/tag/dangling-head leaves resolved to real [LogEntry]s - from [entryLookup], or
     * from what [hydrateSelection] fetched for leaves outside the loaded window - or `null` if the selection has
     * no such leaves, or resolution failed for any one of them: a partial resolution must never let a change
     * action silently act on a subset of what's selected. Never blocks on jj, so it is safe from [uiDataSnapshot].
     * The change actions write by change id, which would hit the visible commit sharing a hidden target's id
     * (jj-idea-wiz0), so a hidden target offers none.
     */
    private fun selectedLogEntries(): List<LogEntry>? {
        val wants = selectedWants() ?: return null
        val resolved = wants.mapNotNull { want -> want?.let(::resolve) }
        return resolved.takeIf { it.size == wants.size }
    }

    private fun invalidateHydrated() {
        hydrationGeneration++
        hydrated.clear()
    }

    /**
     * Fetches the selected leaves that [entryLookup] cannot resolve (their change is outside the log's loaded
     * window, jj-idea-6haf) in ONE `jj log` per repo, then calls [onDone] on the EDT - immediately when there is
     * nothing to fetch. Scoped to the selection and run only on selection change / popup, never on the references
     * refresh, so it costs O(k) for k selected out-of-window leaves (capped at [HIDDEN_TARGET_LIMIT]), not
     * O(bookmarks). Results are cached ([hydrated]); the fetch bumps the [ActivityTracker] so toolbar and keymap
     * actions re-evaluate against them. A failed fetch leaves the leaves unresolved, so their change actions stay
     * disabled as before. Call on the EDT.
     */
    private fun hydrateSelection(onDone: () -> Unit) {
        val missing = selectedWants().orEmpty().filterNotNull().filter { resolve(it) == null }.distinct()
        if (missing.isEmpty() || missing.size > HIDDEN_TARGET_LIMIT) return onDone()
        val fresh = missing.filter { inFlight.add(it) }
        waiters.add(missing.toMutableSet() to onDone)
        if (fresh.isEmpty()) return
        val generation = hydrationGeneration
        lastFetch = ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = fresh.groupBy { it.repo }.mapValues { (repo, wants) ->
                val revset = Expression(wants.joinToString(" | ") { (it.commitId?.full ?: it.id.full) })
                runCatching { loadEntries(repo, revset) }.getOrDefault(emptyList())
            }
            runLater { finishHydration(fresh, loaded, generation) }
        }
    }

    private fun finishHydration(
        fetched: List<Want>,
        loaded: Map<JujutsuRepository, List<LogEntry>>,
        generation: Int
    ) {
        inFlight.removeAll(fetched.toSet())
        if (!disposed && generation == hydrationGeneration) {
            for (want in fetched) {
                val entry = loaded[want.repo].orEmpty().firstOrNull {
                    if (want.commitId != null) it.commitId == want.commitId else it.id == want.id
                } ?: continue
                hydrated[want] = entry
            }
        }
        val done = waiters.filter { (remaining, _) ->
            remaining.removeAll(fetched.toSet())
            remaining.isEmpty()
        }
        waiters.removeAll(done)
        if (disposed) return
        ActivityTracker.getInstance().inc()
        done.forEach { (_, callback) -> callback() }
    }

    /** Test seam: waits for the last [hydrateSelection] fetch and runs the EDT work it queued. */
    internal fun awaitHydration() {
        lastFetch?.get()
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
    }

    /**
     * Publishes the tree's current selection as action data context (jj-idea-ib1i, jj-idea-p35f):
     * [JujutsuDataKeys.BOOKMARK_TARGET]/[JujutsuDataKeys.BOOKMARK_TARGETS] for the registered
     * per-bookmark actions (delete/forget/rename/advance/push/track/navigate/filter), and
     * [JujutsuDataKeys.LOG_ENTRY]/[JujutsuDataKeys.LOG_ENTRIES] so the log's own registered change
     * actions (`Jujutsu.NewChange`/`EditChange`/`RebaseChangeToolbar`) work unmodified from this
     * panel, exactly as they do from the log table. When the selection doesn't resolve to entries (target outside
     * the loaded window, hidden, or not a ref row) the keys are published as explicit nulls: otherwise the data
     * context would fall through to the enclosing log table's selection and the change actions would act on that
     * instead of the bookmark's change (jj-idea-2cuy).
     */
    override fun uiDataSnapshot(sink: DataSink) {
        val targets = selectedBookmarkTargets()
        targets.singleOrNull()?.let { sink[JujutsuDataKeys.BOOKMARK_TARGET] = it }
        targets.takeIf { it.isNotEmpty() }?.let { sink[JujutsuDataKeys.BOOKMARK_TARGETS] = it }

        sink[PlatformDataKeys.COPY_PROVIDER] = copyProvider

        val entries = selectedLogEntries()
        val single = entries?.singleOrNull()
        if (single != null) sink[JujutsuDataKeys.LOG_ENTRY] = single else sink.setNull(JujutsuDataKeys.LOG_ENTRY)
        if (entries != null) sink[JujutsuDataKeys.LOG_ENTRIES] = entries else sink.setNull(JujutsuDataKeys.LOG_ENTRIES)
    }

    /**
     * Appends the log's own change actions (New Change/Edit/Rebase/Duplicate, jj-idea-p35f) for a
     * bookmark row. The registered `Jujutsu.NewChange`/`EditChange`/`RebaseChangeToolbar` are the
     * *same instances* the log toolbar uses (so IntelliJ can resolve and show a keymap shortcut
     * hint, matching `JujutsuLogContextMenuActions`) and read the live
     * selection [uiDataSnapshot] just published - they self-disable when [entries] is empty, with
     * no extra guard needed here. A hidden target gets none of them (jj-idea-wiz0): they write by change id, and
     * a hidden target's id would hit the visible commit sharing it. ([uiDataSnapshot] blocks the fall-through to the
     * log table's selection regardless, jj-idea-2cuy.) The fixed-target "…From These"/Duplicate factories have no such
     * data-context enablement, so they're only added once [entries] actually resolved to
     * something to act on.
     */
    private fun MutableList<AnAction>.addChangeActions(repo: JujutsuRepository, entries: List<LogEntry>) {
        add(Separator.create())
        ManagedActions["Jujutsu.NewChange"]?.let(::add)
        if (entries.isNotEmpty()) add(newChangeFromAction(project, repo, entries))
        ManagedActions["Jujutsu.EditChange"]?.let(::add)
        ManagedActions["Jujutsu.RebaseChangeToolbar"]?.let(::add)
        if (entries.isNotEmpty()) add(duplicateChangeAction(project, repo, entries))
    }

    internal fun actionGroupFor(node: BookmarkNode): ActionGroup? = when (node) {
        is BookmarkNode.Local -> {
            val allBookmarks = project.stateModel.references.value[node.repo]?.bookmarks.orEmpty().map { it.bookmark }
            val entries = selectedLogEntries().orEmpty()
            BackgroundActionGroup(
                *buildList {
                    add(copyNameAction(node.item.bookmark.name.name, RefNameKind.BOOKMARK))
                    add(Separator.create())
                    if (!node.onWorkingCopy) add(moveBookmarkToChangeAction(node.repo, node.item.bookmark))
                    ManagedActions["Jujutsu.Bookmark.Advance"]?.let { add(it) }
                    ManagedActions["Jujutsu.Bookmark.Rename"]?.let { add(it) }
                    add(
                        pushBookmarkAction(
                            node.repo,
                            node.item.bookmark,
                            allBookmarks.remoteEntriesFor(node.item.bookmark.localName)
                        )
                    )
                    ManagedActions["Jujutsu.Bookmark.Delete"]?.let { add(it) }
                    ManagedActions["Jujutsu.Bookmark.Forget"]?.let { add(it) }
                    add(Separator.create())
                    ManagedActions["Jujutsu.Bookmark.Filter"]?.let { add(it) }
                    ManagedActions["Jujutsu.Bookmark.Navigate"]?.let { add(it) }
                    if (!node.item.hidden) addChangeActions(node.repo, entries)
                }.toTypedArray()
            )
        }

        is BookmarkNode.Remote -> {
            val entries = selectedLogEntries().orEmpty()
            BackgroundActionGroup(
                *buildList {
                    add(copyNameAction(node.item.bookmark.name.name, RefNameKind.BOOKMARK))
                    add(Separator.create())
                    ManagedActions["Jujutsu.Bookmark.ToggleTrack"]?.let { add(it) }
                    add(Separator.create())
                    ManagedActions["Jujutsu.Bookmark.Filter"]?.let { add(it) }
                    ManagedActions["Jujutsu.Bookmark.Navigate"]?.let { add(it) }
                    if (!node.item.hidden) addChangeActions(node.repo, entries)
                }.toTypedArray()
            )
        }

        is BookmarkNode.Tag -> {
            val entries = selectedLogEntries().orEmpty()
            BackgroundActionGroup(
                *buildList {
                    add(copyNameAction(node.item.tag.name, RefNameKind.TAG))
                    add(Separator.create())
                    add(pushTagAction(node.repo, node.item.tag))
                    add(deleteTagAction(node.repo, node.item.tag))
                    add(Separator.create())
                    add(navigateLogToCommitAction(node.repo, node.item.id.takeUnless { node.item.hidden }))
                    // Tags have no BOOKMARK_TARGET (they aren't bookmarks) so no Filter entry, but
                    // they're still real refs onto a change - the log's change actions apply just
                    // as well here as on a bookmark row (jj-idea-p35f follow-up).
                    if (!node.item.hidden) addChangeActions(node.repo, entries)
                }.toTypedArray()
            )
        }

        is BookmarkNode.WorkingCopy -> {
            val wcEntry = project.stateModel.workingCopies.value.values.firstOrNull { it.repo == node.repo }
            val closest = project.stateModel.closestBookmarks.value[node.repo]
            BackgroundActionGroup(
                createBookmarkAction(wcEntry),
                advanceClosestBookmarkAction(node.repo, closest),
                Separator.create(),
                navigateLogToCommitAction(node.repo, node.id)
            )
        }

        is BookmarkNode.DanglingHead -> {
            val entries = selectedLogEntries().orEmpty()
            BackgroundActionGroup(
                *buildList {
                    add(navigateLogToCommitAction(node.repo, node.id))
                    // The fix for a dangling head is to bookmark it - offer that one click away,
                    // same as the "@" row's own createBookmarkAction (jj-idea-lig7).
                    add(createBookmarkAction(entries.firstOrNull()))
                    addChangeActions(node.repo, entries)
                }.toTypedArray()
            )
        }

        is BookmarkNode.Prefix -> BackgroundActionGroup(copyNameAction(node.copyText(), RefNameKind.FOLDER))

        is BookmarkNode.RepoGroup, is BookmarkNode.Category -> null
    }

    override fun dispose() {
        disposed = true
    }

    private class BookmarkNodeRenderer(private val project: Project) : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean
        ) {
            val node = (value as? DefaultMutableTreeNode)?.userObject as? BookmarkNode ?: return
            // A fresh IssueLinkifier per render, matching every other rendering surface
            // (JujutsuLogTable, JujutsuCommitDetailsPanel, WorkingCopyControlsPanel) - the
            // IssueNavigationConfiguration service lookup is cheap and this keeps a live-edited
            // issue-navigation pattern in Settings picked up without this panel needing its own
            // invalidation path.
            val linkifier = IssueLinkifier(IssueNavigationConfiguration.getInstance(project))
            val canvas = FragmentRecordingCanvas(linkifier = linkifier)
            when (node) {
                is BookmarkNode.WorkingCopy -> {
                    // Bookmark-coloured label (it's showing bookmark name(s)/distance, same as the
                    // toolbar widget), plus a bold "@" marker in the log's own working-copy colour -
                    // the same glyph/colour LogEntryText.appendDecorations appends after a
                    // working-copy row's bookmarks/tags.
                    canvas.colored(JujutsuColors.BOOKMARK) {
                        append(icon(JujutsuIcons::Bookmark))
                        smaller {
                            bold {
                                appendLinkified(node.displayName)
                            }
                        }
                    }
                    canvas.append(" ")
                    canvas.colored(JujutsuColors.WORKING_COPY) { bold { append(WorkingCopy.REF) } }
                }

                is BookmarkNode.RepoGroup -> {
                    icon = RepositoryIcons[node.repo]
                    canvas.append(node.displayName)
                }

                is BookmarkNode.WithRefKind -> {
                    icon = AllIcons.Nodes.Folder
                    canvas.colored(node.refKind.color) {
                        smaller {
                            append(node.displayName)
                        }
                    }
                    // When the remote was last fetched this session, as a time of day (not "5 min ago",
                    // which would sit on screen going stale-wrong until the tree is next repainted).
                    (node as? BookmarkNode.Category)?.remoteName?.let { remote ->
                        FetchTimes.lastFetched(node.repo.directory.path, remote)?.let { at ->
                            canvas.append(" ")
                            canvas.colored(JBColor.GRAY) { smaller { append(fetchTimeLabel(at)) } }
                        }
                    }
                    // A collapsed category/prefix hides its leaves' own ↑n↓m divergence chips, so
                    // roll them up onto the folder itself while collapsed (jj-idea-a7a7, GitHub
                    // #48 Finding 4) - otherwise collapsing would make unsynced/diverged bookmarks
                    // *less* visible, the opposite of the issue's second ask.
                    if (!expanded && node.rollup.isNotable) {
                        canvas.append(" ")
                        canvas.colored(JujutsuColors.DIVERGENT) {
                            smaller {
                                // jj-idea-qr78: counts hidden -> keep just the "needs attention" dot.
                                append(
                                    if (showBookmarkDivergence()) {
                                        node.rollup.divergenceText().ifEmpty { "•" }
                                    } else {
                                        "•"
                                    }
                                )
                            }
                        }
                    }
                }

                is BookmarkNode.Local -> {
                    canvas.smaller {
                        bold(node.onWorkingCopy) { appendBookmarkChip(node.item.bookmark, node.displayName) }
                    }
                }

                is BookmarkNode.Remote -> {
                    canvas.appendBookmarkChip(node.item.bookmark, node.displayName)
                }

                is BookmarkNode.Tag -> {
                    canvas.appendTagChip(node.item.tag, node.displayName)
                }

                is BookmarkNode.DanglingHead -> {
                    // Same slashed-bookmark glyph the log table uses for a dangling head
                    // (JujutsuLogTableRenderers.appendDanglingHeadMarker, jj-idea-lig7) - this row
                    // had no icon at all before (jj-idea-uyu9 follow-up). Then the same
                    // bookmark-coloured "[closest] +n" the working-copy row renders, then the
                    // change id in the log's own style (bold shortest prefix + grey remainder).
                    canvas.colored(JujutsuColors.BOOKMARK) {
                        append(icon(JujutsuIcons::BookmarkNone))
                        smaller {
                            append(danglingHeadLabel(node.closest))
                        }
                    }
                    canvas.append(" ")
                    canvas.smaller { append(node.id) }
                }
            }
            render(canvas)
        }

        /**
         * Replays [canvas]'s recorded fragments onto this renderer: a single leading icon plus a
         * run of styled text. Reuses the same jj-domain rendering vocabulary
         * ([in.kkkev.jjidea.ui.components.LogEntryText]'s `appendBookmarkChip`/`appendTagChip`) and
         * icon-recolouring ([IconResolver]) the log table itself renders bookmark/tag chips with —
         * the same adaptation [in.kkkev.jjidea.ui.components.TextListCellRenderer] does for list
         * cells — so this tree never re-derives icon precedence, colours, strikethrough, or
         * ahead/behind indicators independently.
         *
         * A text fragment's [FragmentRecordingCanvas.Fragment.linkTarget] (set by [appendLinkified]
         * when a bookmark/tag name embeds an issue-tracker reference) is passed through as this
         * fragment's tag, so [JujutsuBookmarksPanel.linkTargetAt]'s `getFragmentTagAt` hit-test can
         * find it and open it on click.
         */
        private fun render(canvas: FragmentRecordingCanvas) {
            for (fragment in canvas.fragments) {
                when (fragment) {
                    is FragmentRecordingCanvas.Fragment.Icon ->
                        icon = IconResolver.resolveIcon(fragment.icon.qualified)

                    // Pixel padding is only ever recorded for the log table's id column.
                    is FragmentRecordingCanvas.Fragment.Gap -> Unit

                    is FragmentRecordingCanvas.Fragment.Text -> {
                        val target = fragment.linkTarget
                        if (target != null) {
                            append(fragment.text, fragment.style, target)
                        } else {
                            append(fragment.text, fragment.style)
                        }
                    }
                }
            }
        }
    }
}

/** Upper bound on [JujutsuBookmarksPanel]'s hydrated-entry cache (jj-idea-6haf). */
private const val HYDRATED_CACHE_SIZE = 64
