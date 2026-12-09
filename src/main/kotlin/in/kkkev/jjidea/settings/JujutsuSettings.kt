package `in`.kkkev.jjidea.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project
import com.intellij.serviceContainer.NonInjectable
import com.intellij.util.xmlb.XmlSerializerUtil
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.Revset
import `in`.kkkev.jjidea.ui.log.JujutsuLogTableModel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Persistent configuration for Jujutsu plugin.
 *
 * Stored in `.idea/workspace.xml` (per-user, not for VCS) rather than a dedicated `.idea/jujutsu.xml`,
 * which jj would track by default (jj-idea-44db).
 *
 * Access via: `project.getService(JujutsuSettings::class.java)`
 */
@Service(Service.Level.PROJECT)
@State(
    name = "JujutsuSettings",
    storages = [
        Storage(StoragePathMacros.WORKSPACE_FILE),
        // jj-idea-44db: legacy location, VCS-visible. Read as fallback, cleared on next save.
        Storage("jujutsu.xml", deprecated = true)
    ]
)
class JujutsuSettings private constructor(
    private val project: Project?,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) : PersistentStateComponent<JujutsuSettingsState> {
    constructor(project: Project) : this(project, Unit)

    @NonInjectable
    constructor() : this(null, Unit)

    private var state = JujutsuSettingsState()

    override fun getState(): JujutsuSettingsState = state

    override fun noStateLoaded() {
        val p = project ?: return
        if (JujutsuSettingsDefaultsProvider.applyDefaults(p, state)) {
            state.settingsVersion = CURRENT_SETTINGS_VERSION
        }
    }

    override fun loadState(state: JujutsuSettingsState) {
        // Migration v1: users who never changed from 50 get bumped to 500
        if (state.settingsVersion < 1 && state.logChangeLimit == 50) {
            state.logChangeLimit = 500
        }

        // Migration v2: move custom jjExecutablePath to application-level settings
        if (state.settingsVersion < 2 && state.jjExecutablePath != "jj") {
            val appSettings = JujutsuApplicationSettings.getInstance()
            // Only migrate if app-level is still the default (first project wins)
            if (appSettings.state.jjExecutablePath == "jj") {
                appSettings.state.jjExecutablePath = state.jjExecutablePath
            }
            state.jjExecutablePath = "jj"
        }

        // Migration v3: int-keyed column widths → string-keyed
        if (state.settingsVersion < 3 && state.customLogColumnWidths.isNotEmpty() && state.columnWidths.isEmpty()) {
            val legacyMap = mapOf(
                0 to JujutsuLogTableModel.KEY_ROOT_GUTTER,
                1 to JujutsuLogTableModel.KEY_GRAPH_AND_DESCRIPTION,
                6 to JujutsuLogTableModel.KEY_AUTHOR,
                7 to JujutsuLogTableModel.KEY_COMMITTER,
                8 to JujutsuLogTableModel.KEY_DATE
            )
            for ((idx, width) in state.customLogColumnWidths) {
                legacyMap[idx]?.let { key -> state.columnWidths[key] = width }
            }
            state.customLogColumnWidths = mutableMapOf()
        }

        // Migration v4: create default log window, folding in any saved column widths
        if (state.settingsVersion < 4 && state.logWindows.isEmpty()) {
            state.logWindows.add(
                newLogWindowConfig(
                    id = DEFAULT_LOG_WINDOW_ID,
                    name = JujutsuBundle.message("log.window.default.name"),
                    columnWidths = state.columnWidths.toMutableMap()
                )
            )
        }

        state.settingsVersion = CURRENT_SETTINGS_VERSION
        XmlSerializerUtil.copyBean(state, this.state)
    }

    // ── Log window helpers ──────────────────────────────────────────────────────

    fun logWindows(): List<LogWindowConfig> = state.logWindows.toList()

    fun upsertLogWindow(config: LogWindowConfig) {
        val idx = state.logWindows.indexOfFirst { it.id == config.id }
        if (idx >= 0) state.logWindows[idx] = config else state.logWindows.add(config)
    }

    fun removeLogWindow(id: String) {
        state.logWindows.removeIf { it.id == id }
    }

    fun newLogWindowConfig(
        id: String,
        name: String,
        columnWidths: MutableMap<String, Int> = mutableMapOf()
    ): LogWindowConfig = LogWindowConfig(
        id = id,
        name = name,
        columnWidths = columnWidths
    ).also { config ->
        project?.let { JujutsuSettingsDefaultsProvider.applyLogWindowDefaults(it, config) }
    }

    /**
     * Returns the persisted default window config, creating one if none exists yet.
     * The default window (id = [DEFAULT_LOG_WINDOW_ID]) is never closeable.
     */
    fun ensureDefaultWindow(): LogWindowConfig {
        val existing = state.logWindows.firstOrNull { it.id == DEFAULT_LOG_WINDOW_ID }
        if (existing != null) return existing
        val default = newLogWindowConfig(
            id = DEFAULT_LOG_WINDOW_ID,
            name = JujutsuBundle.message("log.window.default.name")
        )
        state.logWindows.add(0, default)
        return default
    }

    // ── Per-repo helpers ────────────────────────────────────────────────────────

    /**
     * Returns the log change limit for a specific repository.
     * Falls back to the project-level default if no per-repo override exists.
     */
    fun logChangeLimit(repo: JujutsuRepository) =
        state.repositoryOverrides[repo.directory.path]?.logChangeLimit ?: state.logChangeLimit

    fun logRevset(repo: JujutsuRepository): String =
        state.repositoryOverrides[repo.directory.path]?.logRevset ?: state.logRevset

    /**
     * [logRevset] resolved to an actual [Revset]: blank means "omit -r, let jj's own
     * `revsets.log` config decide" ([Revset.Default]); anything else is an explicit
     * [Expression]. Used by [in.kkkev.jjidea.ui.log.UnifiedJujutsuLogDataLoader]'s paged-loading
     * path, which (unlike [in.kkkev.jjidea.jj.RepoLogCache.all]) needs the resolved [Revset]
     * itself, not just the raw string, to seed and query [in.kkkev.jjidea.ui.log.PagedLogWindow].
     */
    fun resolvedLogRevset(repo: JujutsuRepository): Revset =
        logRevset(repo).let { if (it.isBlank()) Revset.Default else Expression(it) }

    /**
     * Returns the ignored-file-scanning-disabled flag for a specific repository.
     * Precedence: explicit per-repo override, then [JujutsuSettingsDefaultsProvider]
     * per-repo default, then application-level default ([JujutsuApplicationSettings]).
     */
    fun disableIgnoredFileScanning(repo: JujutsuRepository): Boolean =
        state.repositoryOverrides[repo.directory.path]?.disableIgnoredFileScanning
            ?: project?.let { JujutsuSettingsDefaultsProvider.defaultDisableIgnoredFileScanning(it, repo) }
            ?: JujutsuApplicationSettings.getInstance().state.disableIgnoredFileScanning

    /**
     * Convenience setter used by the "disable scanning for this repo" notification action —
     * always called with `disabled = true`, so pruning the override on `false` (equivalent to
     * "no override" back when the global default was always `false`) is still safe here.
     * [JujutsuConfigurable]'s repo settings panel needs to express an explicit `false` override
     * (to re-enable scanning in one repo despite a global default of `true`) and writes
     * [RepositoryConfig] directly rather than going through this method.
     */
    fun setDisableIgnoredFileScanning(repo: JujutsuRepository, disabled: Boolean) {
        val path = repo.directory.path
        val current = state.repositoryOverrides[path] ?: RepositoryConfig()
        val updated = current.copy(disableIgnoredFileScanning = disabled.takeIf { it })
        if (updated.isEmpty()) {
            state.repositoryOverrides.remove(path)
        } else {
            state.repositoryOverrides[path] = updated
        }
    }

    fun logContextWindow(repo: JujutsuRepository) =
        state.repositoryOverrides[repo.directory.path]?.logContextWindow ?: state.logContextWindow

    /** jj-idea-fwea: diff-base strategy for gutter markers and Annotate, see [DiffbaseStrategy]. */
    fun diffbaseStrategy(repo: JujutsuRepository) =
        state.repositoryOverrides[repo.directory.path]?.diffbaseStrategy ?: state.diffbaseStrategy

    fun customDiffbaseRevset(repo: JujutsuRepository) =
        state.repositoryOverrides[repo.directory.path]?.customDiffbaseRevset ?: state.customDiffbaseRevset

    /**
     * Sets (or, with `strategy = null`, clears) a per-repo diff-base override — used by the "Set
     * Diff Base" quick action (jj-idea-g1io) so it stays the same source of truth as the settings
     * row above. Unlike [JujutsuConfigurable]'s repo panel (which writes [RepositoryConfig]
     * directly), this is the single entry point for programmatic callers.
     *
     * [strategy] is written verbatim, including [DiffbaseStrategy.WORKING_COPY_PARENT] — picking
     * "Working copy parent" from the action means "this repo uses @-", which must be recorded as
     * an explicit override so it wins over a non-default project-level setting.
     */
    fun setDiffbase(repo: JujutsuRepository, strategy: DiffbaseStrategy?, customRevset: String? = null) {
        val path = repo.directory.path
        val current = state.repositoryOverrides[path] ?: RepositoryConfig()
        val updated = current.copy(diffbaseStrategy = strategy, customDiffbaseRevset = customRevset)
        if (updated.isEmpty()) {
            state.repositoryOverrides.remove(path)
        } else {
            state.repositoryOverrides[path] = updated
        }
    }

    /** jj-idea-crik: automatic-fetch period, or null when off. Clamped so a hand-edited value can't hammer the remote. */
    val autoFetchInterval: Duration?
        get() = state.autoFetchIntervalMinutes.takeIf { it > 0 }
            ?.coerceIn(AUTO_FETCH_MIN_MINUTES, AUTO_FETCH_MAX_MINUTES)?.minutes

    /** jj-idea-j2vl: external-operation poll period, or null when off. Clamped so a hand-edited value can't spin jj. */
    val opHeadPollInterval: Duration?
        get() = state.opHeadPollIntervalSeconds.takeIf { it > 0 }
            ?.coerceIn(OP_HEAD_POLL_MIN_SECONDS, OP_HEAD_POLL_MAX_SECONDS)?.seconds

    companion object {
        const val DEFAULT_LOG_WINDOW_ID = "default"
        private const val CURRENT_SETTINGS_VERSION = 4
        const val OP_HEAD_POLL_MIN_SECONDS = 5
        const val OP_HEAD_POLL_MAX_SECONDS = 600
        const val OP_HEAD_POLL_DEFAULT_SECONDS = 10
        const val AUTO_FETCH_MIN_MINUTES = 1
        const val AUTO_FETCH_MAX_MINUTES = 120
        const val AUTO_FETCH_DEFAULT_MINUTES = 10

        fun getInstance(project: Project): JujutsuSettings = project.getService(JujutsuSettings::class.java)
    }
}
