package `in`.kkkev.jjidea.ui.log

import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Condition
import com.intellij.ui.awt.RelativePoint
import com.intellij.vcs.log.VcsUser
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.BackgroundActionGroup
import `in`.kkkev.jjidea.actions.ManagedActions
import `in`.kkkev.jjidea.actions.RefNameKind
import `in`.kkkev.jjidea.actions.add
import `in`.kkkev.jjidea.actions.addPopup
import `in`.kkkev.jjidea.actions.bookmark.*
import `in`.kkkev.jjidea.actions.change.*
import `in`.kkkev.jjidea.actions.copyRefNameAction
import `in`.kkkev.jjidea.actions.git.openInRemoteGroup
import `in`.kkkev.jjidea.actions.tag.deleteTagAction
import `in`.kkkev.jjidea.actions.tag.pushTagAction
import `in`.kkkev.jjidea.actions.tag.setTagAction
import `in`.kkkev.jjidea.actions.uniqueRepo
import `in`.kkkev.jjidea.actions.withLogEntry
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.remoteEntriesFor
import `in`.kkkev.jjidea.jj.stateModel
import `in`.kkkev.jjidea.ui.common.JujutsuIcons
import `in`.kkkev.jjidea.ui.split.SplitMode
import java.awt.Component
import java.awt.Point
import java.net.URI

/**
 * Marker for the action in a [JujutsuLogContextMenuActions.clickActionGroup] menu that mirrors
 * the left-click default action for that log-row element (jj-idea-iesq) — used by
 * `JujutsuLogTable`'s right-click popup to pre-select it, so opening the menu reveals what
 * left-click does.
 */
interface DefaultClickAction

/**
 * Context menu actions for the custom Jujutsu log table.
 *
 * Provides actions like Copy Change ID, Copy Description, New Change From This, etc.
 */
object JujutsuLogContextMenuActions {
    const val LOG_CONTEXT_MENU_GROUP_ID = "Jujutsu.Log.ContextMenu"

    /**
     * Create the action group for the context menu.
     * Different actions are shown depending on whether the selected entry is the working copy.
     *
     * New/Edit/Describe/Rebase/Move/Fetch/Push are the registered actions (the SAME instances the log toolbar uses), so
     * IntelliJ can resolve a keymap shortcut and show its hint next to the menu item (jj-idea-crt0). They read
     * their target from the event's data context: the log table's live selection for a row right-click, or a
     * context built with [in.kkkev.jjidea.actions.withLogEntry] for a menu opened from elsewhere
     * (see [clickMenu]).
     */
    fun createActionGroup(
        project: Project,
        entries: List<LogEntry>
    ): DefaultActionGroup = BackgroundActionGroup().apply {
        add(ManagedActions["Jujutsu.ShowChangesDiff"])

        val entry = entries.singleOrNull()
        add(compareWithWorkingCopyAction(project, entry?.takeIf { !it.isWorkingCopy }))
        add(compareWithRevisionAction(project, entry))
        add(compareBeforeWithRevisionAction(project, entry?.takeIf { it.parentIds.isNotEmpty() }))
        addSeparator()

        add(ManagedActions["Jujutsu.CopyChangeId"])
        add(ManagedActions["Jujutsu.CopyCommitId"])
        add(ManagedActions["Jujutsu.CopyDescription"])
        addSeparator()

        // Offer "New Change From This/These" if all entries are in the same root.
        // The quick (no-dialog) action is primary and shows the default keybinding; the
        // dialog-based variant is offered as a secondary "with description" option.
        val uniqueRepo = entries.uniqueRepo

        add(ManagedActions["Jujutsu.NewChange"])
        add(newChangeFromAction(project, uniqueRepo, entries))

        // Offer "Edit" for non-working-copy, non-immutable changes
        add(ManagedActions["Jujutsu.EditChange"])

        // Offer "Describe" for mutable changes
        add(ManagedActions["Jujutsu.DescribeChangeToolbar"])

        // Can abandon any mutable change including working copy; multi-select needs all mutable, same repo
        add(abandonChangesAction(project, entries))
        add(resolveConflictsAction(project, entry))
        add(openMergeToolAction(project, entry))

        addSeparator()

        // Offer "Rebase" for mutable changes (single or multi-select, same root)
        add(ManagedActions["Jujutsu.RebaseChangeToolbar"])

        // "Move Up"/"Move Down" (jj-idea-owje, GitHub #93): they read their neighbour from
        // JujutsuDataKeys.LOG_NEIGHBOURS, which only the live log-table selection publishes - so they show
        // disabled in menus opened from a change-id link (see withLogEntry).
        add(ManagedActions["Jujutsu.MoveChangeUp"])
        add(ManagedActions["Jujutsu.MoveChangeDown"])

        // Duplicate works on any change, including immutable ones
        add(duplicateChangeAction(project, uniqueRepo, entries))
        add(duplicateOntoAction(project, uniqueRepo, entries))

        add(squashAction(project, squashableEntry(entry)))
        val squashIntoSrcs = squashIntoSources(entries)
        add(squashIntoAction(uniqueRepo?.takeIf { squashIntoSrcs.isNotEmpty() }, squashIntoSrcs))
        add(squashFromAction(entry?.takeIf { !it.immutable }))
        add(squashIntoImmutableParentAction(project, entry))
        // `jj commit` only acts on the working copy (no -r)
        add(commitAction(project, entry?.takeIf { it.isWorkingCopy }))
        add(splitAction(project, entry?.takeIf { !it.immutable }))
        add(splitAction(project, entry?.takeIf { !it.immutable }, SplitMode.NEW_PARENT))

        addSeparator()
        add(createBookmarkAction(entry))
        add(advanceClosestBookmarkAction(uniqueRepo, uniqueRepo?.let { project.stateModel.closestBookmarks.value[it] }))
        entry?.takeIf { it.bookmarks.isNotEmpty() }?.let { entry ->
            addPopup("action.bookmark.submenu", JujutsuIcons.BookmarkAction) {
                entry.bookmarks.forEachIndexed { i, bookmark ->
                    if (i > 0) {
                        addSeparator()
                    }
                    val actions = if (bookmark.isRemote) {
                        remoteBookmarkActions(entry.repo, bookmark)
                    } else {
                        // Already on entry, so "Move to Change..." here would be a no-op.
                        localBookmarkActions(
                            entry.repo,
                            bookmark,
                            includeMoveToChange = false,
                            remoteBookmarks = entry.bookmarks.remoteEntriesFor(bookmark.localName)
                        )
                    }
                    actions.forEach(::add)
                }
            }
        }
        add(moveBookmarkAction(entry))

        add(setTagAction(entry))
        entry?.takeIf { it.tags.isNotEmpty() }?.let { e ->
            addPopup("action.tag.submenu", JujutsuIcons.Tag) {
                e.tags.forEachIndexed { i, tag ->
                    if (i > 0) addSeparator()
                    add(pushTagAction(e.repo, tag))
                    add(deleteTagAction(e.repo, tag))
                }
            }
        }

        addSeparator()
        // Registered actions (GitHub #135), so a user's override/keymap of them applies here too. They scope
        // themselves to this menu's selection - see remoteActionScope.
        add(ManagedActions["Jujutsu.GitFetch"])
        add(ManagedActions["Jujutsu.GitPush"])
        entry?.let { add(openInRemoteGroup(it.repo, it.commitId, it.immutable)) }
        ManagedActions[LOG_CONTEXT_MENU_GROUP_ID]?.let {
            addSeparator()
            add(it)
        }
    }

    /**
     * Build the action group for a right-click on any clickable log-row element (ref chip or
     * author/committer name). This is the single dispatcher — `BookmarkClick`, `TagClick`, and
     * `PersonClick` each get their own menu. The first action in each menu (marked
     * [DefaultClickAction]) is pre-selected by `JujutsuLogTable`'s popup (jj-idea-iesq). For
     * `PersonClick` this still mirrors the element's left-click default (open the mail client);
     * bookmark/tag chips have no left-click action of their own (jj-idea-wkcz), so their
     * `DefaultClickAction` (filter to reference) is just the most useful entry to pre-highlight.
     *
     * The "Filter Log to '...'"/"Filter Log by ..." checkmark reads
     * [in.kkkev.jjidea.jj.JujutsuStateModel.activeReferenceFilter]/`activeAuthorFilter` directly
     * from [project] — a single project-level source of truth for "what's the active filter"
     * rather than a value threaded in by each caller (`JujutsuLogTable`,
     * `JujutsuCommitDetailsPanel`), which would otherwise need to know this state exists purely to
     * pass it along.
     */
    fun clickActionGroup(project: Project, target: LogClickTarget): DefaultActionGroup =
        BackgroundActionGroup().apply {
            when (target) {
                is BookmarkClick -> {
                    val name = target.bookmark.name.name
                    add(FilterToReferenceAction(project, name))
                    add(copyRefNameAction(name, RefNameKind.BOOKMARK))
                    addSeparator()
                    val bookmark = target.bookmark
                    val actions = if (bookmark.isRemote) {
                        remoteBookmarkActions(target.repo, bookmark)
                    } else {
                        localBookmarkActions(
                            target.repo,
                            bookmark,
                            includeMoveToChange = true,
                            remoteBookmarks = target.entry.bookmarks.remoteEntriesFor(bookmark.localName)
                        )
                    }
                    actions.forEach(::add)
                }

                is TagClick -> {
                    add(FilterToReferenceAction(project, target.tag.name))
                    add(copyRefNameAction(target.tag.name, RefNameKind.TAG))
                    addSeparator()
                    add(pushTagAction(target.repo, target.tag))
                    add(deleteTagAction(target.repo, target.tag))
                }

                is PersonClick -> {
                    add(SendEmailAction(target.user))
                    if (target.canFilter) {
                        addSeparator()
                        add(FilterByAuthorAction(project, target.user))
                    }
                }

                is IssueLinkClick -> add(OpenIssueLinkAction(target.uri))
                // jjc:// change-navigation links reuse the full log-row menu - built by [clickMenu], which has
                // to resolve the link's LogEntry for its data context as well.
                is ChangeNavigationClick -> Unit
                // MoreRefsClick (the "+N more" overflow chip, jj-idea-w61m) is handled separately by
                // JujutsuLogTable, which shows a popup over the hidden refs instead of this menu.
                is MoreRefsClick -> Unit
                // The @ marker has no right-click menu of its own (jj-idea-pk2c) - it exists as a
                // LogClickTarget purely to give it a drag hit target.
                is WorkingCopyClick -> Unit
            }
        }

    /** A click-target menu together with the data context its actions must be run with. */
    class ClickMenu(val group: DefaultActionGroup, val dataContext: DataContext)

    /**
     * The menu for [target], plus the data context to show it with: [parent] itself, except for a
     * [ChangeNavigationClick], which reuses the log-row menu for the linked change (it may shell out to jj if it's
     * outside the loaded window) and so needs its entry supplied via [withLogEntry] - the link isn't a table
     * selection, so the registered actions couldn't otherwise find it. A revision that no longer resolves (e.g.
     * abandoned since the link was rendered) yields an empty menu rather than throwing.
     */
    fun clickMenu(project: Project, target: LogClickTarget, parent: DataContext): ClickMenu {
        if (target !is ChangeNavigationClick) return ClickMenu(clickActionGroup(project, target), parent)
        val entry = runCatching { target.repo.getLogEntry(target.changeKey.revision) }.getOrNull()
        val group = BackgroundActionGroup().apply {
            entry?.let { addAll(createActionGroup(project, listOf(it)).childActionsOrStubs.toList()) }
        }
        return ClickMenu(group, entry?.let(parent::withLogEntry) ?: parent)
    }

    /**
     * Show [target]'s [clickMenu] as a highlighted-default popup (same idiom as JujutsuFilterComponent's toolbar
     * popups), so the action mirroring the element's left-click default is pre-selected (jj-idea-iesq).
     */
    fun showClickMenu(project: Project, target: LogClickTarget, component: Component, point: Point) {
        val menu = clickMenu(project, target, DataManager.getInstance().getDataContext(component))
        JBPopupFactory.getInstance()
            .createActionGroupPopup(
                null,
                menu.group,
                menu.dataContext,
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                true,
                null,
                -1,
                Condition { it is DefaultClickAction },
                null
            )
            .show(RelativePoint(component, point))
    }

    /**
     * Right-click default for a bookmark/tag chip (jj-idea-wkcz — chips have no left-click action):
     * narrow the log to that reference and its ancestors, or clear the filter if [name] is already
     * the active one — toggled by whichever `filterToReference` listener is wired up (see
     * `CommitTablePanel.createFilterComponents`). Checked when [name] is
     * [in.kkkev.jjidea.jj.JujutsuStateModel.activeReferenceFilter].
     */
    private class FilterToReferenceAction(
        private val project: Project,
        private val name: String
    ) : ToggleAction(JujutsuBundle.message("log.click.filterToReference", name)), DefaultClickAction {
        init {
            // Close on click like every other action in this menu (rename/delete/etc.), instead of
            // ToggleAction's default checkbox-style "stay open" behavior - this is a one-shot
            // apply/clear action, not a persistent multi-select list. Also sidesteps a checkmark
            // staleness issue: filterToReference.notify() defers its actual state change via
            // runLater, so an immediate re-query of isSelected() while the popup stayed open would
            // still see the pre-click state.
            templatePresentation.keepPopupOnPerform = KeepPopupOnPerform.Never
        }

        override fun isSelected(e: AnActionEvent) = project.stateModel.activeReferenceFilter == name

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            project.stateModel.filterToReference.notify(name)
        }
    }

    /** Left-click default for an author/committer name: open the OS mail client. */
    private class SendEmailAction(private val user: VcsUser) :
        AnAction(JujutsuBundle.message("log.click.sendEmail", user.name)),
        DefaultClickAction {
        override fun actionPerformed(e: AnActionEvent) {
            BrowserUtil.browse(URI("mailto", user.email, null))
        }
    }

    /**
     * Left-click default for a linkified issue-tracker reference (e.g. `JIRA-123`) inside the
     * description or a bookmark/tag chip label: open the tracker URL (jj-idea-91qf, jj-idea-vrmv).
     */
    private class OpenIssueLinkAction(private val uri: URI) :
        AnAction(JujutsuBundle.message("log.click.openIssueLink", uri)),
        DefaultClickAction {
        override fun actionPerformed(e: AnActionEvent) {
            BrowserUtil.browse(uri)
        }
    }

    /**
     * Right-click-only extra for the author column: narrow the log to commits by this author.
     * Checked when this author's email is in
     * [in.kkkev.jjidea.jj.JujutsuStateModel.activeAuthorFilter].
     */
    private class FilterByAuthorAction(private val project: Project, private val user: VcsUser) :
        ToggleAction(JujutsuBundle.message("log.click.filterByAuthor", user.name)) {
        init {
            // See FilterToReferenceAction's init for why: close on click rather than
            // ToggleAction's default "stay open" checkbox behavior.
            templatePresentation.keepPopupOnPerform = KeepPopupOnPerform.Never
        }

        override fun isSelected(e: AnActionEvent) = project.stateModel.activeAuthorFilter == setOf(user.email)

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            project.stateModel.filterByAuthor.notify(user.email)
        }
    }
}
