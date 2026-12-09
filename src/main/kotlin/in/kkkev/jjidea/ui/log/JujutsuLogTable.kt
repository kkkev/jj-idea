package `in`.kkkev.jjidea.ui.log

import com.intellij.ide.DataManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vcs.IssueNavigationConfiguration
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import `in`.kkkev.jjidea.actions.BackgroundActionGroup
import `in`.kkkev.jjidea.actions.JujutsuDataKeys
import `in`.kkkev.jjidea.actions.invokeEnterBoundAction
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.components.IssueLinkifier
import `in`.kkkev.jjidea.ui.components.installIconAwareTableTooltip
import `in`.kkkev.jjidea.ui.log.JujutsuLogContextMenuActions.clickActionGroup
import `in`.kkkev.jjidea.ui.log.JujutsuLogTableModel.Companion.COLUMN_ROOT_GUTTER
import `in`.kkkev.jjidea.ui.log.JujutsuLogTableModel.Companion.COLUMN_TRAILING_SPACER
import `in`.kkkev.jjidea.ui.log.JujutsuLogTableModel.Companion.columnKey
import kotlinx.datetime.Instant
import java.awt.Component
import java.awt.Cursor
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.*
import java.awt.font.FontRenderContext
import javax.swing.JTable
import javax.swing.JViewport
import javax.swing.ListSelectionModel
import javax.swing.RepaintManager
import javax.swing.event.*
import javax.swing.table.AbstractTableModel

/**
 * Custom table for displaying Jujutsu commit log.
 *
 * Built from scratch using JTable - no dependency on IntelliJ's VcsLogGraphTable.
 * This gives us complete control over rendering and behavior.
 */
class JujutsuLogTable(
    // internal, not private: JujutsuLogTableRenderers.installRenderers (a same-package extension
    // function) needs it to fetch IssueNavigationConfiguration for the graph+description renderer
    // (jj-idea-91qf).
    internal val project: Project,
    val columnManager: JujutsuColumnManager = JujutsuColumnManager.DEFAULT
) : JBTable(JujutsuLogTableModel()), Disposable, UiDataProvider {
    private val log = Logger.getInstance(javaClass)

    // Graph nodes for rendering (populated when data is loaded)
    var graphNodes: Map<ChangeKey, GraphNode> = emptyMap()
        private set

    // Currently hovered row for targeted repaint
    var hoveredRow: Int = -1
        private set

    // (View) row/column of the currently-hovered clickable link (jj-idea-iesq) - i.e. the exact
    // cell clickTargetAt(e) last resolved non-null for, or -1/-1 when the pointer isn't over one.
    // Read by UserCellRenderer (via TextTableCellRenderer) to underline only that cell's link,
    // matching the "colored always, underlined only on hover" convention (SimpleTextAttributes
    // .LINK_PLAIN_ATTRIBUTES vs .LINK_ATTRIBUTES) used elsewhere in the platform, e.g.
    // VcsLogGraphTable's empty-state links.
    var hoveredLinkRow: Int = -1
        private set
    var hoveredLinkCol: Int = -1
        private set

    // The long graph edge currently under the pointer (jj-idea-sc8m: hover-to-preview,
    // click-to-navigate for an edge whose other end is off-viewport, or an unresolved-parent
    // stub with no other end at all). Read by JujutsuGraphAndDescriptionRenderer to thicken the
    // hovered span and swap in the edge's own tooltip.
    var hoveredEdge: HoveredEdge? = null
        private set

    // The renderer currently installed on the graph column (set in updateGraph, same lifetime as
    // its own edgeIndexCache) - lets edgeIndex() below share that one cache instead of keeping a
    // second, separately-built index alive per graph update (jj-idea-a0wp).
    private var graphRenderer: JujutsuGraphAndDescriptionRenderer? = null

    // Last mouse position seen by mouseMoved, null once the pointer has left the table
    // (mouseExited) - kept so a scroll-triggered refreshHoverState (no new mouse event of its own)
    // can re-evaluate the long-edge hover at the same screen position.
    private var lastMousePoint: Point? = null

    // Root gutter state: true = expanded (shows repo name), false = collapsed (just colored strip).
    // Defaults to expanded for discoverability (GitHub #10); restored/persisted per-tab via
    // LogWindowConfig.rootGutterExpanded in UnifiedJujutsuLogPanel.
    var isRootGutterExpanded: Boolean = true

    // Callback when gutter expansion changes (for column width adjustment)
    var onGutterExpansionChanged: (() -> Unit)? = null

    /**
     * Width of the gutter strip when collapsed.
     */
    val gutterCollapsedWidth: Int get() = JBUI.scale(8)

    /**
     * Width of the gutter when expanded (includes repo name).
     * Calculated based on longest repo name.
     */
    val gutterExpandedWidth: Int
        get() {
            val fm = getFontMetrics(font)
            val maxWidth = logModel.getAllRoots().maxOfOrNull { fm.stringWidth(it.displayName) } ?: 0
            return maxWidth + 16 // padding
        }

    @Volatile
    private var pendingSelection: ChangeKey? = null

    // Set by requestSelection(), kept alive until clearNavigation() so loadCommits overwrites can
    // trigger re-expansion from the cache.
    private var pendingSelectionIsExplicit = false

    // True while an expansion background task is in flight; prevents duplicate concurrent loads.
    private var expansionPending = false

    var onSelectionExpansionNeeded: ((ChangeKey) -> Unit)? = null

    /**
     * Called when an explicit selection target is loaded but hidden by an active filter, so it
     * can never become a row (jj-idea-7rxm). The pending selection is dropped first.
     */
    var onSelectionHiddenByFilter: ((ChangeKey) -> Unit)? = null

    // True between a logRefresh and the setEntries() it produces: the model is stale, so a
    // selection requested now must wait for the fresh rows (jj-idea-vd5j).
    private var refreshPending = false

    /**
     * Call when a refresh of the model has been started. A [requestSelection] arriving before the
     * next [setEntries] (e.g. Undo's `invalidate(select = WorkingCopy)`) is then deferred to the
     * fresh rows instead of resolving against - and scrolling to - the stale ones, where the target
     * row may since have moved.
     */
    fun markRefreshPending() {
        refreshPending = true
    }

    /**
     * Call when a refresh finished without producing new rows (the merged set was unchanged, so no
     * [setEntries] follows). Lifts the [markRefreshPending] deferral - otherwise it would stay set
     * forever and silently swallow every later [requestSelection] - and replays a selection that was
     * deferred meanwhile (jj-idea-7rxm).
     */
    fun refreshSettledUnchanged() {
        if (!refreshPending) return
        refreshPending = false
        pendingSelection?.let(::requestSelection)
    }

    fun requestSelection(changeKey: ChangeKey) {
        // Try immediate selection from current model data (e.g., annotation click with no pending refresh).
        // Stored as pending until found, so setEntries() can apply it once a refresh/expansion lands it.
        pendingSelection = changeKey
        pendingSelectionIsExplicit = true
        expansionPending = false
        if (refreshPending) return
        if (selectEntry(changeKey.repo, changeKey.revision)) {
            // Done: a later setEntries() carries the (now selected) row through on its own. Left
            // pending, it would scroll back to this row on the next page load, however far the
            // user had since scrolled away.
            pendingSelection = null
        } else if (logModel.isLoaded(changeKey)) {
            log.info("requestSelection: $changeKey is loaded but hidden by a filter")
            clearNavigation()
            onSelectionHiddenByFilter?.invoke(changeKey)
        } else {
            log.info("requestSelection: entry not in current model, triggering expansion")
            expansionPending = true
            onSelectionExpansionNeeded?.invoke(changeKey)
        }
    }

    /**
     * Clear navigation state. Call when the user explicitly refreshes so the log returns to the
     * configured revset rather than the expansion view.
     */
    fun clearNavigation() {
        pendingSelection = null
        pendingSelectionIsExplicit = false
        expansionPending = false
    }

    /**
     * Toggle the root gutter expansion state.
     */
    fun toggleRootGutter() {
        isRootGutterExpanded = !isRootGutterExpanded
        updateGutterColumnWidth()
        onGutterExpansionChanged?.invoke()
    }

    /**
     * Update the gutter column width based on current expansion state.
     */
    private fun updateGutterColumnWidth() {
        for (i in 0 until columnModel.columnCount) {
            val column = columnModel.getColumn(i)
            if (column.modelIndex == COLUMN_ROOT_GUTTER) {
                val newWidth = if (isRootGutterExpanded) gutterExpandedWidth else gutterCollapsedWidth
                column.minWidth = newWidth
                column.maxWidth = newWidth
                column.preferredWidth = newWidth
                column.width = newWidth
                break
            }
        }
        // Force table to recalculate layout
        revalidate()
        repaint()
    }

    init {
        // Single selection mode for now
        selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION

        // Git-parity header (jj-idea-rozx / GitHub #78): same JBTable.InvisibleResizableHeader
        // VcsLogGraphTable uses for a zero-height header (no blank row) that still resizes/reorders
        // by dragging in the body. Root gutter and the trailing spacer are excluded - neither should
        // be draggable (see COLUMN_TRAILING_SPACER's doc for why the spacer exists at all).
        //
        // Must use the setter method, not `tableHeader = ...`: JTable has both a protected
        // `tableHeader` field and a setter/getter pair, and Kotlin's property syntax resolves to the
        // raw field here, bypassing setTableHeader's `newHeader.setTable(this)` - leaving an NPE
        // waiting in InvisibleResizableHeader.canMoveOrResizeColumn.
        setTableHeader(
            object : InvisibleResizableHeader() {
                override fun canMoveOrResizeColumn(modelIndex: Int) = super.canMoveOrResizeColumn(modelIndex) &&
                    modelIndex != COLUMN_ROOT_GUTTER &&
                    modelIndex != COLUMN_TRAILING_SPACER
            }
        )
        tableHeader.resizingAllowed = true

        // Disable auto-resize to allow manual column sizing
        autoResizeMode = AUTO_RESIZE_OFF

        // Row height for better readability
        rowHeight = 22

        // Striped rows for better readability (jj-idea-eyf1: off-switch in settings).
        setStriped(JujutsuSettings.getInstance(project).state.stripedLogRows)
        project.stateModel.logRefresh.connect(this) {
            setStriped(JujutsuSettings.getInstance(project).state.stripedLogRows)
        }

        // Disable expandable items — we handle text truncation via TruncatingLeftRightLayout.
        // Without this, JBTable's ExpandableItemsHandler wraps our renderer in
        // ExpandedItemRendererComponentWrapper when getPreferredSize() exceeds column width,
        // causing graph+description to overpaint adjacent columns on hover.
        setExpandableItemsEnabled(false)

        // Enable hover effect and tooltip cell tracking
        addMouseMotionListener(
            object : MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    lastMousePoint = e.point
                    refreshHoverState(e.point)
                }
            }
        )

        // Long-edge hover (jj-idea-sc8m) depends on the viewport, not just the pointer: scrolling
        // without moving the mouse changes which end of an edge counts as visible (and, for a
        // both-ends-off-screen edge, which side of the new viewport the hover row falls in), so the
        // thickened span/direction would otherwise go stale until the next mouseMoved. Re-run the
        // same hover logic at the last known pointer position whenever the enclosing viewport
        // scrolls - mirrors installHideOnScroll's viewport (re)binding in IconAwareTooltip.kt.
        run {
            var boundViewport: JViewport? = null
            val onScroll = ChangeListener { lastMousePoint?.let { refreshHoverState(it) } }
            fun rebind() {
                val viewport = parent as? JViewport
                if (viewport === boundViewport) return
                boundViewport?.removeChangeListener(onScroll)
                boundViewport = viewport
                viewport?.addChangeListener(onScroll)
            }
            addHierarchyListener { e ->
                if (e.changeFlags and HierarchyEvent.PARENT_CHANGED.toLong() != 0L) rebind()
            }
            rebind()
        }

        // Clear the long-edge hover (jj-idea-sc8m) when the pointer leaves the table entirely -
        // mouseMoved above only ever narrows/moves it, never fires once the pointer is gone.
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseExited(e: MouseEvent) {
                    lastMousePoint = null
                    hoveredEdge?.let { old ->
                        hoveredEdge = null
                        repaintRows(old.span)
                    }
                }
            }
        )

        // Register custom tooltip that renders all tooltips via IconAwareHtmlPane, so chip
        // <img> tags render correctly and all tooltips have consistent styling.
        // jj-idea-tknb: off-switch, read live (not cached) so it applies without restart.
        installIconAwareTableTooltip(
            this,
            project,
            isEnabled = { JujutsuSettings.getInstance(project).state.showLogHoverTooltip },
            // A long edge's own tooltip (jj-idea-sc8m) depends on which lane is hovered, not just
            // the (row, column) cellKeyAt already tracks - two edges can share a cell.
            extraKeyAt = { graphEdgeHoverAt(it)?.let { hovered -> hovered.lane to hovered.edge } }
        )

        // Handle clicks on the gutter column to toggle expansion
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    // Check if click is on the gutter column
                    val viewColumn = columnAtPoint(e.point)
                    if (viewColumn >= 0) {
                        val modelColumn = convertColumnIndexToModel(viewColumn)
                        if (modelColumn == COLUMN_ROOT_GUTTER) {
                            toggleRootGutter()
                            e.consume()
                        }
                    }
                }
            }
        )

        // Add column model listener to persist column widths
        columnModel.addColumnModelListener(
            object : TableColumnModelListener {
                override fun columnMarginChanged(e: ChangeEvent) {
                    // Only persist user-initiated resizes — tableHeader.resizingColumn is null
                    // for programmatic changes (installRenderers, loadColumnWidths, etc.).
                    // Saving during init would clobber user-saved widths with defaults before
                    // they can be restored. Same idiom as VcsLogGraphTable.MyTableColumnModel.
                    val resizing = tableHeader.resizingColumn ?: return
                    // The user's dragged size becomes the new desired width (preferredWidth),
                    // distinct from the possibly-squeezed displayed width (see applyColumnWidthPolicy).
                    resizing.preferredWidth = resizing.width
                    saveColumnWidths()
                    // Rebalance the flex description column against the newly-desired fixed width.
                    val resizedFixedColumn =
                        resizing.modelIndex != JujutsuLogTableModel.COLUMN_GRAPH_AND_DESCRIPTION
                    if (columnManager.fitColumnsToWidth && resizedFixedColumn) {
                        applyColumnWidthPolicy()
                    }
                }

                override fun columnAdded(e: TableColumnModelEvent) {}

                override fun columnRemoved(e: TableColumnModelEvent) {}

                override fun columnMoved(e: TableColumnModelEvent) {}

                override fun columnSelectionChanged(e: ListSelectionEvent) {}
            }
        )

        // Handle left-click on author/committer names (open the OS mail client), or the "+N more"
        // overflow chip (jj-idea-w61m) to show the hidden refs in a popup. Bookmark/tag chips have
        // no left-click action (jj-idea-wkcz) - only the right-click menu built by clickActionGroup
        // (jj-idea-iesq) reaches them, mirroring each other element's default action.
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
                    // Long-edge navigation (jj-idea-sc8m) takes priority over the graph gutter's
                    // own dead space - clickTargetAt never resolves anything there anyway (see its
                    // doc), so this can't shadow an existing click target.
                    graphEdgeHoverAt(e.point)?.takeIf { it.navigable }?.let { hovered ->
                        requestSelection(hovered.targetKey)
                        e.consume()
                        return
                    }
                    when (val target = clickTargetAt(e.point) ?: return) {
                        is MoreRefsClick -> showMoreRefsPopup(e.component, e.x, e.y, target)
                        else -> target.performDefaultAction(project)
                    }
                    e.consume()
                }
            }
        )

        // Route double-click through whichever action is bound to Enter (default: Show Diff,
        // jj-idea-th9h). Mirrors IntelliJ's own EditorTabPreview pattern: Enter and double-click
        // invoke the same action rather than a bespoke double-click setting, so rebinding Enter
        // in Keymap settings changes double-click behaviour too. Ref chips, the root gutter, and a
        // long graph edge (jj-idea-sc8m, which already navigates on the first click above) keep
        // their existing single-click behaviour instead of triggering the Enter action.
        object : DoubleClickListener() {
            override fun onDoubleClick(e: MouseEvent): Boolean {
                if (clickTargetAt(e.point) != null) return false
                if (graphEdgeHoverAt(e.point)?.navigable == true) return false
                val viewColumn = columnAtPoint(e.point)
                if (viewColumn >= 0 &&
                    convertColumnIndexToModel(viewColumn) == COLUMN_ROOT_GUTTER
                ) {
                    return false
                }
                val row = rowAtPoint(e.point)
                if (row < 0) return false
                if (!isRowSelected(row)) setRowSelectionInterval(row, row)
                return invokeEnterBoundAction(this@JujutsuLogTable)
            }
        }.installOn(this)

        // Add context menu support (checks ref chips before falling through to row menu)
        addMouseListener(
            object : PopupHandler() {
                override fun invokePopup(comp: Component, x: Int, y: Int) {
                    val syntheticEvent = MouseEvent(this@JujutsuLogTable, 0, 0, 0, x, y, 1, false)
                    when (val target = clickTargetAt(syntheticEvent.point)) {
                        null -> showContextMenu(comp, x, y)
                        is MoreRefsClick -> showMoreRefsPopup(comp, x, y, target)
                        else -> JujutsuLogContextMenuActions.showClickMenu(project, target, comp, Point(x, y))
                    }
                }
            }
        )

        // Add component resize listener for dynamic column width adjustment. Backup for
        // viewportResizeListener below - the table itself only resizes when its own preferred
        // width changes (e.g. gutter toggle), since AUTO_RESIZE_OFF means the table doesn't
        // track the viewport's width.
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent?) {
                    applyColumnWidthPolicy()
                }
            }
        )

        // Preserve the current selection across filter changes when the selected entry stays
        // visible (jj-idea-yje9). rebuild() (fireTableDataChanged()) leaves the JTable selection
        // tracking a raw row index rather than the entry that was there before, so without this a
        // filter tweak (author/date/reference/text/root/paths) can silently point the selection at
        // the wrong row - or, if the old index is no longer valid, drop it - even though the
        // originally-selected commit is still visible in the filtered list.
        //
        // Any selection churn this causes (clear, then reselect-by-identity) is absorbed by
        // CommitTablePanel's deferred, dedup'd selection listener rather than being fought here -
        // see the comment on the listener in CommitTablePanel.kt.
        logModel.withSelectionPreserved = { rebuild ->
            val snapshot = captureSelection()
            rebuild()
            if (snapshot != null && !restoreSelection(snapshot, scrollIntoView = true)) {
                clearSelection()
            }
        }

        // jj-idea-6jvh: drag-and-drop gesture support (payload/target model, y-aware zone
        // hit-test, guards). The table is its own disposable parent for the DnD registration.
        installDragAndDrop(this)
    }

    // Selection as of the most recent MOUSE_PRESSED, held only while the button stays down -
    // null whenever the mouse is up. Used by processMouseMotionEvent below to undo
    // BasicTableUI's own drag-to-select behavior (jj-idea-6jvh follow-up: manual testing of the
    // DnD gesture found dragging over a row sometimes selected it).
    private var preDragSelection: List<Int>? = null

    /**
     * Captures the pre-drag selection on press, for [processMouseMotionEvent] to restore against.
     * `dragEnabled` is never set to `true` on this table - the JDK's own fix for "dragging
     * shouldn't fight a JTable's selection" (`BasicTableUI.Handler` special-cases
     * `getDragEnabled()`) - because `JTable.setDragEnabled(true)` throws `HeadlessException` in
     * this project's platform test environment (`GraphicsEnvironment.isHeadless()` is true
     * there), which would break every platform test that constructs a [JujutsuLogTable]. This
     * restore-after-the-fact approach reaches the same end result without needing that flag.
     */
    override fun processMouseEvent(e: MouseEvent) {
        super.processMouseEvent(e)
        when (e.id) {
            MouseEvent.MOUSE_PRESSED -> preDragSelection = selectedRows.toList()
            MouseEvent.MOUSE_RELEASED -> preDragSelection = null
        }
    }

    /**
     * Undoes `BasicTableUI.Handler.mouseDragged`'s own fallback behavior for a plain
     * (`dragEnabled = false`) table: on every `MOUSE_DRAGGED` it unconditionally calls
     * `table.changeSelection(row, column, ..., extend = true)`, selecting whatever row is
     * currently under the pointer. That directly fights this table's drag-and-drop gesture
     * (jj-idea-6jvh) - the row under a dragged commit would flicker into the selection - so once
     * a drag has actually started (see [preDragSelection]), every drag tick restores the
     * selection to what it was when the press began, via [restoreSelectionIfChanged].
     */
    override fun processMouseMotionEvent(e: MouseEvent) {
        super.processMouseMotionEvent(e)
        if (e.id == MouseEvent.MOUSE_DRAGGED) {
            preDragSelection?.let { restoreSelectionIfChanged(this, it) }
        }
    }

    /**
     * Listens for the enclosing [JViewport] resizing (e.g. the tool window narrowing, or the
     * details pane docking beside the table). With `autoResizeMode = AUTO_RESIZE_OFF` the table
     * itself never shrinks below the sum of its column widths, so `componentResized` on the table
     * never fires for this - only the viewport observes the actual available width.
     */
    private val viewportResizeListener = object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent?) {
            applyColumnWidthPolicy()
        }
    }

    override fun addNotify() {
        super.addNotify()
        (parent as? JViewport)?.addComponentListener(viewportResizeListener)
        applyColumnWidthPolicy()
    }

    override fun removeNotify() {
        (parent as? JViewport)?.removeComponentListener(viewportResizeListener)
        super.removeNotify()
    }

    /**
     * Return the [LogClickTarget] under [point] (table-relative — a bookmark/tag chip, a "+N more"
     * overflow chip — jj-idea-w61m, or an author/committer name — jj-idea-iesq), or null if the
     * point is not over a clickable element. Handles the Decorations column (SCC-based), the
     * graph+description column (fragment canvas), and the Author/Committer columns (name-width
     * hit-test).
     *
     * `internal` (not `private`) so `ui/log/JujutsuLogTableDnD.kt` (jj-idea-ibth, -vdwh) can reuse
     * this as the chip hit-test for drag payloads/targets, rather than rebuilding it.
     */
    internal fun clickTargetAt(point: Point): LogClickTarget? {
        val row = rowAtPoint(point).takeIf { it >= 0 } ?: return null
        val col = columnAtPoint(point).takeIf { it >= 0 } ?: return null
        val modelRow = convertRowIndexToModel(row)
        val entry = logModel.getEntry(modelRow) ?: return null
        val cellRect = getCellRect(row, col, false)
        val localX = point.x - cellRect.x
        val modelCol = convertColumnIndexToModel(col)
        if (modelCol == JujutsuLogTableModel.COLUMN_AUTHOR || modelCol == JujutsuLogTableModel.COLUMN_COMMITTER) {
            val frc = getFontMetrics(font).fontRenderContext
            return findPersonClickTarget(entry, modelCol, localX, font, frc)
        }
        if (modelCol != JujutsuLogTableModel.COLUMN_GRAPH_AND_DESCRIPTION) return null
        val frc = getFontMetrics(font).fontRenderContext
        val linkifier = IssueLinkifier(IssueNavigationConfiguration.getInstance(project))
        val textStart = graphTextStartX(modelRow, logModel, graphNodes, edgeIndex())
        val laidOut = LaidOutCell.forRow(
            entry,
            cellRect.width,
            textStart,
            columnManager,
            linkifier,
            JBColor.BLACK,
            font,
            frc,
            budget = rowBudget(frc)
        )
        val uri = laidOut.linkTargetAt(localX) ?: return null
        if (uri.toString().contains("&kind=overflow&")) {
            return MoreRefsClick(entry, laidOut.hidden)
        }
        return LogClickTarget.resolve(uri, project, listOf(entry))
    }

    // Delegates to the installed renderer's own cache (built once per graph update, invalidated in
    // updateGraph) so graphEdgeHoverAt/clickTargetAt are O(1) per mouse move rather than rebuilding
    // the whole row/lane pass on every event (jj-idea-sc8m's scale requirement) - and so there is
    // only ever one such index alive per graph, not a second copy independently cached here
    // (jj-idea-a0wp: this field used to build its own, right alongside the renderer's).
    private fun rowBudget(frc: FontRenderContext): LogRowBudget = when {
        !alignLogColumns() -> LogRowBudget.NONE
        else -> graphRenderer?.rowBudget(logModel, font, frc)
            ?: LogRowBudget.of(logModel.getFilteredEntries(), font, frc)
    }

    private fun edgeIndex(): GraphEdgeIndex =
        graphRenderer?.edgeIndex(logModel) ?: GraphEdgeIndex.build(logModel.getFilteredEntries(), graphNodes)

    /**
     * The long graph edge (jj-idea-sc8m) under [point] (table-relative), or null when the point
     * isn't in the graph gutter, isn't over any edge, or the edge there isn't "long" (both ends
     * already on screen). Deliberately separate from [clickTargetAt]: that function is reused by
     * [in.kkkev.jjidea.ui.log.JujutsuLogTableDnD] and by the double-click/popup handlers below, all
     * of which key off "non-null means suppress default behaviour" - folding the graph gutter into
     * it would change those semantics for space that was previously always null.
     */
    internal fun graphEdgeHoverAt(point: Point): HoveredEdge? {
        val row = rowAtPoint(point).takeIf { it >= 0 } ?: return null
        val col = columnAtPoint(point).takeIf { it >= 0 } ?: return null
        val modelRow = convertRowIndexToModel(row)
        if (convertColumnIndexToModel(col) != JujutsuLogTableModel.COLUMN_GRAPH_AND_DESCRIPTION) return null
        val cellRect = getCellRect(row, col, false)
        val localX = point.x - cellRect.x
        val index = edgeIndex()
        val textStart = graphTextStartX(modelRow, logModel, graphNodes, index)
        if (localX >= textStart) return null

        val startX = JujutsuGraphAndDescriptionRenderer.HORIZONTAL_PADDING.get()
        val laneWidth = JujutsuGraphAndDescriptionRenderer.LANE_WIDTH.get()
        val lane = index.laneAt(localX, startX, laneWidth) ?: return null
        return index.hoveredEdgeAt(modelRow, lane, visibleModelRows())
    }

    /** The range of model rows currently visible in the viewport, for [graphEdgeHoverAt]'s
     * long/short classification. Only called with a non-empty table (see [graphEdgeHoverAt]). */
    private fun visibleModelRows(): IntRange {
        val rect = visibleRect
        val topView = rowAtPoint(Point(rect.x, rect.y)).takeIf { it >= 0 } ?: 0
        val bottomView = rowAtPoint(Point(rect.x, rect.y + rect.height - 1)).takeIf { it >= 0 } ?: (rowCount - 1)
        return convertRowIndexToModel(topView)..convertRowIndexToModel(bottomView)
    }

    /**
     * Re-evaluate every hover cue at [point] and update cursor/repaint state accordingly - the
     * body of `mouseMoved`, pulled out so a viewport scroll (no new mouse event of its own) can
     * re-run it at [lastMousePoint] too (jj-idea-sc8m: a long edge's span/direction depends on the
     * viewport, so scrolling without moving the mouse would otherwise leave it stale).
     */
    private fun refreshHoverState(point: Point) {
        val newRow = rowAtPoint(point)
        if (newRow != hoveredRow) {
            val oldRow = hoveredRow
            hoveredRow = newRow
            if (oldRow >= 0) repaintRow(oldRow)
            if (newRow >= 0) repaintRow(newRow)
        }
        // Show hand cursor over a clickable element (author/committer name, or the "+N more"
        // overflow chip), and underline it (only it - jj-idea-iesq) while the pointer is over it.
        // Computed once and reused for both, rather than calling clickTargetAt twice per move.
        //
        // Bookmark/tag chips deliberately do NOT get a hover cue (jj-idea-wkcz): clickTargetAt
        // still resolves them (right-click still works, via clickActionGroup), but they have no
        // left-click action, so hinting "clickable" here would be misleading - and it'd clash
        // visually once a chip can itself contain a linkified issue reference (jj-idea-vrmv),
        // where only that inner fragment should look interactive.
        val newCol = columnAtPoint(point)
        val target = clickTargetAt(point)
        val showsHoverCue = target?.hasHoverCue == true

        // Long-edge hover (jj-idea-sc8m): only reachable in the graph gutter, where clickTargetAt
        // above always returns null (it only resolves text/chip fragments), so the two hover cues
        // never compete for the cursor.
        val newHoveredEdge = graphEdgeHoverAt(point)
        if (newHoveredEdge != hoveredEdge) {
            val oldEdge = hoveredEdge
            hoveredEdge = newHoveredEdge
            oldEdge?.let { repaintRows(it.span) }
            newHoveredEdge?.let { repaintRows(it.span) }
        }

        // A navigable edge gets a directional resize-style cursor (↑/↓, jj-idea-sc8m) instead of
        // the generic hand cursor other clickable elements use - AWT's N/S_RESIZE_CURSOR glyphs
        // already look like up/down arrows on every platform, for free. Direction itself comes
        // from GraphEdgeIndex.hoveredEdgeAt, not from where within the row the pointer sits - see
        // its doc for why.
        //
        // jj-idea-rozx: the invisible header (init) is also a mouseMoved listener on this table,
        // registered first, and already set the resize cursor if we're on a column border - don't
        // stomp it. `Cursor.getPredefinedCursor` caches one instance per type, so `===` detects it.
        if (cursor !== Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)) {
            cursor = when {
                newHoveredEdge?.navigable == true && newHoveredEdge.direction == EdgeDirection.UP ->
                    Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)

                newHoveredEdge?.navigable == true ->
                    Cursor.getPredefinedCursor(Cursor.S_RESIZE_CURSOR)

                showsHoverCue -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else -> Cursor.getDefaultCursor()
            }
        }
        val newHoveredLinkRow = if (showsHoverCue) newRow else -1
        val newHoveredLinkCol = if (showsHoverCue) newCol else -1
        if (newHoveredLinkRow != hoveredLinkRow || newHoveredLinkCol != hoveredLinkCol) {
            val oldLinkRow = hoveredLinkRow
            hoveredLinkRow = newHoveredLinkRow
            hoveredLinkCol = newHoveredLinkCol
            if (oldLinkRow >= 0) repaintRow(oldLinkRow)
            if (newHoveredLinkRow >= 0) repaintRow(newHoveredLinkRow)
        }
    }

    /**
     * Show a popup listing the refs collapsed behind a "+N more" chip; each opens its usual ref
     * action menu, labelled with the same coloured bookmark/tag glyph its own chip would show
     * (jj-idea-lm3o).
     *
     * `addAll` takes the `.toList()` of [clickActionGroup]'s children rather than the raw
     * `AnAction[]` - passing the array directly resolves to a Kotlin/Java vararg overload that
     * silently adds nothing. `isDisableGroupIfEmpty = false` is defensive: these submenus are never
     * legitimately empty.
     */
    private fun showMoreRefsPopup(component: Component, x: Int, y: Int, target: MoreRefsClick) {
        val group = BackgroundActionGroup().apply {
            target.hidden.forEach { hiddenTarget ->
                add(
                    DefaultActionGroup(hiddenTarget.displayName, null, hiddenTarget.displayIcon?.get())
                        .apply {
                            isPopup = true
                            templatePresentation.isDisableGroupIfEmpty = false
                            addAll(clickActionGroup(project, hiddenTarget).childActionsOrStubs.toList())
                        }
                )
            }
        }
        JBPopupFactory.getInstance()
            .createActionGroupPopup(
                null,
                group,
                DataManager.getInstance().getDataContext(component),
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                true,
                null,
                -1,
                null,
                null
            )
            .show(RelativePoint(component, Point(x, y)))
    }

    /**
     * Show context menu at the given location.
     * Called when user right-clicks on the table.
     */
    private fun showContextMenu(component: Component, x: Int, y: Int) {
        val actionGroup = JujutsuLogContextMenuActions.createActionGroup(project, selectedEntries)
        val popupMenu = ActionManager.getInstance()
            .createActionPopupMenu(ActionPlaces.getPopupPlace("Jujutsu.LogTable"), actionGroup)
        popupMenu.setTargetComponent(this)
        popupMenu.component.show(component, x, y)
    }

    /**
     * Get the table model cast to our custom type.
     */
    val logModel: JujutsuLogTableModel
        get() = model as JujutsuLogTableModel

    /**
     * Get the currently selected log entry, if there is exactly one.
     * Handles row sorting by converting view index to model index.
     */
    val selectedEntry get() = selectedRows.singleOrNull()?.let(::convertRowIndexToModel)?.let(logModel::getEntry)

    /**
     * Get the currently selected log entries.
     * Handles row sorting by converting view index to model index.
     */
    val selectedEntries get() = selectedRows.map(::convertRowIndexToModel).mapNotNull(logModel::getEntry)

    /**
     * The DAG neighbours (single child, single parent) of the single selected entry - backs
     * [JujutsuDataKeys.LOG_NEIGHBOURS] (jj-idea-owje, GitHub #93). `null` when the selection
     * isn't exactly one entry. Purely graph-based - no row/view-index arithmetic needed, unlike
     * [selectedEntry] - since a multi-root log's display order doesn't reflect DAG adjacency
     * (rows from unrelated repos interleave by timestamp).
     */
    private val selectedNeighbours: JujutsuDataKeys.LogNeighbours?
        get() = selectedEntry?.let { e ->
            JujutsuDataKeys.LogNeighbours(
                singleChild = logModel.singleChildOf(e.key),
                singleParent = e.parentKeys.singleOrNull()?.let { logModel.entryFor(it) }
            )
        }

    fun setEntries(entries: List<LogEntry>, filterMatches: Set<ChangeKey>? = null) {
        refreshPending = false
        // Capture current selection for re-selection after model update,
        // but only if no explicit selection was requested (e.g., via changeSelection after edit/abandon).
        // A selection captured here is merely carried through the refresh: never scroll to it,
        // even though pendingSelectionIsExplicit lingers from an earlier requestSelection() (it
        // would otherwise yank the viewport back on every later page load).
        val carried = pendingSelection == null
        // A multi-row selection is carried as a whole (GitHub #145): pendingSelection holds only one
        // key, so it can't. It is restored below, silently dropping rows that no longer exist.
        val carriedMulti = if (carried) captureSelection()?.takeIf { it.keys.size > 1 } else null
        if (carried && carriedMulti == null) {
            selectedEntry?.let {
                pendingSelection = it.key
            }
        }
        val anchor = captureViewportAnchor()
        logModel.setEntries(entries, filterMatches)
        restoreViewportAnchor(anchor)
        if (carriedMulti != null) restoreSelection(carriedMulti, scrollIntoView = false)
        pendingSelection?.let {
            if (selectEntry(it.repo, it.revision, scrollIntoView = pendingSelectionIsExplicit && !carried)) {
                pendingSelection = null
                expansionPending = false
                // pendingSelectionIsExplicit stays true: if a concurrent loadCommits later
                // overwrites this expansion result, the next setEntries() will re-fire from cache.
            } else if (pendingSelectionIsExplicit && !carried && logModel.isLoaded(it)) {
                // Loaded (e.g. by the expansion just requested) but filtered out: expanding
                // again can't help.
                log.info("setEntries: $it is loaded but hidden by a filter")
                clearNavigation()
                onSelectionHiddenByFilter?.invoke(it)
            } else if (pendingSelectionIsExplicit && !expansionPending) {
                expansionPending = true
                onSelectionExpansionNeeded?.invoke(it)
            }
        }
    }

    /** The selected rows by identity, plus which one is the lead and which the anchor (for Shift-extend). */
    private class SelectionSnapshot(val keys: List<ChangeKey>, val lead: ChangeKey?, val anchor: ChangeKey?)

    /**
     * Captures the whole selection by entry identity, so it can be put back after the model is
     * rebuilt (a refresh page landing, a filter change) - a raw row index would point at the wrong
     * commit once rows shift. `null` when nothing is selected. O(selected rows).
     */
    private fun captureSelection(): SelectionSnapshot? {
        fun keyAt(row: Int) = if (row in 0 until rowCount) logModel.getEntry(convertRowIndexToModel(row))?.key else null

        return selectedRows.takeIf { it.isNotEmpty() }
            ?.toList()
            ?.mapNotNull(::keyAt)
            ?.takeIf { it.isNotEmpty() }
            ?.let { keys ->
                SelectionSnapshot(
                    keys,
                    keyAt(selectionModel.leadSelectionIndex),
                    keyAt(selectionModel.anchorSelectionIndex)
                )
            }
    }

    /**
     * Reselects every entry in [snapshot] that still exists, in one batched selection change so
     * listeners see a single update, and restores the anchor/lead. Rows that are gone (abandoned,
     * filtered out) are dropped silently. Returns false if none survived. A single surviving row
     * goes through [selectEntry], keeping its scroll behaviour. O(selected) map lookups.
     */
    private fun restoreSelection(snapshot: SelectionSnapshot, scrollIntoView: Boolean): Boolean {
        val survivors = snapshot.keys.filter { logModel.rowOf(it) != null }
        if (survivors.isEmpty()) return false
        if (survivors.size == 1) {
            val key = survivors.single()
            return selectEntry(key.repo, key.revision, scrollIntoView)
        }
        selectionModel.valueIsAdjusting = true
        try {
            clearSelection()
            // The lead is added last so addSelectionInterval leaves it as both lead and anchor;
            // the real anchor is then put back without touching the selected set.
            val ordered =
                survivors.filter { it != snapshot.lead } + listOfNotNull(snapshot.lead?.takeIf { it in survivors })
            for (key in ordered) logModel.rowOf(key)?.let { addRowSelectionInterval(it, it) }
            snapshot.anchor?.let { key -> logModel.rowOf(key) }?.let { selectionModel.anchorSelectionIndex = it }
        } finally {
            selectionModel.valueIsAdjusting = false
        }
        return true
    }

    /**
     * Keep horizontal scroll position stable when the selection changes via mouse click or
     * keyboard navigation. The base [javax.swing.JTable.changeSelection] scrolls the clicked/
     * navigated cell fully into view, which snaps the viewport back to the left edge for the wide
     * graph+description column (view column 0, x≈0). Re-assert the prior horizontal offset while
     * keeping the vertical scroll `super` already performed.
     */
    override fun changeSelection(rowIndex: Int, columnIndex: Int, toggle: Boolean, extend: Boolean) {
        val restoreX = visibleRect.x
        super.changeSelection(rowIndex, columnIndex, toggle, extend)
        val v = visibleRect
        if (v.x != restoreX) scrollRectToVisible(Rectangle(restoreX, v.y, v.width, v.height))
    }

    /**
     * Captures the anchor row's identity and scroll offset before a [setEntries] model swap - the
     * visible selection if any, else the top-visible row - so [restoreViewportAnchor] can keep it
     * in the same pixel position afterward even if a `refresh()` page-1 splice shifted its row
     * index (jj-idea-wrza). `null` when there's no such row or the viewport is already pinned to
     * the top - see [ViewportAnchors.capture].
     */
    private fun captureViewportAnchor(): ViewportAnchor? {
        val visible = visibleRect
        // Prefer the selected row when it is on screen (jj-idea-8qso): a stub click scrolls its
        // target into view, then the rows between the old window and the target load in above it -
        // anchoring on the top row would let them push the target off-screen.
        val selected = selectionModel.leadSelectionIndex.takeIf { it in 0 until rowCount }
            ?.takeIf { getCellRect(it, 0, true).intersects(visible) }
        val row = selected ?: rowAtPoint(Point(0, visible.y)).takeIf { it >= 0 } ?: return null
        val key = logModel.getEntry(row)?.key
        return ViewportAnchors.capture(key, visible.y, getCellRect(row, 0, true).y)
    }

    /** Restores [anchor] after a [setEntries] model swap - a no-op if the anchor row is gone
     * (abandoned/filtered out) or the restored position matches what's already visible. */
    private fun restoreViewportAnchor(anchor: ViewportAnchor?) {
        if (anchor == null) return
        val row = logModel.rowOf(anchor.key) ?: return
        val newY = ViewportAnchors.restoredY(anchor, getCellRect(row, 0, true).y)
        val v = visibleRect
        if (newY != v.y) {
            validateGrownLayout()
            scrollRectToVisible(Rectangle(v.x, newY, v.width, v.height))
        }
    }

    /**
     * A model change only *queues* the table's resize (revalidate), so a scroll issued straight
     * after [setEntries] grows the table is clamped to the old, shorter height - a target row
     * appended below never gets scrolled to (jj-idea-8qso). Applies the queued layout first.
     */
    private fun validateGrownLayout() {
        RepaintManager.currentManager(this).validateInvalidComponents()
    }

    /**
     * Select an entry in the table by repo and revision, optionally scrolling it into view.
     * Matches by repo to ensure correct selection in multi-root.
     *
     * @param repo The repository containing the entry
     * @param revision The revision to select ([ChangeId] or [WorkingCopy])
     * @param scrollIntoView Whether to scroll the row into view once selected. Defaults to `true`
     * for explicit navigation ([requestSelection]). [setEntries] passes `false` when merely
     * carrying an unchanged selection through a data refresh (e.g. jj-idea-2c8k's `loadMore()`),
     * so that a selection the user isn't actively navigating to doesn't yank the viewport back to
     * it - found via manual testing where scrolling to trigger a new page jumped the viewport back
     * up to the still-selected `@` every time.
     */
    private fun selectEntry(repo: JujutsuRepository, revision: Revision, scrollIntoView: Boolean = true): Boolean {
        val rowIndex = when (revision) {
            is ChangeId -> logModel.rowOf(ChangeKey(repo, revision))

            WorkingCopy -> (0 until logModel.rowCount).firstOrNull { row ->
                val entry = logModel.getEntry(row)
                entry?.repo == repo && entry.isWorkingCopy
            }

            else -> {
                log.warn("Unsupported revision type for selection: $revision")
                null
            }
        } ?: return false

        setRowSelectionInterval(rowIndex, rowIndex)
        if (scrollIntoView) {
            validateGrownLayout()
            scrollRectToVisible(rowRectPreservingHorizontalScroll(getCellRect(rowIndex, 0, true), visibleRect))
        }
        log.info("Selected entry at row $rowIndex ($repo:$revision)")
        return true
    }

    /**
     * Update graph nodes and refresh graph+description column.
     * Called after data is loaded.
     */
    private fun repaintRow(row: Int) {
        val rect = getCellRect(row, 0, true)
        rect.width = width
        repaint(rect)
    }

    /** Repaint every row in [rows] (model indices) - used for a hovered long edge's whole visible
     * span (jj-idea-sc8m), bounded by the viewport since [rows] is already clamped to it. */
    private fun repaintRows(rows: IntRange) {
        for (row in rows) repaintRow(row)
    }

    /** Called after every [updateGraph] - the stub chase re-checks the viewport against the new stubs. */
    var onGraphUpdated: () -> Unit = {}

    fun updateGraph(nodes: Map<ChangeKey, GraphNode>) {
        graphNodes = nodes
        hoveredEdge = null
        // Refresh combined graph+description column rendering with column manager. The renderer
        // builds its own GraphEdgeIndex lazily and caches it for its lifetime (jj-idea-sc8m) -
        // keeping a reference here lets edgeIndex() above share that one cache (jj-idea-a0wp)
        // instead of this table separately rebuilding a second copy.
        graphRenderer = JujutsuGraphAndDescriptionRenderer(
            graphNodes,
            columnManager,
            IssueLinkifier(IssueNavigationConfiguration.getInstance(project))
        )
        setGraphRenderer(graphRenderer!!)
        repaint()
        onGraphUpdated()
    }

    /**
     * When set, column widths are read from / written to this map instead of global settings.
     * Set by [in.kkkev.jjidea.ui.log.UnifiedJujutsuLogPanel] to point at the per-window config map.
     */
    var columnWidthsStorage: MutableMap<String, Int>? = null

    /**
     * Called after a per-window column-width save so the panel can persist the whole config.
     * Only invoked when [columnWidthsStorage] is set.
     */
    var onColumnWidthsSaved: (() -> Unit)? = null

    /**
     * Save current column widths.
     *
     * Saves [javax.swing.table.TableColumn.getPreferredWidth], the user's *desired* size, not
     * [javax.swing.table.TableColumn.getWidth] which may be transiently squeezed by [applyColumnWidthPolicy] on a
     * narrow window - so a saved width always reflects what the user actually chose (jj-idea-lzq7).
     *
     * If [columnWidthsStorage] is set, writes there and calls [onColumnWidthsSaved].
     * Otherwise, falls back to the global `JujutsuSettings.state.columnWidths`.
     */
    private fun saveColumnWidths() {
        val storage = columnWidthsStorage
        if (storage != null) {
            for (i in 0 until columnModel.columnCount) {
                val column = columnModel.getColumn(i)
                columnKey(column.modelIndex)?.let { key -> storage[key] = column.preferredWidth }
            }
            onColumnWidthsSaved?.invoke()
        } else {
            val settings = JujutsuSettings.getInstance(project)
            val widths = settings.state.columnWidths.toMutableMap()
            for (i in 0 until columnModel.columnCount) {
                val column = columnModel.getColumn(i)
                columnKey(column.modelIndex)?.let { key -> widths[key] = column.preferredWidth }
            }
            settings.state.columnWidths = widths
        }
    }

    /**
     * Load saved column widths and apply them to the current columns.
     *
     * Reads from [columnWidthsStorage] when set, otherwise from `JujutsuSettings.state.columnWidths`.
     * Should be called after columns are set up.
     */
    fun loadColumnWidths() {
        val savedWidths = columnWidthsStorage ?: JujutsuSettings.getInstance(project).state.columnWidths
        if (savedWidths.isNotEmpty()) {
            for (i in 0 until columnModel.columnCount) {
                val column = columnModel.getColumn(i)
                val key = columnKey(column.modelIndex) ?: continue
                val savedWidth = savedWidths[key]
                if (savedWidth != null && savedWidth > 0) {
                    column.preferredWidth = savedWidth
                    column.width = savedWidth
                }
            }
        }
        // Re-fit against the restored desired widths in case this runs before the first
        // viewport resize event (e.g. tab restore, column-visibility change).
        applyColumnWidthPolicy()
    }

    // Reentrancy guard: applying computed widths mutates the column model, which can re-fire
    // the resize listeners that call back into this method.
    private var adjustingColumnWidths = false

    /**
     * Apply the current column-width policy: fit columns to the viewport (shrinking the
     * description, then the fixed columns) when [JujutsuColumnManager.fitColumnsToWidth] is on,
     * or restore each column to its desired ([javax.swing.table.TableColumn.getPreferredWidth]) size when off.
     * Runs on viewport/table resize, column-visibility changes, and width restore.
     */
    fun applyColumnWidthPolicy() {
        if (adjustingColumnWidths || columnModel.columnCount == 0) return
        adjustingColumnWidths = true
        try {
            if (columnManager.fitColumnsToWidth) fitColumnsToViewport() else restoreDesiredColumnWidths()
        } finally {
            adjustingColumnWidths = false
        }
    }

    /** OFF mode: show every column at its desired width (today's manual-scroll behavior). */
    private fun restoreDesiredColumnWidths() {
        for (i in 0 until columnModel.columnCount) {
            val column = columnModel.getColumn(i)
            column.width = column.preferredWidth
        }
        resizeAndRepaint()
    }

    /**
     * ON mode: the graph+description column fills the leftover viewport width (shrinking the
     * fixed columns toward their minimums first, per [fitColumnWidths]) instead of the table
     * overflowing into a horizontal scrollbar. With `autoResizeMode = AUTO_RESIZE_OFF` the table
     * always sizes itself to the sum of its column widths, never to the viewport, so the viewport
     * (not `width`) is the source of truth for available space.
     */
    private fun fitColumnsToViewport() {
        val viewportWidth = (parent as? JViewport)?.width ?: width
        if (viewportWidth <= 0) return

        val columns = (0 until columnModel.columnCount).map { columnModel.getColumn(it) }
        val descColumn = columns.firstOrNull { it.modelIndex == JujutsuLogTableModel.COLUMN_GRAPH_AND_DESCRIPTION }
            ?: return
        // Root gutter and the trailing spacer are both fixed-width - not columns this layout shrinks.
        val pinnedWidth = columns
            .filter {
                it.modelIndex == COLUMN_ROOT_GUTTER || it.modelIndex == COLUMN_TRAILING_SPACER
            }
            .sumOf { it.width }
        val fixedColumns = columns.filter {
            it != descColumn && it.modelIndex != COLUMN_ROOT_GUTTER && it.modelIndex != COLUMN_TRAILING_SPACER
        }

        val layout = fitColumnWidths(
            available = viewportWidth - pinnedWidth,
            descMin = descColumn.minWidth,
            fixed = fixedColumns.map { FixedColumn(desired = it.preferredWidth, min = it.minWidth) }
        )
        // Also update preferredWidth so a subsequent save (or a switch to manual mode) captures
        // the fitted size rather than a stale default.
        descColumn.preferredWidth = layout.desc
        descColumn.width = layout.desc
        fixedColumns.zip(layout.fixed).forEach { (column, w) -> column.width = w }
        resizeAndRepaint()
    }

    override fun uiDataSnapshot(sink: DataSink) {
        selectedEntry?.let { sink[JujutsuDataKeys.LOG_ENTRY] = it }
        selectedEntries.takeIf { it.isNotEmpty() }?.let { sink[JujutsuDataKeys.LOG_ENTRIES] = it }
        selectedNeighbours?.let { sink[JujutsuDataKeys.LOG_NEIGHBOURS] = it }
    }

    override fun dispose() {
    }
}

/**
 * Returns [rowRect] adjusted to keep the current horizontal viewport ([currentVisible]), so
 * scrolling a selected row into view only moves vertically and does not reset the user's
 * horizontal scroll position.
 */
internal fun rowRectPreservingHorizontalScroll(rowRect: Rectangle, currentVisible: Rectangle): Rectangle =
    Rectangle(currentVisible.x, rowRect.y, currentVisible.width, rowRect.height)

/**
 * If [table]'s current selected-row set (view indices) differs from [snapshot], restore it -
 * the testable core of [JujutsuLogTable.processMouseMotionEvent]'s drag-selection-suppression
 * fix. Split out because dispatching a real `MOUSE_DRAGGED` through Swing's own `BasicTableUI`
 * throws `HeadlessException` in this project's platform test environment (it unconditionally
 * calls `BasicGraphicsUtils.isMenuShortcutKeyDown`, which needs a non-headless `Toolkit`), so this
 * function is exercised directly against a selection model rather than via dispatched events.
 */
internal fun restoreSelectionIfChanged(table: JTable, snapshot: List<Int>) {
    if (table.selectedRows.toList() == snapshot) return
    table.clearSelection()
    for (row in snapshot) table.addRowSelectionInterval(row, row)
}

/** A shrinkable fixed-width column (author/committer/date) as input to [fitColumnWidths]. */
internal data class FixedColumn(val desired: Int, val min: Int)

/** Computed widths from [fitColumnWidths]: the flex graph+description column and each fixed column, in order. */
internal data class ColumnLayout(val desc: Int, val fixed: List<Int>)

/**
 * Distribute [available] px (viewport width minus any pinned columns, e.g. the root gutter)
 * across the flex graph+description column and [fixed] columns (author/committer/date).
 *
 * The description column fills whatever is left over after the fixed columns take their
 * [FixedColumn.desired] width, but never drops below [descMin]. When it would, the fixed columns
 * give back space by shrinking proportionally from their desired width toward their
 * [FixedColumn.min] (each column's share of the shortfall is proportional to its own shrinkable
 * range, so a column with more room to give gives more). Only when every fixed column is already
 * at its minimum and the description is still at its floor does the total exceed [available] -
 * horizontal scroll is the last-resort fallback in that case (jj-idea-lzq7).
 */
internal fun fitColumnWidths(available: Int, descMin: Int, fixed: List<FixedColumn>): ColumnLayout {
    val descFill = available - fixed.sumOf { it.desired }
    if (descFill >= descMin) return ColumnLayout(descFill, fixed.map { it.desired })

    val shortfall = descMin - descFill
    val shrinkable = fixed.sumOf { it.desired - it.min }
    if (shrinkable <= 0) return ColumnLayout(descMin, fixed.map { it.min })

    val reclaim = minOf(shortfall, shrinkable)
    val shrunk = fixed.map { it.desired - reclaim * (it.desired - it.min) / shrinkable }.toMutableList()
    // Each column's floored share can undershoot `reclaim` by a few px, letting the total overshoot
    // `available` (jj-idea-rozx: the last column, date, ran past the viewport). Recover it from the
    // last column with room above its minimum.
    var roundingLoss = reclaim - (fixed.sumOf { it.desired } - shrunk.sum())
    for (i in shrunk.indices.reversed()) {
        if (roundingLoss <= 0) break
        val give = minOf(roundingLoss, shrunk[i] - fixed[i].min)
        shrunk[i] -= give
        roundingLoss -= give
    }
    return ColumnLayout(descMin, shrunk)
}

/**
 * Table model for Jujutsu commit log.
 *
 * Columns:
 * 0. Root Gutter - Colored strip showing repository (only visible with multiple roots)
 * 1. Graph+Description - Combined column (status, change ID, description, decorations controlled by column manager)
 * 2. Author - Author name
 * 3. Committer - Committer name (optional)
 * 4. Date - Commit timestamp
 * 5. Trailing Spacer - blank, tiny, fixed-width - see [COLUMN_TRAILING_SPACER]
 */
class JujutsuLogTableModel : AbstractTableModel() {
    private val entries = mutableListOf<LogEntry>()
    private val filteredEntries = mutableListOf<LogEntry>()

    /**
     * All currently-loaded entries keyed by [LogEntry.key] (unfiltered — a filtered-out entry is
     * still a valid navigation/action target), rebuilt once per [setEntries] alongside [entries]
     * itself. Backs [entryFor], the bookmarks panel's only way to turn a bookmark's [ChangeId]
     * into a real [LogEntry] for change actions (New Change/Edit/Rebase/Duplicate, jj-idea-p35f)
     * without a second `jj log` invocation. O(N) to build, O(1) per lookup.
     */
    private var entriesByKey: Map<ChangeKey, LogEntry> = emptyMap()

    /**
     * Repo-scoped parent -> children index over all currently-loaded entries (unfiltered, same
     * convention as [entriesByKey]), rebuilt once per [setEntries] via [buildChildrenIndex].
     * Backs [singleChildOf], the Move Up target resolution (jj-idea-owje, GitHub #93). O(N) to
     * build, O(1) per lookup.
     */
    private var childrenByKey: Map<ChangeKey, List<LogEntry>> = emptyMap()

    /**
     * View-row index of each currently-filtered entry, rebuilt alongside [filteredEntries] in
     * [rebuildFilteredEntries]. Backs [rowOf], an O(1) replacement for the linear scan
     * [JujutsuLogTable.selectEntry] used to do over [getRowCount]/[getEntry], and the viewport
     * anchor's post-update row lookup (jj-idea-wrza).
     */
    private var filteredRowByKey: Map<ChangeKey, Int> = emptyMap()
    private var filterText: String = ""
    private var useRegex: Boolean = false
    private var matchCase: Boolean = false
    private var matchWholeWords: Boolean = false
    private var revsetMode: Boolean = false // filterText is a jj revset (jj-idea-ehwm.5)
    private var authorFilter: Set<String> = emptySet() // Filter by author email
    private var bookmarkFilter: Set<ChangeKey> =
        emptySet() // Filter by repo-scoped bookmark change keys (includes ancestors)
    private var dateFilterCutoff: Instant? = null // Filter by date (show commits after cutoff)
    private var pathsFilter: Set<String> = emptySet() // Filter by paths
    private var rootFilter = RootFilterSelection() // Filter by repository root (jj-idea-qcks)

    /**
     * The tab's scope revset (the Revset chip, jj-idea-ehwm): a base revset the other filters narrow within.
     * Has no client-side form, so it only takes effect through [filterMatches] when [revsetDriven].
     */
    private var scopeRevset: String = ""

    /** The Reference chip's selection in revset form (jj-idea-ehwm). Client-side it is [bookmarkFilter]. */
    private var referenceFilter: LogFilterReference? = null

    /**
     * When true (the unified log tab), every filter except Root is resolved by jj - see
     * [UnifiedJujutsuLogDataLoader.applyFilter] - and this model only shows the rows jj matched
     * ([filterMatches]). When false (file history) the client-side predicates run as before.
     */
    var revsetDriven = false

    /**
     * The keys jj matched for the filter the loader last applied (jj-idea-ehwm.3); null until a result
     * arrives. Deliberately *not* cleared when the filter changes: the table holds the last result
     * until jj answers the new one, instead of flashing a client-side approximation.
     */
    private var filterMatches: Set<ChangeKey>? = null

    /**
     * Invoked (on the EDT) when a filter that jj resolves changes - everything except Root - in
     * [revsetDriven] mode. `immediate` is false for search text and its toggles, which the owner
     * should debounce, and true for chip changes.
     */
    var onFilterStateChanged: ((immediate: Boolean) -> Unit)? = null

    /**
     * Invoked on the EDT after [applyFilter] rebuilds [filteredEntries], except when called
     * from [setEntries] (which is followed immediately by an explicit graph update by the
     * caller). Used by the panel to rebuild the displayed graph for the visible subset.
     */
    var onFilterApplied: (() -> Unit)? = null

    /** Set to true inside [setEntries] to suppress the [onFilterApplied] callback. */
    private var suppressFilterCallback = false

    /**
     * Installed by the view so filter-driven rebuilds preserve the current selection when the
     * selected entry stays visible (jj-idea-yje9). [applyFilter] calls this around the whole
     * [rebuildFilteredEntries] (not just the final [fireTableDataChanged]) so the callback can read
     * the *pre-filter* selection before [filteredEntries] is mutated - reading it after the swap
     * would pick up whichever entry lands at the old row index in the new filtered list, not the
     * entry that was actually selected. Not used during [setEntries] (see [suppressFilterCallback]),
     * which is followed by the view's own richer selection/expansion-aware preservation.
     */
    var withSelectionPreserved: ((rebuild: () -> Unit) -> Unit)? = null

    companion object {
        const val COLUMN_ROOT_GUTTER = 0
        const val COLUMN_GRAPH_AND_DESCRIPTION = 1
        const val COLUMN_AUTHOR = 2
        const val COLUMN_COMMITTER = 3
        const val COLUMN_DATE = 4

        /**
         * jj-idea-rozx: blank, hairline, fixed-width column after Date. `InvisibleResizableHeader`
         * treats the table's own right edge as a dead zone for resize/reorder, which otherwise makes
         * the last real column un-resizable - this just gives Date a real border to its right.
         * Inert (excluded from `canMoveOrResizeColumn`, like the root gutter), always present, and
         * never persisted ([columnKey] is null for it).
         */
        const val COLUMN_TRAILING_SPACER = 5

        const val NUM_COLUMNS = 6

        const val KEY_ROOT_GUTTER = "rootGutter"
        const val KEY_GRAPH_AND_DESCRIPTION = "graph"
        const val KEY_AUTHOR = "author"
        const val KEY_COMMITTER = "committer"
        const val KEY_DATE = "date"

        fun columnKey(modelIndex: Int) = when (modelIndex) {
            COLUMN_ROOT_GUTTER -> KEY_ROOT_GUTTER
            COLUMN_GRAPH_AND_DESCRIPTION -> KEY_GRAPH_AND_DESCRIPTION
            COLUMN_AUTHOR -> KEY_AUTHOR
            COLUMN_COMMITTER -> KEY_COMMITTER
            COLUMN_DATE -> KEY_DATE
            else -> null // includes COLUMN_TRAILING_SPACER - its width is never persisted
        }
    }

    override fun getRowCount() = filteredEntries.size

    override fun getColumnCount() = NUM_COLUMNS

    // No column headings - the header is invisible (see JujutsuLogTable's init), so never rendered.
    override fun getColumnName(column: Int) = ""

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? {
        if (rowIndex < 0 || rowIndex >= filteredEntries.size) return null
        val entry = filteredEntries[rowIndex]
        return when (columnIndex) {
            COLUMN_ROOT_GUTTER -> entry
            COLUMN_GRAPH_AND_DESCRIPTION -> entry
            COLUMN_AUTHOR -> entry.author
            COLUMN_COMMITTER -> entry.committer ?: entry.author
            COLUMN_DATE -> entry.authorTimestamp ?: entry.committerTimestamp
            else -> null
        }
    }

    /**
     * Get the log entry at the given row.
     */
    fun getEntry(row: Int): LogEntry? = if (row in filteredEntries.indices) filteredEntries[row] else null

    /** Look up a loaded entry by its [ChangeKey], or `null` if it's outside the loaded window. */
    fun entryFor(key: ChangeKey): LogEntry? = entriesByKey[key]

    /** True if [key] is among the loaded entries, whether or not a filter currently hides it. */
    fun isLoaded(key: ChangeKey): Boolean = entriesByKey.containsKey(key)

    /** The entry whose only parent is [key], or `null` if it has none or more than one loaded
     * child - the Move Up target (jj-idea-owje). O(1) after [setEntries]'s O(N) index build. */
    fun singleChildOf(key: ChangeKey): LogEntry? = childrenByKey[key]?.singleOrNull()

    /** View-row index of [key] in the currently filtered list, or `null` if it's filtered out or
     * not loaded. O(1) (map lookup), rebuilt each time [rebuildFilteredEntries] runs. */
    fun rowOf(key: ChangeKey): Int? = filteredRowByKey[key]

    /**
     * Returns a snapshot of the currently-visible (filtered) entries, in their current order.
     * Used by the panel to recompute the graph layout for the visible subset.
     */
    fun getFilteredEntries(): List<LogEntry> = filteredEntries.toList()

    /**
     * Update the table with new log entries.
     * Called on EDT after background loading.
     */
    fun setEntries(newEntries: List<LogEntry>, matches: Set<ChangeKey>? = null) {
        if (revsetDriven) filterMatches = matches
        entries.clear()
        entries.addAll(newEntries)
        entriesByKey = newEntries.associateBy { it.key }
        childrenByKey = buildChildrenIndex(newEntries)
        suppressFilterCallback = true
        try {
            applyFilter()
        } finally {
            suppressFilterCallback = false
        }
    }

    /**
     * Set the filter text and options, then update the filtered entries.
     */
    fun setFilter(
        text: String,
        regex: Boolean = false,
        caseSensitive: Boolean = false,
        wholeWords: Boolean = false,
        revset: Boolean = false
    ) {
        // jj resolves a changed filter, so repeating the current one would only cost a pointless jj call.
        if (revsetDriven &&
            text == filterText &&
            regex == useRegex &&
            caseSensitive == matchCase &&
            wholeWords == matchWholeWords &&
            revset == revsetMode
        ) {
            return
        }
        filterText = text
        useRegex = regex
        matchCase = caseSensitive
        matchWholeWords = wholeWords
        revsetMode = revset
        filterChanged(immediate = false)
    }

    /**
     * Set the author filter (by author email).
     * Empty set means no author filtering.
     */
    fun setAuthorFilter(authors: Set<String>) {
        authorFilter = authors
        filterChanged()
    }

    /**
     * Set the bookmark filter (by repo-scoped change keys that should be included).
     * Empty set means no bookmark filtering.
     * The set should include all ancestors of the selected bookmark.
     * Keyed by [ChangeKey] rather than a bare [ChangeId] so entries from different repos that
     * happen to share an id (e.g. the synthetic root commit id) can't slip through the filter for
     * the wrong repo (jj-idea-1ra9).
     */
    fun setBookmarkFilter(keys: Set<ChangeKey>) {
        bookmarkFilter = keys
        filterChanged()
    }

    /**
     * Set the date filter (commits after the given instant).
     * Null means no date filtering.
     */
    fun setDateFilter(cutoff: Instant?) {
        dateFilterCutoff = cutoff
        filterChanged()
    }

    /**
     * Set the paths filter.
     * Empty set means no path filtering.
     */
    fun setPathsFilter(paths: Set<String>) {
        pathsFilter = paths
        filterChanged()
    }

    /**
     * Set the root filter (by repository). Both empty means no root filtering (show all
     * roots); [included] wins over [excluded] when both are non-empty - see
     * [RootFilterSelection]. Copies both sets so this model doesn't alias the caller's
     * live mutable state (jj-idea-qcks).
     */
    fun setRootFilter(included: Set<JujutsuRepository>, excluded: Set<JujutsuRepository> = emptySet()) {
        rootFilter = RootFilterSelection(included.toSet(), excluded.toSet())
        applyFilter()
    }

    /** Sets the tab's scope revset (the Revset chip, jj-idea-ehwm); blank means no scope. */
    fun setScope(revset: String) {
        if (revset.trim() == scopeRevset) return
        scopeRevset = revset.trim()
        filterChanged()
    }

    /** Sets the Reference chip's selection in revset form (jj-idea-ehwm); null clears it. */
    internal fun setReferenceFilter(reference: LogFilterReference?) {
        if (reference == referenceFilter) return
        referenceFilter = reference
        filterChanged()
    }

    /** Everything jj resolves, as the input to [compileLogFilterRevset]. Root is excluded: it picks repos. */
    internal fun filterState() = LogFilterState(
        scope = scopeRevset,
        reference = referenceFilter,
        authorEmails = authorFilter,
        dateCutoff = dateFilterCutoff,
        paths = pathsFilter,
        searchText = filterText,
        useRegex = useRegex,
        matchCase = matchCase,
        wholeWords = matchWholeWords,
        revsetMode = revsetMode
    )

    /**
     * A jj-resolved filter changed. In [revsetDriven] mode the rows don't change until the loader
     * delivers the new matches, so this only notifies; otherwise it re-filters client-side.
     */
    private fun filterChanged(immediate: Boolean = true) {
        if (revsetDriven) {
            onFilterStateChanged?.invoke(immediate)
        } else {
            applyFilter()
        }
    }

    /**
     * Get all unique roots in the current entries (for filter UI).
     */
    fun getAllRoots(): List<JujutsuRepository> = entries.map { it.repo }.distinct()

    /**
     * Get all unique authors in the current entries (for filter UI).
     */
    fun getAllAuthors(): List<String> = entries.mapNotNull {
        it.author?.email?.takeIf(String::isNotBlank)
    }.distinct().sorted()

    /**
     * Get all unique bookmarks in the current entries (for filter UI).
     */
    fun getAllBookmarks(): List<String> =
        entries.flatMap { it.bookmarks.map { bookmark -> bookmark.name.name } }.distinct().sorted()

    /**
     * Get all entries (unfiltered) for computing ancestors.
     */
    fun getAllEntries(): List<LogEntry> = entries

    /**
     * Apply the current filter to the entries.
     *
     * The actual recompute-and-swap is deferred into [rebuildFilteredEntries] so that
     * [withSelectionPreserved], when installed, gets a chance to read the *pre-filter* selection
     * (via the view's `selectedEntry`, which reads [filteredEntries]) before [filteredEntries] is
     * mutated - see jj-idea-yje9. Capturing the selection after the swap would read whatever entry
     * ended up at the old row index in the *new* filtered list, not the entry that was actually
     * selected.
     */
    private fun applyFilter() {
        val preserve = withSelectionPreserved
        if (suppressFilterCallback || preserve == null) {
            rebuildFilteredEntries()
        } else {
            preserve { rebuildFilteredEntries() }
        }
    }

    /** Recomputes [filteredEntries] from the current filter state and fires the table update. */
    private fun rebuildFilteredEntries() {
        filteredEntries.clear()

        if (revsetDriven) {
            // jj did the filtering (jj-idea-ehwm.3); only the Root filter is still ours. A null
            // filterMatches means nothing has been resolved yet, so show everything.
            val matches = filterMatches.takeIf { filterState().isActive }
            filteredEntries.addAll(
                entries.filter { entry -> rootFilter.shows(entry.repo) && (matches == null || entry.key in matches) }
            )
        } else {
            addClientFilteredEntries()
        }
        filteredRowByKey = buildMap(filteredEntries.size) {
            filteredEntries.forEachIndexed { row, entry -> put(entry.key, row) }
        }

        if (!suppressFilterCallback) onFilterApplied?.invoke()
        fireTableDataChanged()
    }

    /**
     * Clear all entries.
     */
    fun clear() {
        entries.clear()
        filteredEntries.clear()
        filteredRowByKey = emptyMap()
        fireTableDataChanged()
    }

    /** The client-side predicates, used when jj isn't resolving the filters (file history). */
    private fun addClientFilteredEntries() {
        // A revset can't be evaluated client-side, so its text filters nothing here.
        val matcher = LogFilterMatcher.create(filterText, useRegex, matchCase, matchWholeWords)
            .takeUnless { revsetMode }
        filteredEntries.addAll(
            entries.filter { entry ->
                val matchesText = matcher?.matches(entry) ?: true
                val matchesAuthor = if (authorFilter.isNotEmpty()) {
                    entry.author?.email?.let { authorFilter.contains(it) } == true
                } else {
                    true
                }
                val matchesBookmark = if (bookmarkFilter.isNotEmpty()) bookmarkFilter.contains(entry.key) else true
                val matchesDate = dateFilterCutoff?.let { cutoff ->
                    val timestamp = entry.authorTimestamp ?: entry.committerTimestamp
                    timestamp != null && timestamp >= cutoff
                } ?: true
                // TODO: Implement path filtering once file changes are available in LogEntry
                val matchesPaths = pathsFilter.isEmpty()
                matchesText &&
                    matchesAuthor &&
                    matchesBookmark &&
                    matchesDate &&
                    matchesPaths &&
                    rootFilter.shows(entry.repo)
            }
        )
    }
}
