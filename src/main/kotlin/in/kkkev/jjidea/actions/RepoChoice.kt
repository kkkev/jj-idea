package `in`.kkkev.jjidea.actions

import com.intellij.openapi.actionSystem.AnActionEvent
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.jj.JujutsuRepository
import `in`.kkkev.jjidea.vcs.initialisedJujutsuRepositories

/**
 * Which repository an action that has no obvious target acts on: the context's, else the project's
 * only one, else none. Never "the first one" - in a multi-repository project that silently acts on
 * the wrong repo.
 */
internal sealed interface RepoChoice {
    data class Chosen(val repo: JujutsuRepository) : RepoChoice

    /** No jj repository in the project. */
    data object None : RepoChoice

    /** Several repositories and nothing in the context says which. */
    data object Ambiguous : RepoChoice
}

internal fun chooseRepo(contextRepo: JujutsuRepository?, all: Collection<JujutsuRepository>): RepoChoice = when {
    contextRepo != null -> RepoChoice.Chosen(contextRepo)
    all.isEmpty() -> RepoChoice.None
    all.size == 1 -> RepoChoice.Chosen(all.single())
    else -> RepoChoice.Ambiguous
}

/**
 * The repository this event is about, from the most to the least specific signal: the focused log
 * row, the log selection (when it agrees on one repo), the selected files (likewise), then the
 * focused editor file. `null` when none of those say.
 */
internal val AnActionEvent.contextRepo: JujutsuRepository?
    get() = logEntry?.repo ?: logEntries.uniqueRepo ?: singleRepoForFiles ?: repoForFile

/** [contextRepo], falling back to the project's only repository; see [RepoChoice]. */
internal fun AnActionEvent.repoChoice(): RepoChoice {
    val project = project ?: return RepoChoice.None
    return chooseRepo(contextRepo, project.initialisedJujutsuRepositories)
}

/** Disabled-action hint for a choice that isn't [RepoChoice.Chosen]; `null` when it is. */
internal fun RepoChoice.unavailableReason(): String? = when (this) {
    is RepoChoice.Chosen -> null
    RepoChoice.None -> JujutsuBundle.message("action.repo.none")
    RepoChoice.Ambiguous -> JujutsuBundle.message("action.repo.ambiguous")
}
