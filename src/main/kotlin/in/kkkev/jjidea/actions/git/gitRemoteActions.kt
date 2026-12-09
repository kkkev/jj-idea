package `in`.kkkev.jjidea.actions.git

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.actions.logEntries
import `in`.kkkev.jjidea.actions.uniqueRepo
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.ui.services.JujutsuNotifications
import `in`.kkkev.jjidea.util.runInBackground
import `in`.kkkev.jjidea.util.runLater
import `in`.kkkev.jjidea.vcs.initialisedJujutsuRepositories

private val log = Logger.getInstance("in.kkkev.jjidea.actions.git.gitRemoteActions")

internal fun noRemoteNotification(project: Project) =
    JujutsuNotifications.notify(
        project,
        JujutsuBundle.message("action.git.no.remote.title"),
        JujutsuBundle.message("action.git.no.remote.message"),
        NotificationType.WARNING
    )

internal fun performFetch(spec: GitFetchDialog.GitFetchSpec, project: Project) {
    spec.repos.forEach { repo ->
        val remoteLabel = when {
            spec.allRemotes -> JujutsuBundle.message("action.git.fetch.remote.all")
            spec.remote != null -> spec.remote.name
            else -> repo.gitRemotes.firstOrNull()?.name ?: repo.displayName
        }.let { label -> repoLabel(project, repo)?.takeIf { it != label }?.let { "$label ($it)" } ?: label }
        repo.createCommand { gitFetch(spec.remote, spec.allRemotes) }
            .onSuccess {
                FetchTimes.record(directory.path, fetchedRemoteNames(spec.remote, spec.allRemotes))
                invalidate(vfsChanged = true)
                log.info("Fetched for $displayName")
            }
            .onFailure { tellUser("action.git.fetch.error") }
            .executeWithProgress(project, JujutsuBundle.message("progress.git.fetch", remoteLabel))
    }
}

/**
 * Which repositories (and, for Push, which revision) a registered Fetch/Push acts on.
 *
 * Invoked from a context menu with a single-repo log selection, the action is scoped to that selection's repo, and a
 * single selected change also scopes the default push to that change's ancestry (`-r`, [revision]). Everywhere else
 * (toolbar, VCS menu, keymap - or an ambiguous cross-repo selection) it covers [all] repos, unscoped.
 */
internal data class RemoteActionScope(val repos: List<JujutsuRepository>, val revision: Revision?)

internal fun remoteActionScope(all: Collection<JujutsuRepository>, entries: List<LogEntry>, fromContextMenu: Boolean) =
    entries.uniqueRepo.takeIf { fromContextMenu }
        // A multi-selection leaves revision null, same as no selection: -r only scopes a single commit's ancestry.
        ?.let { repo -> RemoteActionScope(listOf(repo), entries.singleOrNull()?.id) }
        ?: RemoteActionScope(all.toList(), revision = null)

/**
 * True when Fetch/Push can't do anything: remotes have loaded and none of [repos] has one. While the cache is still
 * cold ([remotesLoaded] false) the actions stay enabled rather than flash disabled. Reads only cached state, so it's
 * safe from `update()` (see [JujutsuRepository.cachedGitRemotes]).
 */
internal fun noRemotesToUse(repos: List<JujutsuRepository>, remotesLoaded: Boolean): Boolean =
    repos.all { it.cachedGitRemotes.isEmpty() } && remotesLoaded

/** Why Fetch/Push is disabled for [repos] (see [noRemotesToUse]); names the repo when there's exactly one. */
internal fun noRemotesReason(repos: List<JujutsuRepository>): String =
    repos.singleOrNull()
        ?.let { JujutsuBundle.message("action.git.no.remote.disabled.repo", it.displayName) }
        ?: JujutsuBundle.message("action.git.no.remote.disabled")

/** Scope + availability for the registered Fetch/Push `update()`: null when enabled, else the reason. */
internal fun remoteActionUnavailableReason(project: Project, e: AnActionEvent): String? {
    val repos = remoteActionScope(project.initialisedJujutsuRepositories, e.logEntries, e.isFromContextMenu).repos
    val unavailable = repos.isNotEmpty() && noRemotesToUse(repos, project.stateModel.gitRemotes.hasLoaded)
    return noRemotesReason(repos).takeIf { unavailable }
}

/** The repo's name when the project has several repos (so a push/fetch says which one it hits), else null. */
internal fun repoLabel(project: Project, repo: JujutsuRepository): String? =
    repo.displayName.takeIf { project.initialisedJujutsuRepositories.size > 1 }

/**
 * The targets for the push dialog's "create bookmark(s) for change(s)" scope
 * (GitHub #65, jj-idea-fmzr/jj-idea-ikof): one entry per selected log commit. When nothing is
 * selected, falls back to a single-element list: `@`, or `@-` if `@` is empty — satisfying both
 * documented `jj git push --change` workflows (`jj commit; push --change @-` and
 * `describe; push --change @; new`) without the user having to think about it. `jj git push`
 * natively supports repeating `--change` for several revisions in one push (verified against jj
 * 0.44), so a multi-selection pushes all of it in one dialog confirmation.
 */
internal fun changeTargetsFor(repo: JujutsuRepository, entries: List<LogEntry>): List<Revision> =
    entries.map { it.id }.ifEmpty {
        listOf(if (repo.workingCopy.resolveEmpty()) WorkingCopy.parent else WorkingCopy)
    }

/**
 * Runs a dry-run push to detect new remote bookmarks and non-fast-forward bookmark moves, then
 * shows a confirmation dialog if needed before performing the actual push. Called on EDT.
 *
 * - New/untracked bookmarks: jj refuses to create them on the remote without being tracked first
 *   (as an `Error` when a specific bookmark is targeted, or a `Warning` with the bookmark silently
 *   skipped for the default/tracking-bookmarks scope) → warn, then track and retry on confirmation.
 * - Tracked bookmarks moved backwards or sideways: jj reports direction in dry-run stderr → warn.
 * - Forward-moving or `--all` (which creates new remote bookmarks unconditionally): proceed silently.
 */
fun checkAndPush(spec: GitPushDialog.GitPushSpec, project: Project, revision: Revision? = null) {
    runInBackground {
        val dryRun = spec.repo.commandExecutor.gitPush(
            remote = spec.remote,
            bookmark = spec.bookmark,
            allBookmarks = spec.allBookmarks,
            changeRevisions = spec.changeRevisions,
            revision = revision,
            dryRun = true
        )

        val newBookmarks = parseRefusedNewBookmarks(dryRun.stderr)
        if (newBookmarks.isNotEmpty()) {
            runLater {
                if (confirmUntrackedPush(project, newBookmarks.map { it.localName })) {
                    trackAndPush(spec, project, revision, newBookmarks)
                }
            }
            return@runInBackground
        }

        if (dryRun !is CommandExecutor.CommandResult.Success) {
            runLater { dryRun.tellUser(project, "action.git.push.error") }
            return@runInBackground
        }

        // jj writes the plan to stderr today; read both so a stream change can't silently drop it.
        val plan = dryRun.stderr + "\n" + dryRun.stdout
        val forcePushBookmarks = parseForcePushBookmarks(plan)
        val deletedBookmarks = parseDeletedBookmarks(plan)

        runLater {
            if ((forcePushBookmarks.isEmpty() && deletedBookmarks.isEmpty()) ||
                confirmPush(project, forcePushBookmarks, deletedBookmarks)
            ) {
                performPush(spec, project, revision)
            }
        }
    }
}

/**
 * Tracks the new remote bookmarks in a single command (they all share the same remote, since
 * they came from one push's dry-run), then performs the push. Called off EDT.
 */
private fun trackAndPush(
    spec: GitPushDialog.GitPushSpec,
    project: Project,
    revision: Revision?,
    newBookmarks: List<BookmarkName>
) {
    runInBackground {
        val result = spec.repo.commandExecutor.bookmarkTrack(newBookmarks)
        if (result !is CommandExecutor.CommandResult.Success) {
            runLater { result.tellUser(project, "action.git.push.error") }
            return@runInBackground
        }
        performPush(spec, project, revision)
    }
}

private fun performPush(spec: GitPushDialog.GitPushSpec, project: Project, revision: Revision?) {
    spec.repo.createCommand {
        gitPush(
            spec.remote,
            spec.bookmark,
            spec.allBookmarks,
            changeRevisions = spec.changeRevisions,
            revision = revision
        )
    }
        .onSuccessResult {
            spec.repo.invalidate()
            log.info("Pushed for ${spec.repo.displayName}")
            JujutsuNotifications.notify(
                project,
                JujutsuBundle.message("action.git.push.success.title"),
                pushSuccessMessage(result.stdout, result.stderr),
                NotificationType.INFORMATION
            )
        }
        .onFailure { tellUser("action.git.push.error") }
        .executeWithProgress(
            project,
            repoLabel(project, spec.repo)?.let { JujutsuBundle.message("progress.git.push.repo", it) }
                ?: JujutsuBundle.message("progress.git.push")
        )
}

// jj writes "Nothing changed." (and similar no-op notices) to stderr even on a successful
// (exit 0) push, so a blank-stdout success must fall back to stderr before the generic default -
// otherwise a no-op push reports "Push complete" (jj-idea-idm0).
internal fun pushSuccessMessage(stdout: String, stderr: String): String =
    stdout.ifBlank { stderr }.ifBlank { JujutsuBundle.message("action.git.push.success.message.default") }

// jj outputs "Error: Refusing to create new remote bookmark X@Y" (specific bookmark, exit 1) or
// "Warning: Refusing to create new remote bookmark X@Y" (default scope, exit 0, bookmark silently
// skipped) when a bookmark doesn't yet exist on the remote and isn't tracked.
private val REFUSING_NEW_BOOKMARK_MARKER = Regex("""Refusing to create new remote bookmark (\S+)""")

/** Parses dry-run stderr for bookmarks jj refused to push because they aren't tracked yet. */
internal fun parseRefusedNewBookmarks(stderr: String): List<BookmarkName> =
    stderr.lines()
        .mapNotNull { REFUSING_NEW_BOOKMARK_MARKER.find(it)?.groupValues?.get(1) }
        .map { BookmarkName(it) }

/** Parses dry-run output for non-fast-forward bookmark/tag moves, returning their names. */
internal fun parseForcePushBookmarks(output: String): List<String> =
    parsePushPlan(output).filter { it.needsForce }.map { it.name }

/** Parses dry-run output for pending deletions, returning the bookmark/tag names. */
internal fun parseDeletedBookmarks(output: String): List<String> =
    parsePushPlan(output).filter { it.kind == PushAction.Kind.DELETE }.map { it.name }

private fun confirmUntrackedPush(project: Project, bookmarkNames: List<String>): Boolean {
    val list = bookmarkNames.joinToString("\n") { "  • $it" }
    return Messages.showYesNoDialog(
        project,
        JujutsuBundle.message("action.git.push.untracked.message", list),
        JujutsuBundle.message("action.git.push.sideways.title"),
        JujutsuBundle.message("action.git.push.sideways.push"),
        JujutsuBundle.message("action.git.push.sideways.cancel"),
        Messages.getWarningIcon()
    ) == Messages.YES
}

private fun confirmPush(project: Project, forcePushBookmarks: List<String>, deletedBookmarks: List<String>): Boolean {
    val parts = buildList {
        if (forcePushBookmarks.isNotEmpty()) {
            val list = forcePushBookmarks.joinToString("\n") { "  • $it" }
            add(JujutsuBundle.message("action.git.push.confirm.force.message", list))
        }
        if (deletedBookmarks.isNotEmpty()) {
            val list = deletedBookmarks.joinToString("\n") { "  • $it" }
            add(JujutsuBundle.message("action.git.push.confirm.delete.message", list))
        }
    }
    return Messages.showYesNoDialog(
        project,
        parts.joinToString("\n\n"),
        JujutsuBundle.message("action.git.push.sideways.title"),
        JujutsuBundle.message("action.git.push.sideways.push"),
        JujutsuBundle.message("action.git.push.sideways.cancel"),
        Messages.getWarningIcon()
    ) == Messages.YES
}
