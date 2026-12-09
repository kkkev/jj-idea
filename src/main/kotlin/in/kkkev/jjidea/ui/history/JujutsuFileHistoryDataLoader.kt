package `in`.kkkev.jjidea.ui.history

import com.intellij.openapi.vcs.FilePath
import `in`.kkkev.jjidea.jj.Expression
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.RepositoryHealth
import `in`.kkkev.jjidea.jj.classifyRepositoryFailure
import `in`.kkkev.jjidea.settings.JujutsuSettings
import `in`.kkkev.jjidea.ui.common.BackgroundDataLoader
import `in`.kkkev.jjidea.ui.common.CommitTablePanel
import `in`.kkkev.jjidea.ui.services.JujutsuNotifications

/**
 * Loads file history data in the background and updates the table model on EDT.
 *
 * Simplified version of UnifiedJujutsuLogDataLoader for single-file history.
 * No graph building since file history doesn't show the commit graph.
 */
class JujutsuFileHistoryDataLoader(
    private val repo: JujutsuRepository,
    private val filePath: FilePath,
    private val panel: CommitTablePanel<Data>
) : BackgroundDataLoader(repo.project, "Loading file history") {
    data class Data(val entries: List<LogEntry>, val limit: Int?)

    override fun load() {
        var entries: List<LogEntry> = emptyList()
        var limit: Int? = null

        executeInBackground(
            run = { indicator ->
                indicator.text = "Loading history for ${filePath.name}..."
                indicator.isIndeterminate = false

                limit = fileHistoryLimitFor(repo)
                entries = loadFileHistoryEntries(repo, filePath, limit)
                log.info("Loaded ${entries.size} history entries for ${filePath.name}")
            },
            onSuccess = {
                panel.onDataLoaded(Data(entries, limit))
                log.info("Updated with ${entries.size} history entries")
            },
            onError = { e ->
                // jj-idea-27b4: a stale workspace used to fall through to the default onError
                // (a bare log.warn), leaving the history tab silently empty. Offer the same
                // remedy every other action does, with retry re-running this load.
                val health = classifyRepositoryFailure(e.message.orEmpty())
                if (health is RepositoryHealth.Stale) {
                    JujutsuNotifications.notifyWorkingCopyUnavailable(repo.project, repo, health) { load() }
                } else {
                    log.warn("Background task failed: ${e.message}", e)
                }
            }
        )
    }

    override fun refresh() {
        log.info("Refreshing file history for ${filePath.name}")
        load()
    }
}

internal fun fileHistoryLimitFor(repo: JujutsuRepository): Int? =
    repo.project.getService(JujutsuSettings::class.java)
        ?.logChangeLimit(repo)
        ?.takeIf { it > 0 }

internal fun loadFileHistoryEntries(
    repo: JujutsuRepository,
    filePath: FilePath,
    limit: Int?
): List<LogEntry> =
    repo.logService
        .getLog(Expression.ALL_ANCESTORS, listOf(filePath), limit = limit)
        .getOrThrow()
