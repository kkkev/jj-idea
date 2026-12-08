package `in`.kkkev.jjidea.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project

/**
 * Extension point for downstream plugins to customize default [JujutsuSettingsState] and
 * [LogWindowConfig] values when no persisted settings exist yet for a project.
 */
interface JujutsuSettingsDefaultsProvider {
    /**
     * Applies project-specific defaults to [state] when no persisted settings were loaded.
     * Returns `true` if any default was modified.
     */
    fun applyDefaults(project: Project, state: JujutsuSettingsState): Boolean = false

    /** Applies project-specific defaults to a newly created [LogWindowConfig]. */
    fun applyLogWindowDefaults(project: Project, config: LogWindowConfig) {}

    companion object {
        val EP_NAME: ExtensionPointName<JujutsuSettingsDefaultsProvider> =
            ExtensionPointName.create("in.kkkev.jjidea.settingsDefaultsProvider")

        internal fun applyDefaults(project: Project, state: JujutsuSettingsState): Boolean {
            val app = ApplicationManager.getApplication() ?: return false
            if (!app.extensionArea.hasExtensionPoint(EP_NAME)) return false
            var modified = false
            for (provider in EP_NAME.extensionList) {
                if (provider.applyDefaults(project, state)) {
                    modified = true
                }
            }
            return modified
        }

        internal fun applyLogWindowDefaults(project: Project, config: LogWindowConfig) {
            val app = ApplicationManager.getApplication() ?: return
            if (!app.extensionArea.hasExtensionPoint(EP_NAME)) return
            for (provider in EP_NAME.extensionList) {
                provider.applyLogWindowDefaults(project, config)
            }
        }
    }
}
