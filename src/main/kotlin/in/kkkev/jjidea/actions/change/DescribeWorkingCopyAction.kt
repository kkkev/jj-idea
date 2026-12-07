package `in`.kkkev.jjidea.actions.change

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.RepoChoice
import `in`.kkkev.jjidea.actions.repoChoice
import `in`.kkkev.jjidea.actions.requestDescription
import `in`.kkkev.jjidea.actions.saveDescriptionToHistory
import `in`.kkkev.jjidea.actions.unavailableReason
import `in`.kkkev.jjidea.jj.Description
import `in`.kkkev.jjidea.jj.WorkingCopy
import `in`.kkkev.jjidea.jj.createCommand
import `in`.kkkev.jjidea.jj.invalidate
import `in`.kkkev.jjidea.vcs.isJujutsu

/**
 * Opens a dialog to edit the description of the working copy (@) of the repository in context
 * ([repoChoice]). Bound to Ctrl+K to give Jujutsu users a meaningful action on the commit shortcut.
 */
class DescribeWorkingCopyAction : DumbAwareAction(
    JujutsuBundle.message("action.describe.workingcopy"),
    JujutsuBundle.message("action.describe.workingcopy.description"),
    null
) {
    override fun update(e: AnActionEvent) {
        e.presentation.isVisible = e.project.isJujutsu
        val reason = e.repoChoice().unavailableReason()
        e.presentation.isEnabled = reason == null
        e.presentation.description = reason ?: JujutsuBundle.message("action.describe.workingcopy.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val repo = (e.repoChoice() as? RepoChoice.Chosen)?.repo ?: return

        repo.createCommand {
            log(WorkingCopy, "description")
        }.onSuccess { currentDescription ->
            val newDescription = project.requestDescription(
                "dialog.describe.workingcopy.input",
                Description(currentDescription.removeSuffix("\n"))
            ) ?: return@onSuccess
            repo.createCommand { describe(newDescription) }
                .onSuccess {
                    invalidate()
                    project.saveDescriptionToHistory(newDescription)
                }
                .onFailure { tellUser("dialog.describe.error") }
                .executeAsync()
        }.executeAsync()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
