package `in`.kkkev.jjidea.ui.log

import com.intellij.diff.tools.util.DiffDataKeys
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.IssueNavigationConfiguration
import com.intellij.openapi.vcs.VcsException
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.vcs.log.VcsUser
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.JujutsuDataKeys
import `in`.kkkev.jjidea.jj.ChangeService
import `in`.kkkev.jjidea.jj.ClosestBookmarks
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.RepositoryHealth
import `in`.kkkev.jjidea.jj.classifyRepositoryFailure
import `in`.kkkev.jjidea.jj.stateModel
import `in`.kkkev.jjidea.message
import `in`.kkkev.jjidea.ui.common.JujutsuChangesTree
import `in`.kkkev.jjidea.ui.common.JujutsuEditorTabDiffPreview
import `in`.kkkev.jjidea.ui.common.changesTreeToolbar
import `in`.kkkev.jjidea.ui.common.installFilesDragSource
import `in`.kkkev.jjidea.ui.common.sameChangesAndStatuses
import `in`.kkkev.jjidea.ui.components.*
import `in`.kkkev.jjidea.ui.services.JujutsuNotifications
import `in`.kkkev.jjidea.util.runInBackground
import `in`.kkkev.jjidea.util.runLater
import kotlinx.datetime.Instant
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel

/**
 * Renders [user] as `Name <email>` (or "Unknown" if absent), followed by a non-breaking gap and
 * an unbreakable "middle-dot <timestamp>" chip if [timestamp] is present. Shared by the author
 * and committer lines so their spacing/wrap behavior can't drift apart the way it once did
 * (jj-idea-vll4, jj-idea-m2wr).
 */
private fun TextCanvas.appendUserWithTimestamp(user: VcsUser?, timestamp: Instant?) {
    user?.let { appendWithEmail(it) } ?: append("Unknown")
    timestamp?.also {
        // space() (not appendUnbreakable): stays a breakable wrap point on a long line - folding
        // it into the chip would remove the only wrap point between the two chips (jj-idea-myje /
        // bb180a0a7) - and its non-breaking &nbsp; matches the date chip's own leading U+00A0
        // below, so both gaps measure to the same width.
        space()
        appendUnbreakable("\u00b7\u00a0${DateTimeFormatter.formatAbsolute(it)}")
    }
}

/**
 * Panel that displays detailed information about a selected commit.
 *
 * Layout matches Git plugin:
 * - TOP: Changed files tree
 * - BOTTOM: Commit metadata and description
 *
 * Note: This panel works with entries from any repository. The repository context
 * is obtained from the `LogEntry.repo` field when needed.
 */
class JujutsuCommitDetailsPanel(private val project: Project) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val log = Logger.getInstance(javaClass)

    private val metadataPanel = JPanel(BorderLayout())
    private val changesPanel = JPanel(BorderLayout())
    private val splitter: OnePixelSplitter

    // Metadata components
    private val metadataPane = IconAwareHtmlPane(project)

    // Changes tree
    private val changesTree = JujutsuChangesTree(project)
    internal val diffPreview = JujutsuEditorTabDiffPreview(changesTree) {
        when (currentEntries.size) {
            0 -> null
            1 -> currentEntries.first().id.short
            else -> "${currentEntries.size} changes"
        }
    }

    // Current selected entries
    private var currentEntries: List<LogEntry> = emptyList()

    init {
        Disposer.register(this, diffPreview)

        // Configure metadata pane
        metadataPane.apply {
            background = UIUtil.getTextFieldBackground()
            border = JBUI.Borders.empty(8)
        }

        // Right-click on a ref chip (bookmark/tag) or an author/committer email in the metadata
        // pane → per-element context menu (jj-idea-a52h: email right-click was missing entirely -
        // only jjref:// hrefs were ever resolved here).
        metadataPane.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = handlePopupTrigger(e)
            override fun mouseReleased(e: MouseEvent) = handlePopupTrigger(e)

            private fun handlePopupTrigger(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                // A linkified issue-tracker substring inside a bookmark/tag chip's own label
                // (jj-idea-vrmv follow-up) takes priority over the chip's own jjref:// href - it's the
                // more specific target under the cursor.
                val issueLinkUri = metadataPane.issueLinkUriAt(e.point)
                val target = if (issueLinkUri != null) {
                    IssueLinkClick(issueLinkUri)
                } else {
                    val href = metadataPane.hrefAt(e.point) ?: return
                    val uri = runCatching { java.net.URI(href) }.getOrNull() ?: return
                    LogClickTarget.resolve(uri, project, currentEntries) ?: return
                }
                JujutsuLogContextMenuActions.showClickMenu(project, target, metadataPane, e.point)
                e.consume()
            }
        })

        metadataPanel.add(JBScrollPane(metadataPane), BorderLayout.CENTER)

        // Setup changes panel with tree and toolbar
        setupChangesPanel()

        // Inject LOG_ENTRY into data context for actions to determine working copy vs historical.
        // Prefer the working copy entry if one is in the selection, otherwise use the first entry.
        changesTree.additionalDataProvider = { sink ->
            val entry = currentEntries.firstOrNull { it.isWorkingCopy } ?: currentEntries.firstOrNull()
            entry?.let { sink[JujutsuDataKeys.LOG_ENTRY] = it }
            currentEntries.takeIf { it.isNotEmpty() }?.let { sink[JujutsuDataKeys.DETAILS_ENTRIES] = it }
        }

        // The changes shown here are change-id-based (ContentLogEntryImpl), even for the
        // working-copy entry, so a change's local file only actually matches what's on screen
        // when the selection includes `@` - see JujutsuChangesTree.showsLocalFiles' kdoc.
        changesTree.showsLocalFiles = { currentEntries.any { it.isWorkingCopy } }

        // Files drag source for squash/split-by-drag (jj-idea-yvry, -b2oi). Only a single-commit
        // selection has one unambiguous owning change to attach to the DragPayload.Files - a
        // multi-commit selection shows the union of their changes with no single owner, so no
        // drag starts (installFilesDragSource returns null from ownerFor).
        changesTree.installFilesDragSource(this) { currentEntries.singleOrNull() }

        // Bookmark/tag chip drag source (jj-idea-4ji7, batch 4) - a chip anywhere in the metadata
        // pane's (possibly multi-commit) HTML can be dragged, same as one in the log table or
        // bookmarks panel.
        metadataPane.installRefDragSource(this, project) { currentEntries }

        // Create splitter: changes on top, metadata on bottom
        splitter = OnePixelSplitter(true, 0.5f).apply {
            firstComponent = changesPanel
            secondComponent = metadataPanel
        }

        add(splitter, BorderLayout.CENTER)

        // Setup tree interactions
        setupTreeInteractions()

        // Show empty state initially
        showEmptyState()
    }

    private fun setupChangesPanel() {
        // Add toolbar
        val toolbar = changesTreeToolbar(changesTree, "JujutsuCommitDetailsChangesToolbar")
        changesPanel.add(toolbar.component, BorderLayout.NORTH)

        // Add tree
        val treeScrollPane = ScrollPaneFactory.createScrollPane(changesTree)
        changesPanel.add(treeScrollPane, BorderLayout.CENTER)
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[DiffDataKeys.EDITOR_TAB_DIFF_PREVIEW] = diffPreview
    }

    private fun setupTreeInteractions() {
        changesTree.installHandlers()
    }

    /**
     * Update the panel to show details for the given commit.
     */
    fun showCommit(entry: LogEntry?) = showCommits(listOfNotNull(entry))

    /**
     * Update the panel to show details for the given commits.
     * For multiple commits, metadata is displayed as stacked sections with <hr> separators,
     * and the changes tree shows the union of all selected commits' changes.
     */
    fun showCommits(entries: List<LogEntry>) {
        // Selection-preservation (jj-idea-yje9) can re-fire this with an unchanged selection;
        // skip the HTML rebuild and background change-load when nothing actually changed.
        if (entries == currentEntries) return
        currentEntries = entries

        if (entries.isEmpty()) {
            showEmptyState()
            changesTree.setChangesToDisplay(emptyList())
            return
        }

        // Update metadata immediately
        metadataPane.text = buildCommitHtml(entries)

        // Scroll to top after text is set (runLater so layout completes first)
        runLater { metadataPane.caretPosition = 0 }

        // Load changes in background
        loadChanges(entries)
    }

    private fun loadChanges(entries: List<LogEntry>) {
        runInBackground {
            try {
                val changes = ChangeService.loadChanges(entries)
                runLater {
                    // currentEntries can churn on every refresh for the working-copy entry (its
                    // commitId/timestamps change on every jj snapshot, defeating the showCommits
                    // equality guard above), so re-check the actual changes here too: skipping a
                    // no-op rebuild preserves tree expansion state and lets the diff preview's
                    // request cache hit, keeping its scroll position (jj-idea-q6vn).
                    if (currentEntries == entries && !sameChangesAndStatuses(changes, changesTree.changes)) {
                        changesTree.setChangesToDisplay(changes)
                        changesTree.invokeAfterRefresh { changesTree.treeExpander.expandAll() }
                    }
                }
            } catch (e: VcsException) {
                // A stale workspace (jj-idea-27b4) must offer its remedy, not be silently
                // mistaken for "commit removed" below - checked first since WorkingCopyUnavailableException
                // and ChangeService's re-thrown stale failure are both VcsExceptions.
                val health = classifyRepositoryFailure(e.message.orEmpty())
                if (health is RepositoryHealth.Stale) {
                    val repo = entries.firstOrNull()?.repo
                    runLater {
                        if (repo != null) {
                            JujutsuNotifications.notifyWorkingCopyUnavailable(repo.project, repo, health) {
                                loadChanges(entries)
                            }
                        }
                    }
                } else {
                    logRemoved(entries, e)
                }
            } catch (e: Exception) {
                logRemoved(entries, e)
            }
        }
    }

    /**
     * Treats a load failure as "the commit no longer exists" (abandon, empty commit
     * auto-removed) - the pre-existing, non-stale interpretation of [loadChanges] failing.
     */
    private fun logRemoved(entries: List<LogEntry>, e: Exception) {
        val ids = entries.joinToString { it.id.toString() }
        log.info("Change(s) $ids no longer exist (likely abandoned or auto-removed): ${e.message}")
        runLater {
            if (currentEntries == entries) {
                currentEntries = emptyList()
                showEmptyState()
                changesTree.setChangesToDisplay(emptyList())
            }
        }
    }

    /**
     * This dangling-head [entry]'s nearest ancestor bookmark distance, for
     * [appendSummaryAndStatuses]'s status tag (jj-idea-uyu9 follow-up) - `null` for every
     * non-dangling-head row, the working copy (already has its own status tag), or a dangling
     * head beyond the bounded `danglingHeads` list's cap.
     */
    private fun danglingHeadClosest(entry: LogEntry): ClosestBookmarks? {
        if (!entry.isDanglingHead || entry.isWorkingCopy) return null
        return project.stateModel.danglingHeads.value[entry.repo]?.firstOrNull { it.id == entry.id }?.closest
    }

    /**
     * Build HTML for one or more commit details.
     * Multiple entries are separated by <hr> dividers, capped at MAX_DISPLAYED_COMMITS.
     */
    private fun buildCommitHtml(entries: List<LogEntry>): String {
        JujutsuLogPresentationCustomizer.customCommitDetailsHtml(project, entries, ::danglingHeadClosest)
            ?.let { return it }
        return buildDefaultCommitHtml(entries)
    }

    private fun buildDefaultCommitHtml(entries: List<LogEntry>) = htmlString(
        linkifier = IssueLinkifier(IssueNavigationConfiguration.getInstance(project))
    ) {
        val displayed = entries.take(MAX_DISPLAYED_COMMITS)
        control("<body style='${Formatters.getBodyStyle()}'>", "</body>") {
            displayed.forEachIndexed { index, entry ->
                if (index > 0) control("<hr/>")
                appendSummaryAndStatuses(entry, danglingHeadClosest(entry))
                appendParents(entry)
                control("<pre style='white-space: pre-wrap;'>", "</pre>") {
                    append(entry.description)
                }
                control("<p style='margin: 4px 0;'>", "</p>") {
                    appendUserWithTimestamp(entry.author, entry.authorTimestamp)
                    val committer = entry.committer
                    if (committer != null && committer != entry.author) {
                        // Trailing gap split out as space(): it sits right before the
                        // name/email chip appendUserWithTimestamp starts with, and a plain space
                        // there collapses against the chip's <img> element (jj-idea-myje).
                        append("\ncommitted by")
                        space()
                        appendUserWithTimestamp(committer, entry.committerTimestamp)
                    }
                }
            }
            if (entries.size > MAX_DISPLAYED_COMMITS) {
                control("<p>", "</p>") {
                    grey {
                        append(
                            JujutsuBundle.message("details.multi.overflow", MAX_DISPLAYED_COMMITS, entries.size)
                        )
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_DISPLAYED_COMMITS = 20
    }

    /**
     * Show empty state when no commit is selected.
     */
    private fun showEmptyState() {
        metadataPane.text = htmlString {
            control("<body style='${Formatters.getBodyStyle()}; padding: 8px'>", "</body>") {
                grey { italic { append(message("details.empty.message")) } }
            }
        }
    }

    override fun dispose() {
        // Cleanup if needed
    }
}
