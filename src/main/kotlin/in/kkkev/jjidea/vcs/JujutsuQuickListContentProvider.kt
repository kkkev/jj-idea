package `in`.kkkev.jjidea.vcs

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.vcs.actions.VcsQuickListContentProviderBase

/**
 * Adds jj operations to the VCS Operations popup (Ctrl+V on macOS / Alt+` elsewhere) once a Jujutsu repo is the
 * project's VCS (jj-idea-plpa). Append style: they follow the platform defaults.
 *
 * Only ID-registered actions that work without a log selection are listed - New/Edit/Rebase read the log selection,
 * so they'd just be disabled in this popup's editor/file context. Open Log Tab is already contributed to the popup
 * through plugin.xml's `add-to-group`.
 */
class JujutsuQuickListContentProvider : VcsQuickListContentProviderBase() {
    override fun getVcsName() = JujutsuVcsBase.VCS_NAME

    override fun collectVcsSpecificActions(manager: ActionManager): List<AnAction> =
        ACTION_IDS.map { checkNotNull(manager.getAction(it)) { "Can not find action $it" } }

    companion object {
        val ACTION_IDS = listOf(
            "Jujutsu.DescribeWorkingCopy",
            "Jujutsu.CommitWorkingCopy",
            "Jujutsu.GitFetch",
            "Jujutsu.GitPush",
            "Jujutsu.Undo",
            "Jujutsu.SetDiffBase"
        )
    }
}
