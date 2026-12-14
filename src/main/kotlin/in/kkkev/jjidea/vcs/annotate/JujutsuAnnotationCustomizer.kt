package `in`.kkkev.jjidea.vcs.annotate

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.annotate.LineAnnotationAspect
import `in`.kkkev.jjidea.jj.AnnotationLine
import `in`.kkkev.jjidea.jj.JujutsuRepository

/**
 * Extension point for downstream plugins to customize how [JujutsuFileAnnotation] renders gutter
 * aspects and line tooltips for specific repositories (for example, custom VCS backends).
 */
interface JujutsuAnnotationCustomizer {
    fun appliesTo(project: Project, repo: JujutsuRepository): Boolean

    fun createAspects(
        annotation: JujutsuFileAnnotation,
        lineAt: (Int) -> AnnotationLine?
    ): Array<LineAnnotationAspect>? = null

    fun buildTooltip(project: Project, line: AnnotationLine): String? = null

    fun buildHtmlTooltip(project: Project, line: AnnotationLine): String? = null

    companion object {
        val EP_NAME: ExtensionPointName<JujutsuAnnotationCustomizer> =
            ExtensionPointName.create("in.kkkev.jjidea.annotationCustomizer")

        internal fun findFor(project: Project, repo: JujutsuRepository): JujutsuAnnotationCustomizer? {
            val app = ApplicationManager.getApplication() ?: return null
            if (!app.extensionArea.hasExtensionPoint(EP_NAME)) return null
            return EP_NAME.extensionList.firstOrNull { it.appliesTo(project, repo) }
        }
    }
}
