package `in`.kkkev.jjidea.ui.log

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import `in`.kkkev.jjidea.jj.ClosestBookmarks
import `in`.kkkev.jjidea.jj.LogEntry

/**
 * Extension point for downstream plugins to customize commit details and log table tooltip HTML
 * rendering (for example, description-first formatting for custom VCS backends).
 */
interface JujutsuLogPresentationCustomizer {
    fun buildCommitDetailsHtml(
        project: Project,
        entries: List<LogEntry>,
        danglingHeadClosest: (LogEntry) -> ClosestBookmarks?
    ): String? = null

    fun buildLogTooltipHtml(
        project: Project,
        entry: LogEntry,
        danglingHeadClosest: (LogEntry) -> ClosestBookmarks?
    ): String? = null

    companion object {
        val EP_NAME: ExtensionPointName<JujutsuLogPresentationCustomizer> =
            ExtensionPointName.create("in.kkkev.jjidea.logPresentationCustomizer")

        internal fun customCommitDetailsHtml(
            project: Project,
            entries: List<LogEntry>,
            danglingHeadClosest: (LogEntry) -> ClosestBookmarks?
        ): String? {
            val app = ApplicationManager.getApplication() ?: return null
            if (!app.extensionArea.hasExtensionPoint(EP_NAME)) return null
            return EP_NAME.extensionList.firstNotNullOfOrNull {
                it.buildCommitDetailsHtml(project, entries, danglingHeadClosest)
            }
        }

        internal fun customLogTooltipHtml(
            project: Project,
            entry: LogEntry,
            danglingHeadClosest: (LogEntry) -> ClosestBookmarks?
        ): String? {
            val app = ApplicationManager.getApplication() ?: return null
            if (!app.extensionArea.hasExtensionPoint(EP_NAME)) return null
            return EP_NAME.extensionList.firstNotNullOfOrNull {
                it.buildLogTooltipHtml(project, entry, danglingHeadClosest)
            }
        }
    }
}
