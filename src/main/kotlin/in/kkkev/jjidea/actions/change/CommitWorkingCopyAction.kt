package `in`.kkkev.jjidea.actions.change

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.RepoChoice
import `in`.kkkev.jjidea.actions.repoChoice
import `in`.kkkev.jjidea.actions.unavailableReason
import `in`.kkkev.jjidea.jj.whenWorkingCopyAvailable
import `in`.kkkev.jjidea.vcs.isJujutsu

/**
 * Opens the Commit dialog (`jj commit`, GitHub #157) for the working copy. Keymap-assignable and
 * unbound by default: Ctrl/Cmd+K stays on [DescribeWorkingCopyAction]. Always starts with every
 * file ticked, wherever it is invoked from; the toolbar and file menus pre-tick a selection.
 * Acts on the repository in context ([repoChoice]); disabled, with the reason, when a
 * multi-repository project gives no hint which one.
 */
class CommitWorkingCopyAction : DumbAwareAction(
    JujutsuBundle.message("action.commit.workingcopy"),
    JujutsuBundle.message("action.commit.workingcopy.description"),
    AllIcons.Actions.Commit
) {
    override fun update(e: AnActionEvent) {
        e.presentation.isVisible = e.project.isJujutsu
        val reason = e.repoChoice().unavailableReason()
        e.presentation.isEnabled = reason == null
        e.presentation.description = reason ?: JujutsuBundle.message("action.commit.workingcopy.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val repo = (e.repoChoice() as? RepoChoice.Chosen)?.repo ?: return
        val entry = repo.whenWorkingCopyAvailable { it } ?: return
        val action = commitAction(project, entry)
        // Same programmatic-invocation route as the toolbar's stableAction (OverrideOnly contract).
        ActionManager.getInstance().tryToExecute(action, e.inputEvent, null, e.place, true)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
