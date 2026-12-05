package `in`.kkkev.jjidea.ui.common

import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.BackgroundActionGroup
import `in`.kkkev.jjidea.actions.JujutsuDataKeys
import `in`.kkkev.jjidea.actions.LazyActionById
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.RebaseSourceMode
import `in`.kkkev.jjidea.jj.parseRebaseSourceMode
import `in`.kkkev.jjidea.jj.stateModel
import `in`.kkkev.jjidea.settings.JujutsuApplicationSettings
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.components.LogSearchField
import `in`.kkkev.jjidea.ui.log.*
import `in`.kkkev.jjidea.util.runLater
import `in`.kkkev.jjidea.vcs.initialisedJujutsuRepositories
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import javax.swing.*
import javax.swing.table.TableColumn
import kotlin.reflect.KMutableProperty1

/**
 * Builds the label for a one-line status message (jj-idea-v17o, GitHub #142). Messages can embed
 * raw jj stderr, so the text is collapsed to a single line and the label is allowed to shrink to
 * zero width (JLabel then ellipsizes) rather than forcing the tool window's minimum width to the
 * full message length. The complete text is available as a tooltip.
 */
internal fun statusMessageLabel(text: String): JBLabel =
    JBLabel(text.trim().replace(Regex("\\s+"), " ")).apply {
        minimumSize = Dimension(0, preferredSize.height)
        toolTipText = "<html>" + StringUtil.escapeXmlEntities(text.trim()).replace("\n", "<br>") + "</html>"
    }

abstract class CommitTablePanel<D>(
    protected val project: Project,
    private val toolbarPlace: String,
    dataLoaderFactory: (CommitTablePanel<D>) -> DataLoader,
    initialDetailsOnRight: Boolean = true,
    revsetSearch: Boolean = false,
    configureColumnManager: (JujutsuColumnManager) -> Unit = {}
) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val log = Logger.getInstance(javaClass)

    val columnManager = JujutsuColumnManager().also(configureColumnManager)

    val logTable = JujutsuLogTable(project, columnManager)

    val dataLoader = dataLoaderFactory.invoke(this)

    lateinit var referenceFilterComponent: JujutsuReferenceFilterComponent
    protected lateinit var authorFilterComponent: JujutsuAuthorFilterComponent
    protected lateinit var dateFilterComponent: JujutsuDateFilterComponent

    // Details panel showing selected commit info
    val detailsPanel = JujutsuCommitDetailsPanel(project)

    // Splitter for table and details panel
    var splitter: OnePixelSplitter

    // Always holds [splitter] alone; exists so [installLeftComponent] can wrap this whole
    // table+details area in an outer splitter without [toggleDetailsPosition]'s remove/re-add of
    // [splitter] needing to know whether such a wrapper is present.
    private val centerContainer = JPanel(BorderLayout())

    // Details panel position (true = right, false = bottom)
    var detailsOnRight = initialDetailsOnRight

    // Every filter chip in the toolbar, kept so [resetAllFilters] can clear them (jj-idea-7rxm).
    private var allFilterComponents: List<JujutsuFilterComponent> = emptyList()

    // The tab's Scope chip, shown ahead of the search box; not in [allFilterComponents] so a plain
    // reset keeps it (jj-idea-ehwm.4).
    private var scopeComponent: JujutsuFilterComponent? = null

    /** True when the search box or any narrowing chip (Root included) is active; the scope doesn't count. */
    fun hasNarrowingFilters(): Boolean = searchField.text.isNotBlank() || allFilterComponents.any { it.isActive }

    /**
     * Clears the search text and every narrowing filter chip, so all in-scope loaded rows are
     * visible again. The tab's scope survives unless [includeScope] is set.
     */
    fun resetAllFilters(includeScope: Boolean = false) {
        searchField.text = ""
        allFilterComponents.forEach { it.resetFilter() }
        if (includeScope) scopeComponent?.resetFilter()
    }

    // Search field with regex/match-case/whole-words toggles, and history (jj-idea-lpbv).
    protected val searchField: LogSearchField = LogSearchField(
        placeholder = JujutsuBundle.message("log.filter.text.placeholder"),
        tooltip = JujutsuBundle.message("log.filter.text.tooltip"),
        historyKey = "jujutsu.log.search.history",
        revsetModeAvailable = revsetSearch,
        collapsible = true,
        onFilterChanged = {
            applyFilter()
            onConfigChanged()
        },
        onSubmitted = { text -> onSearchSubmitted(text) },
        onSaveRevsetAlias = if (revsetSearch) { text -> onSaveRevsetAliasRequested(text) } else null,
        project = project,
        repos = { searchRepos() }
    )

    // Filter options state — delegate to [searchField] so persistence (LogWindowConfig) and
    // status-bar code can keep reading/writing these as plain properties.
    var useRegex: Boolean
        get() = searchField.useRegex
        set(value) {
            searchField.useRegex = value
        }
    var matchCase: Boolean
        get() = searchField.matchCase
        set(value) {
            searchField.matchCase = value
        }
    var matchWholeWords: Boolean
        get() = searchField.matchWholeWords
        set(value) {
            searchField.matchWholeWords = value
        }
    var revsetMode: Boolean
        get() = searchField.revsetMode
        set(value) {
            searchField.revsetMode = value
        }

    // Status bar for truncation indicator
    private val statusBar = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isVisible = false
        border = JBUI.Borders.empty(2, 6)
    }

    init {
        Disposer.register(this, detailsPanel)
        // jj-idea-eyf1: logTable now subscribes to logRefresh (to pick up striping changes live),
        // so it must be disposed with the panel or that subscription leaks the panel/project.
        Disposer.register(this, logTable)

        // Install custom renderers
        logTable.installRenderers()

        // Set up initial column visibility
        updateColumnVisibility()

        // Create table panel with toolbar
        val tablePanel = createTablePanel()

        // Create splitter with table panel and details panel
        splitter = createSplitter(tablePanel, detailsOnRight)

        centerContainer.add(splitter, BorderLayout.CENTER)
        add(centerContainer, BorderLayout.CENTER)

        // Wire table selection to details panel. Deferred via runLater (rather than reading
        // logTable.selectedEntries synchronously in the listener) so that a filter change which
        // clears and re-selects the current row (jj-idea-yje9, see
        // JujutsuLogTableModel.withSelectionPreserved) coalesces into a single update: any
        // intermediate selection-changed events this produces are all deferred to the same EDT
        // tick, and by the time the first deferred callback runs, the synchronous
        // clear-then-reselect has already finished - so every deferred callback reads the same
        // final selection. Combined with showCommits()'s no-op-on-unchanged-selection guard, this
        // means the details panel never flashes empty or reloads the same commit's diff twice.
        logTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) runLater { detailsPanel.showCommits(logTable.selectedEntries) }
        }

        dataLoader.load()
    }

    /**
     * Create a splitter with the given orientation.
     */
    private fun createSplitter(tablePanel: JPanel, horizontal: Boolean) =
        OnePixelSplitter(!horizontal, if (horizontal) 0.7f else 0.7f).apply {
            firstComponent = tablePanel
            secondComponent = detailsPanel
        }

    /**
     * Create a panel containing the table with its toolbar.
     */
    private fun createTablePanel() = JPanel(BorderLayout()).apply {
        // Add toolbar at the top
        add(createToolbar(), BorderLayout.NORTH)

        // Add table scroll pane in the center
        add(createLogScrollPane(), BorderLayout.CENTER)

        // Add status bar at the bottom (hidden by default)
        add(statusBar, BorderLayout.SOUTH)
    }

    /**
     * Scroll pane for [logTable], with a "load more" trigger for jj-idea-2c8k's paged log
     * loading — no-op ([in.kkkev.jjidea.ui.common.DataLoader.loadMore]'s default) for loaders
     * that don't page. Listens on the *viewport* itself (not the scrollbar's `BoundedRangeModel`
     * — the viewport's own change event guarantees `viewPosition`/`extentSize` already reflect
     * the new state when the listener runs, where the scrollbar model's isn't guaranteed to have
     * been synced to the viewport yet). Fires on scrolling *and* on the table growing after a
     * previous [DataLoader.loadMore] completes — the same listener naturally re-checks both —
     * once the last visible row is within one page size of what's loaded, so the next page is
     * fetched before the user reaches the bottom rather than after — see
     * docs/design/jj-idea-2c8k-paged-log-loading.md § "When to load more".
     */
    private fun createLogScrollPane() = ScrollPaneFactory.createScrollPane(logTable).also { scrollPane ->
        scrollPane.viewport.addChangeListener {
            val viewport = scrollPane.viewport
            val lastVisibleRow = logTable.rowAtPoint(
                Point(0, viewport.viewPosition.y + viewport.extentSize.height - 1)
            )
            if (lastVisibleRow < 0) return@addChangeListener
            if (lastVisibleRow >= logTable.rowCount - dataLoader.loadMoreDistance) {
                dataLoader.loadMore()
            }
            chaseVisibleStubs(scrollPane)
        }
        // A new graph means new stubs, and in filter mode it lands after the rows (and the viewport event).
        logTable.onGraphUpdated = { SwingUtilities.invokeLater { chaseVisibleStubs(scrollPane) } }
    }

    /**
     * jj-idea-ytvh: asks the loader to keep paging while a visible row draws a "parent not loaded" stub.
     * Re-fires from the viewport listener and after each graph update, so it advances one page at a
     * time and stops once the stub resolves, scrolls out of view or the filter changes.
     */
    private fun chaseVisibleStubs(scrollPane: JScrollPane) {
        val viewport = scrollPane.viewport
        val first = logTable.rowAtPoint(Point(0, viewport.viewPosition.y))
        val last = logTable.rowAtPoint(Point(0, viewport.viewPosition.y + viewport.extentSize.height - 1))
        if (first < 0) return
        val rows = first..(if (last < 0) logTable.rowCount - 1 else last)
        val parents = stubParentsToLoad(rows, logTable.logModel::getEntry, logTable.graphNodes)
        if (parents.isNotEmpty()) dataLoader.loadUntilLoaded(parents)
    }

    private fun createToolbar() = JPanel(BorderLayout()).apply {
        // Create left-side panel with text filter
        val leftPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            // The scope leads: it is the base the search box and the chips narrow within, and it
            // sits outside the overflow-collapsing filter strip so it can never be hidden.
            createScopeComponent()?.let { scope ->
                scopeComponent = scope
                // BoxLayout stretches components up to their maximum size; pin it to the preferred
                // size (which grows with the revset text) so the search box keeps the free width.
                add(
                    object : JPanel(BorderLayout()) {
                        override fun getMaximumSize() = preferredSize
                    }.apply {
                        isOpaque = false
                        alignmentY = CENTER_ALIGNMENT
                        add(scope, BorderLayout.CENTER)
                    }
                )
                add(Box.createHorizontalStrut(JBUI.scale(5)))
                add(
                    JSeparator(SwingConstants.VERTICAL).apply {
                        maximumSize = Dimension(JBUI.scale(2), JBUI.scale(18))
                    }
                )
                add(Box.createHorizontalStrut(JBUI.scale(5)))
            }
            add(searchField)
            add(Box.createHorizontalStrut(5))
            add(createFilterComponents())
        }

        // Create main toolbar with actions on the right
        val toolbar = ActionManager.getInstance().createActionToolbar(
            toolbarPlace,
            createActionGroup(),
            true
        )
        toolbar.targetComponent = this@CommitTablePanel

        // Filters go in CENTER (not WEST) so the action toolbar in EAST always claims its
        // full preferred width first; the filter cluster absorbs whatever width remains and
        // shrinks/clips under pressure instead of pushing New/Edit/Fetch/Push off-screen.
        add(leftPanel, BorderLayout.CENTER)
        add(toolbar.component, BorderLayout.EAST)
    }

    /** The tab's Scope chip, placed before the search box; null (the default) for panels without one. */
    protected open fun createScopeComponent(): JujutsuFilterComponent? = null

    open fun createOtherFilterComponents(): List<JujutsuFilterComponent> = emptyList()

    /**
     * Create the filter action toolbar (Root, Reference, Author, Date, Paths). Backed by an
     * [ActionToolbar] using [FilterPriorityLayoutStrategy] so filters that no longer fit the
     * available width collapse into a click-only "»" menu ([FilterOverflowButton]) — hiding unapplied filters
     * before applied ones, without reordering whatever stays visible — rather than being pushed
     * off-screen and becoming completely unreachable.
     */
    private fun createFilterComponents(): JComponent {
        val filters = mutableListOf<JujutsuFilterComponent>()
        allFilterComponents = filters
        filters += createOtherFilterComponents()

        // Reference filter (bookmarks, tags, @)
        referenceFilterComponent =
            JujutsuReferenceFilterComponent(logTable.logModel, project, this@CommitTablePanel).apply {
                initUi()
                initialize()
            }
        Disposer.register(this@CommitTablePanel, referenceFilterComponent)
        filters += referenceFilterComponent

        // Author filter
        authorFilterComponent = JujutsuAuthorFilterComponent(logTable.logModel, project).apply {
            initUi()
            initialize()
        }
        filters += authorFilterComponent

        // Wire the log row's own click actions (jj-idea-iesq) to these filter components: a
        // clicked bookmark/tag chip's "Filter log to this reference" and an author name's
        // "Filter log by this author" both go through project.stateModel rather than a direct
        // reference, since the actions are built statically in JujutsuLogContextMenuActions
        // without a handle to this panel. Both toggle: triggering the same reference/author again
        // while it's already the active filter clears it instead of re-applying it, so repeatedly
        // clicking the same bookmark chip or menu item acts as an on/off switch.
        project.stateModel.filterToReference.connect(this@CommitTablePanel) { name ->
            if (referenceFilterComponent.getSelectedReferenceName() == name) {
                referenceFilterComponent.clearReference()
            } else {
                referenceFilterComponent.selectReference(name)
            }
        }
        project.stateModel.filterByAuthor.connect(this@CommitTablePanel) { email ->
            if (authorFilterComponent.getSelectedAuthors() == setOf(email)) {
                authorFilterComponent.setSelectedAuthors(emptySet())
            } else {
                authorFilterComponent.setSelectedAuthors(setOf(email))
            }
        }

        // Date filter
        dateFilterComponent = JujutsuDateFilterComponent(logTable.logModel).apply {
            initUi()
            initialize()
        }
        filters += dateFilterComponent
        // Note: Paths filter is omitted in unified mode as it requires a single root

        val group =
            BackgroundActionGroup(*filters.map { FilterComponentAction(it) }.toTypedArray(), FilterOverflowAction())
        val toolbar = ActionManager.getInstance().createActionToolbar("JujutsuLogFilters", group, true).apply {
            targetComponent = this@CommitTablePanel
            layoutStrategy = FilterPriorityLayoutStrategy
        }
        return toolbar.component
    }

    /**
     * Wraps a [JujutsuFilterComponent] as a toolbar action so it can participate in
     * [FilterPriorityLayoutStrategy] overflow: clicking it (whether shown inline or selected from
     * the "»" menu once collapsed) opens the filter's own selection popup.
     */
    private class FilterComponentAction(private val component: JujutsuFilterComponent) :
        AnAction(),
        CustomComponentAction {
        override fun createCustomComponent(presentation: Presentation, place: String): JComponent = component

        override fun updateCustomComponent(component: JComponent, presentation: Presentation) {
            component.isEnabled = presentation.isEnabled
        }

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabledAndVisible = component.isVisible
        }

        override fun actionPerformed(e: AnActionEvent) {
            component.openPopup()
        }
    }

    /**
     * Extra actions shown at the left of the toolbar, ahead of Refresh. Empty by default;
     * subclasses override to add surface-specific one-click actions (e.g. New/Edit in the
     * main log toolbar). Not shown in the file history toolbar.
     */
    protected open fun primaryActions(): List<AnAction> = emptyList()

    private fun createActionGroup(): BackgroundActionGroup {
        val primary = primaryActions()
        val dragScope = arrayOf(
            DragScopeAction(RebaseSourceMode.REVISION, AllIcons.Vcs.CommitNode),
            DragScopeAction(RebaseSourceMode.SOURCE, AllIcons.General.Tree),
            DragScopeAction(RebaseSourceMode.BRANCH, AllIcons.Vcs.Branch),
            Separator.create()
        )
        return BackgroundActionGroup(
            *primary.toTypedArray(),
            *(if (primary.isEmpty()) emptyArray() else arrayOf(Separator.create())),
            RefreshAction(),
            Separator.create(),
            LazyActionById("Jujutsu.GitFetch"),
            LazyActionById("Jujutsu.GitPush"),
            Separator.create(),
            *dragScope,
            ViewOptionsAction()
        )
    }

    /**
     * Hook called whenever any persisted UI state changes (column visibility, details position,
     * filter options, or search text). Subclasses override to persist to their [LogWindowConfig].
     */
    open fun onConfigChanged() {}

    /**
     * Hook called when Enter is pressed in the search field with non-blank [text]. Default no-op;
     * [UnifiedJujutsuLogPanel] overrides this to apply its filter without waiting out the typing pause. File history does not opt in — its results are
     * already the complete history of the file, so there is no "outside the window" to search.
     */
    protected open fun onSearchSubmitted(text: String) {}

    /** The search box's "Save as alias…" (jj-idea-ehwm.6) was clicked with the revset [text]. */
    protected open fun onSaveRevsetAliasRequested(text: String) {}

    /** The repositories the search box completes bookmarks, tags and aliases for. */
    protected open fun searchRepos(): List<JujutsuRepository> = project.initialisedJujutsuRepositories.toList()

    /**
     * The toolbar Refresh button's full behaviour: re-read the log rows *and* every state
     * derived from the repo's current operation. Both are needed (GitHub #115 / jj-idea-bbn3)
     * — [DataLoader.forceRefresh] only reloads rows, so bookmarks/working copy/closestBookmarks
     * would stay stale for users whose op_heads VFS watch never fires (e.g. network drives),
     * leaving manual Refresh as their only path to external changes but not actually
     * re-reading them. Deliberately does *not* fire logRefresh itself: rows are already being
     * reloaded here, and notifying would make every open log panel reload a second time.
     */
    internal fun manualRefresh() {
        log.info("Refresh action triggered")
        project.stateModel.invalidateRepositoryState()
        dataLoader.forceRefresh()
    }

    /**
     * Refresh action - reload commits from all repositories.
     */
    private inner class RefreshAction : AnAction(
        JujutsuBundle.message("log.action.refresh"),
        JujutsuBundle.message("log.action.refresh.tooltip"),
        AllIcons.Actions.Refresh
    ) {
        override fun actionPerformed(e: AnActionEvent) = manualRefresh()
    }

    /**
     * View options popup - column visibility, details position, and other per-table display
     * toggles, grouped under labeled separators rather than nested submenus (jj-idea-lgo4: fewer
     * clicks than the old separate Columns / Details Position submenus).
     */
    private inner class ViewOptionsAction : PopupActionGroup(
        "log.action.view.options",
        createViewOptionsActionGroup()
    ) {
        init {
            templatePresentation.icon = AllIcons.Actions.Show
            templatePresentation.description = JujutsuBundle.message("log.action.view.options.tooltip")
        }
    }

    /**
     * Action to position details on the right.
     */
    private inner class DetailsOnRightAction : ToggleAction(JujutsuBundle.message("log.action.details.right")) {
        override fun isSelected(e: AnActionEvent) = detailsOnRight

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (state && !detailsOnRight) {
                toggleDetailsPosition()
            }
        }
    }

    /**
     * Action to position details on the bottom.
     */
    private inner class DetailsOnBottomAction : ToggleAction(JujutsuBundle.message("log.action.details.bottom")) {
        override fun isSelected(e: AnActionEvent) = !detailsOnRight

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (state && detailsOnRight) {
                toggleDetailsPosition()
            }
        }
    }

    /**
     * Update table column visibility based on column manager settings.
     */
    open fun updateColumnVisibility() {
        val columnModel = logTable.columnModel
        val tableModel = logTable.logModel

        // Store current columns
        val existingColumns = mutableListOf<TableColumn>()
        for (i in 0 until columnModel.columnCount) {
            existingColumns.add(columnModel.getColumn(i))
        }

        // Remove all columns
        while (columnModel.columnCount > 0) {
            columnModel.removeColumn(columnModel.getColumn(0))
        }

        // Add back only visible columns
        for (idx in 0 until tableModel.columnCount) {
            if (columnManager.isColumnVisible(idx)) {
                // Try to reuse existing column or create new one
                val column =
                    existingColumns.find { it.modelIndex == idx }
                        ?: TableColumn(idx)

                columnModel.addColumn(column)
            }
        }

        // Re-install renderers
        logTable.installRenderers()
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[DiffDataKeys.EDITOR_TAB_DIFF_PREVIEW] = detailsPanel.diffPreview
        // The toolbar's targetComponent is this panel, not logTable, and DataManager only
        // walks up from a target component - so log-selection keys must be forwarded here for
        // toolbar actions (e.g. New/Edit) to see the current selection.
        logTable.selectedEntry?.let { sink[JujutsuDataKeys.LOG_ENTRY] = it }
        logTable.selectedEntries.takeIf { it.isNotEmpty() }?.let { sink[JujutsuDataKeys.LOG_ENTRIES] = it }
    }

    abstract fun onDataLoaded(newData: D)

    /** A refresh completed with nothing to apply (data identical to what is shown). */
    open fun onRefreshUnchanged() {}

    abstract fun updateTableStuff()

    inner class ToggleColumnAction(
        resourceKeySuffix: String,
        private val property: KMutableProperty1<JujutsuColumnManager, Boolean>
    ) : ToggleAction(JujutsuBundle.message("log.column.toggle.$resourceKeySuffix")) {
        override fun isSelected(e: AnActionEvent) = property.getter.invoke(columnManager)

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            property.setter.invoke(columnManager, state)
            updateTableStuff()
            onConfigChanged()
        }
    }

    /**
     * Toggle for "Fit columns to window width" (jj-idea-lzq7): flexes the graph+description
     * column and squeezes the fixed columns to avoid horizontal scroll, vs. honoring each
     * column's exact persisted width (today's manual-scroll behavior). Unlike [ToggleColumnAction]
     * this doesn't rebuild the column model - it only needs to re-run the width policy.
     */
    private inner class FitColumnsToWidthAction :
        ToggleAction(
            JujutsuBundle.message("log.column.toggle.fitwidth"),
            JujutsuBundle.message("log.column.toggle.fitwidth.tooltip"),
            null
        ) {
        override fun isSelected(e: AnActionEvent) = columnManager.fitColumnsToWidth

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            columnManager.fitColumnsToWidth = state
            logTable.applyColumnWidthPolicy()
            onConfigChanged()
        }
    }

    open fun createViewOptionsActionGroup() = DefaultActionGroup().apply {
        addSeparator(JujutsuBundle.message("log.view.group.columns"))
        addAction(ToggleColumnAction("status", JujutsuColumnManager::showStatus))
        addAction(ToggleColumnAction("changeid", JujutsuColumnManager::showChangeId))
        addAction(ToggleColumnAction("description", JujutsuColumnManager::showDescription))
        addAction(ToggleColumnAction("decorations", JujutsuColumnManager::showDecorations))
        addAction(ToggleColumnAction("author", JujutsuColumnManager::showAuthorColumn))
        addAction(ToggleColumnAction("committer", JujutsuColumnManager::showCommitterColumn))
        addAction(ToggleColumnAction("date", JujutsuColumnManager::showDateColumn))
        addSeparator()
        addAction(FitColumnsToWidthAction())
        addSeparator(JujutsuBundle.message("log.view.group.details"))
        addAction(DetailsOnRightAction())
        addAction(DetailsOnBottomAction())
        addSeparator()
        addAction(StripedRowsAction())
        addAction(CommitTooltipsAction())
        addAction(BookmarkDivergenceAction())
        addAction(AlignLogColumnsAction())
    }

    /**
     * One of three mutually-exclusive icon toggle buttons, sitting directly in the toolbar (not
     * nested in a popup), for the drag-rebase source scope (jj-idea-j8ij, redesigned twice by
     * jj-idea-d3u5): `-r` (only the dragged commit), `-s` (plus descendants), or `-b` (its whole
     * branch). Same radio pattern as [DetailsOnRightAction]/[DetailsOnBottomAction] above extended
     * to three options - `isSelected`/`setSelected` make the three mutually exclusive, and a plain
     * [ToggleAction] with an icon and no text, placed as toolbar siblings, is what the platform
     * itself renders as a pressed/highlighted icon group (the same look e.g. a diff viewer's
     * unified/side-by-side toggle has) - no custom component needed. Read once per gesture by
     * [in.kkkev.jjidea.ui.log.JujutsuLogTableDnD.resolveLive], not live per mouse-move - see
     * [in.kkkev.jjidea.ui.dnd.DragContextHolder.forPayload]'s doc.
     */
    private inner class DragScopeAction(private val mode: RebaseSourceMode, icon: Icon) : ToggleAction(
        JujutsuBundle.message("log.action.dragscope.${mode.name.lowercase()}"),
        JujutsuBundle.message("log.action.dragscope.${mode.name.lowercase()}.tooltip"),
        icon
    ) {
        override fun isSelected(e: AnActionEvent) =
            parseRebaseSourceMode(JujutsuSettings.getInstance(project).state.dragRebaseSourceMode) == mode

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            if (state) {
                JujutsuSettings.getInstance(project).state.dragRebaseSourceMode = mode.name
            }
        }
    }

    /**
     * Toggle for alternating row background colors (jj-idea-n22a: moved here from a global
     * Settings checkbox, same as [CommitTooltipsAction]). Unlike the tooltip toggle, striping is
     * applied eagerly rather than read live, so this still needs to broadcast [stateModel]'s
     * logRefresh - [JujutsuLogTable]'s existing subscription re-applies it to every open log and
     * history table immediately, including this one.
     */
    private inner class StripedRowsAction : ToggleAction(
        JujutsuBundle.message("log.action.striped.rows"),
        JujutsuBundle.message("log.action.striped.rows.tooltip"),
        null
    ) {
        override fun isSelected(e: AnActionEvent) =
            JujutsuSettings.getInstance(project).state.stripedLogRows

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            JujutsuSettings.getInstance(project).state.stripedLogRows = state
            project.stateModel.logRefresh.notify(Unit)
        }
    }

    /**
     * Toggle for showing the commit-details tooltip when hovering a log row (jj-idea-lgo4: moved
     * here from a global Settings checkbox). The underlying state stays project-global -
     * [JujutsuLogTable]'s hover-tooltip callback reads it live - but the control now lives on
     * each table's toolbar, next to the other display toggles it affects.
     *
     * Labelled "Hover Tooltips" rather than "Commit Tooltips" (jj-idea-uyu9): the same
     * [in.kkkev.jjidea.settings.JujutsuSettingsState.showLogHoverTooltip] flag now also gates the
     * bookmarks panel's own row tooltip
     * ([in.kkkev.jjidea.ui.log.bookmarks.JujutsuBookmarksPanel.installTooltip]), so the toggle's
     * name needed to stop implying "commits" specifically. The Kotlin field name is unchanged to
     * avoid churning already-persisted settings XML.
     */
    private inner class CommitTooltipsAction : ToggleAction(
        JujutsuBundle.message("log.action.tooltips"),
        JujutsuBundle.message("log.action.tooltips.tooltip"),
        null
    ) {
        override fun isSelected(e: AnActionEvent) =
            JujutsuSettings.getInstance(project).state.showLogHoverTooltip

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            JujutsuSettings.getInstance(project).state.showLogHoverTooltip = state
        }
    }

    /**
     * Toggle for the ↑n↓m ahead/behind counts on bookmark chips (jj-idea-qr78, GitHub #128).
     * Display-only and application-wide - the counts are still loaded, since push enablement and
     * the bookmarks panel's roll-up marker depend on them. Broadcasts logRefresh on every open
     * project so log tables and bookmarks panels repaint immediately.
     */
    private inner class BookmarkDivergenceAction : ToggleAction(
        JujutsuBundle.message("log.action.bookmark.divergence"),
        JujutsuBundle.message("log.action.bookmark.divergence.tooltip"),
        null
    ) {
        override fun isSelected(e: AnActionEvent) =
            JujutsuApplicationSettings.getInstance().state.showBookmarkDivergence

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            JujutsuApplicationSettings.getInstance().state.showBookmarkDivergence = state
            ProjectManager.getInstance().openProjects.forEach { it.stateModel.logRefresh.notify(Unit) }
        }
    }

    /**
     * Toggle for padding the log's status icons and change id to fixed widths so descriptions line
     * up (jj-idea-t04a, GitHub #91). Off by default. Display-only and application-wide, like
     * [BookmarkDivergenceAction]; broadcasts logRefresh so open logs repaint immediately.
     */
    private class AlignLogColumnsAction : ToggleAction(
        JujutsuBundle.message("log.action.align.columns"),
        JujutsuBundle.message("log.action.align.columns.tooltip"),
        null
    ) {
        override fun isSelected(e: AnActionEvent) = JujutsuApplicationSettings.getInstance().state.alignLogColumns

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            JujutsuApplicationSettings.getInstance().state.alignLogColumns = state
            ProjectManager.getInstance().openProjects.forEach { it.stateModel.logRefresh.notify(Unit) }
        }
    }

    /**
     * Apply the current filter text to the table.
     */
    private fun applyFilter() {
        val filterText = searchField.text
        log.info(
            "Applying filter: '$filterText' " +
                "(regex=$useRegex, matchCase=$matchCase, wholeWords=$matchWholeWords, revset=$revsetMode)"
        )
        logTable.logModel.setFilter(filterText, useRegex, matchCase, matchWholeWords, revsetMode)
    }

    /**
     * Update the status bar to indicate when the log is truncated by a hard limit and offer a
     * way to raise it. With jj-idea-2c8k's paged loading active ([paged]), more history is always just a
     * scroll away, so there is nothing useful to say here - the scrollbar itself already
     * communicates "there's more," and a permanent "showing N changes" strip below the table was
     * found to be pointless noise in manual testing; the status bar stays hidden entirely in that
     * mode. [limit] is the *page size* in paged mode, not a true total cap (more loads on demand —
     * see [in.kkkev.jjidea.ui.log.PagedLogWindow]), which is exactly why the truncation message
     * below (written for the non-paged, hard-limit case) would be actively wrong there.
     */
    protected fun updateStatusBar(entryCount: Int, limit: Int, paged: Boolean) {
        if (paged) {
            statusBar.isVisible = false
            return
        }
        if (entryCount < limit) {
            statusBar.isVisible = false
            return
        }
        statusBar.removeAll()
        statusBar.add(
            JBLabel(JujutsuBundle.message("log.status.truncated", entryCount, limit))
        )
        statusBar.add(
            HyperlinkLabel(JujutsuBundle.message("log.status.truncated.link")).apply {
                addHyperlinkListener {
                    ShowSettingsUtil.getInstance()
                        .showSettingsDialog(project, JujutsuBundle.message("settings.title"))
                }
            }
        )
        statusBar.isVisible = true
    }

    /**
     * Shows a plain one-line message in the status bar strip below the table, replacing whatever
     * was there (e.g. the truncation notice). Used by [UnifiedJujutsuLogPanel] to report the
     * outcome of a whole-repo search (jj-idea-lpbv).
     */
    protected fun showStatusMessage(text: String) {
        statusBar.removeAll()
        statusBar.add(statusMessageLabel(text))
        statusBar.isVisible = true
    }

    /**
     * Hides the status bar strip. Called before a whole-repo search's result message would
     * otherwise linger.
     */
    protected fun clearStatusMessage() {
        statusBar.removeAll()
        statusBar.isVisible = false
    }

    /**
     * Wraps the whole table+details area in an outer horizontal splitter with [component] as its
     * first (left) child, initially shown or hidden per [initiallyVisible], with [gutter] pinned
     * outside the splitter (west of it) and always visible regardless of that state. Used by
     * [in.kkkev.jjidea.ui.log.UnifiedJujutsuLogPanel] to host the bookmarks panel (jj-idea-b2ae)
     * to the left of the log table, git4idea-Branches-dashboard style — [gutter] is the
     * discoverable click target that survives collapsing [component], analogous to the multi-repo
     * root gutter's always-visible strip ([in.kkkev.jjidea.ui.log.JujutsuRootGutterRenderer]).
     *
     * [proportionKey] is a global (not per-window) [com.intellij.ide.util.PropertiesComponent] key for the splitter
     * width, the same scheme git4idea's Branches dashboard uses for its own splitter.
     *
     * Must be called after this panel's `init` has run (so [centerContainer] already holds
     * [splitter]) — i.e. from a subclass's own `init` block, never from this class's constructor.
     * Returns the outer splitter so the caller can toggle [OnePixelSplitter.firstComponent]
     * between `null` and [component] later.
     */
    protected fun installLeftComponent(
        component: JComponent,
        gutter: JComponent,
        proportionKey: String,
        initiallyVisible: Boolean
    ): OnePixelSplitter {
        remove(centerContainer)
        val splitter = OnePixelSplitter(false, proportionKey, 0.25f).apply {
            firstComponent = if (initiallyVisible) component else null
            secondComponent = centerContainer
        }
        val wrapper = JPanel(BorderLayout()).apply {
            add(gutter, BorderLayout.WEST)
            add(splitter, BorderLayout.CENTER)
        }
        add(wrapper, BorderLayout.CENTER)
        return splitter
    }

    /**
     * Toggle the details panel position between right and bottom.
     */
    private fun toggleDetailsPosition() {
        detailsOnRight = !detailsOnRight

        // Remove old splitter
        centerContainer.remove(splitter)

        // Create new splitter with new orientation
        val tablePanel = createTablePanel()
        splitter = createSplitter(tablePanel, detailsOnRight)

        // Add new splitter
        centerContainer.add(splitter, BorderLayout.CENTER)

        // Refresh UI
        centerContainer.revalidate()
        centerContainer.repaint()

        onConfigChanged()

        log.info("Details panel position toggled to ${if (detailsOnRight) "right" else "bottom"}")
    }

    /**
     * Refresh the file history. Clears any active navigation-expansion so the log returns
     * to the configured revset/limit view.
     *
     * Bound to [in.kkkev.jjidea.jj.JujutsuStateModel.logRefresh] (`UnifiedJujutsuLogPanel`'s
     * `setupStateListener`), which fires after **every write**, not just an explicit user
     * Refresh click — so this must call [in.kkkev.jjidea.ui.common.DataLoader.refresh] (the
     * cheap, page-1-only path for a paged loader), not [in.kkkev.jjidea.ui.common.DataLoader
     * .forceRefresh] (paged re-verification of every loaded page). Calling `forceRefresh()`
     * here would fire it after every single write, defeating the entire point of jj-idea-2c8k
     * (GitHub #69) — found via manual testing after this bug shipped. The toolbar's explicit
     * [manualRefresh] is the only caller that should use `forceRefresh()` — it's also the only
     * caller that invalidates repository state (bookmarks/working copy/closestBookmarks), so
     * this per-write path doesn't pick up an extra jj invocation per repo on every write.
     */
    fun refresh() {
        log.info("Refreshing log entries")
        logTable.clearNavigation()
        dataLoader.clearExpansions()
        dataLoader.refresh()
    }
}

@Suppress("ComponentNotRegistered")
open class PopupActionGroup(shortNameResourceKey: String, vararg actions: AnAction) :
    DefaultActionGroup(JujutsuBundle.message(shortNameResourceKey), actions.toList()),
    ActionUpdateThreadAware.Recursive {
    init {
        getTemplatePresentation().isPopupGroup = true
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
