package `in`.kkkev.jjidea.ui.services

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import `in`.kkkev.jjidea.actions.git.AutoFetchService
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.setup.JjUserConfigChecker
import `in`.kkkev.jjidea.util.NotifiableState
import `in`.kkkev.jjidea.util.runInBackground
import `in`.kkkev.jjidea.vcs.isJujutsu
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bootstraps the Jujutsu state model and UI enablement on project open.
 *
 * Initializing [JujutsuUiEnabler] triggers [JujutsuStateModel][`in`.kkkev.jjidea.jj.JujutsuStateModel]
 * construction (via [stateModel][`in`.kkkev.jjidea.jj.stateModel]), which subscribes to IDE events
 * and fires the initial root scan. JujutsuUiEnabler then connects to the root state to manage
 * tool window visibility, status-bar widget availability, and log tab suppression.
 *
 * Once a Jujutsu repository is detected (at open or later), initializes [JjAvailabilityChecker] to
 * monitor jj availability and notify users of issues (not found, wrong version, invalid path).
 * Non-Jujutsu projects never probe for jj (jj-idea-po2d, #159).
 */
class JujutsuStartupActivity : ProjectActivity {
    private val log = Logger.getInstance(javaClass)

    override suspend fun execute(project: Project) {
        JujutsuUiEnabler.getInstance(project)

        // Wait for the repository cache to be populated before returning. IntelliJ activates VCS
        // (triggering annotation/diff providers) only after all ProjectActivity instances complete,
        // so this ensures jujutsuRepositoryFor() finds warm state rather than an empty map.
        // See NotifiableState.awaitLoad() for the ordering guarantee this relies on and what
        // would break it.
        project.stateModel.initialisedRepositories.awaitLoad()

        // Load project settings first — triggers migration of jjExecutablePath to app-level
        // settings. Must happen before the availability check reads from app settings.
        JujutsuSettings.getInstance(project)

        // Direct new users to the Working copy tool window (jj-idea-jqpe). Runs via its own
        // runLater, so it's queued behind JujutsuUiEnabler's own runLater (triggered above by
        // JujutsuUiEnabler.getInstance(project)), ensuring tool window availability is settled.
        WorkingCopySignpost.signpostIfNeeded(project)

        // Non-intrusive, once-per-install sponsor ask after sustained use (jj-idea-z1ld). Also
        // runs via its own runLater, queued behind the signpost's above.
        SponsorAsk.askIfNeeded(project)

        // Periodic auto-fetch (jj-idea-crik); a no-op unless enabled in settings.
        val autoFetch = AutoFetchService.getInstance(project)
        project.stateModel.initialisedRepositories.connectAndFireSync(autoFetch) { autoFetch.reconcile(it.values) }

        // Poll for external operations the file watcher can't see (jj-idea-j2vl); a no-op unless enabled.
        val opPoll = OpHeadPollService.getInstance(project)
        project.stateModel.initialisedRepositories.connectAndFireSync(opPoll) { opPoll.reconcile(it.values) }

        // Probe jj only once a Jujutsu root exists, so non-Jujutsu projects never run jj or see warnings.
        onFirstRepositories(project.stateModel.initialisedRepositories, project) { subscribeAvailability(project) }

        // Check user config per repo as repos become available
        project.stateModel.initialisedRepositories.connect(project) { roots ->
            roots.values.forEach { repo -> checkUserConfigForRepo(project, repo) }
        }
    }

    private fun subscribeAvailability(project: Project) {
        project.jjAvailabilityStatus.connectAndFireSync(project) { status ->
            log.info("jj availability status changed: $status")
            when (status) {
                is JjAvailabilityStatus.Checking -> {} // Initial state, wait for real result
                is JjAvailabilityStatus.Available -> {
                    JujutsuNotifications.clearAvailabilityNotification()
                    FeatureUpgradeNudge.nudgeIfNeeded(project, status)
                }

                else -> if (project.isJujutsu) JujutsuNotifications.notifyJjUnavailable(project, status)
            }
        }
    }

    private fun checkUserConfigForRepo(project: Project, repo: JujutsuRepository) = runInBackground {
        val checker = JjUserConfigChecker(repo)
        val config = checker.checkConfig()
        val name = repo.displayName
        log.info("User config check for $name: $config")

        if (!config.isComplete) {
            JujutsuNotifications.notifyUserConfigNeeded(project, repo.displayName)
        }
    }
}

/**
 * Runs [action] once, the first time [repositories] holds a non-empty map — immediately if it already
 * does, otherwise when roots are discovered later (jj init, VCS mapping added). Never runs for a project
 * that never gets a Jujutsu root.
 */
internal fun <K, V> onFirstRepositories(
    repositories: NotifiableState<Map<K, V>>,
    parent: Disposable,
    action: () -> Unit
) {
    val fired = AtomicBoolean(false)
    repositories.connectAndFireSync(parent) { roots ->
        if (roots.isNotEmpty() && fired.compareAndSet(false, true)) action()
    }
}
