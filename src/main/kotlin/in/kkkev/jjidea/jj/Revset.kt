package `in`.kkkev.jjidea.jj

import `in`.kkkev.jjidea.JujutsuBundle

sealed interface Revset {
    /** Omit `-r` flag entirely, letting jj use its `revsets.log` config. */
    data object Default : Revset
}

/**
 * Revset pointing to a single revision, which could be a [Ref] or any expression that resolves to a single revision.
 */
sealed interface Revision : Revset {
    val parent get() = RevisionExpression("$this-")
    val short: String get() = toString()
}

/**
 * Reference to a single revision, e.g. a bookmark or tag.
 */
sealed interface Ref : Revision

/**
 * A strongly-typed bookmark name, used as a [Ref] in revsets and passed to `jj bookmark` commands.
 * This is the key / identifier for a bookmark. For the richer status representation
 * (tracked/deleted/conflict/ahead/behind) obtained from `jj log`, use [Bookmark].
 */
@JvmInline
value class BookmarkName(val name: String) : Ref {
    override fun toString() = name

    val isRemote get() = '@' in name
    val localName get() = name.substringBefore('@')
    val remote get() = name.substringAfter('@', "")
}

/**
 * A bookmark with its full status, as parsed from `jj log` or `jj bookmark list`.
 * Not a [Ref] — use [name] when a revision reference is needed.
 */
data class Bookmark(
    val name: BookmarkName,
    val tracked: Boolean = true,
    val deleted: Boolean = false,
    val conflict: Boolean = false,
    val aheadCount: Int = 0,
    val behindCount: Int = 0
) {
    /**
     * Convenience factory for construction sites that have a raw name string.
     * Defined as a companion [invoke] rather than a secondary constructor to avoid
     * a JVM platform-declaration clash with the primary constructor once [BookmarkName]
     * is erased to [String] as an inline value class.
     */
    companion object {
        operator fun invoke(
            name: String,
            tracked: Boolean = true,
            deleted: Boolean = false,
            conflict: Boolean = false,
            aheadCount: Int = 0,
            behindCount: Int = 0
        ) = Bookmark(BookmarkName(name), tracked, deleted, conflict, aheadCount, behindCount)
    }

    override fun toString() = name.name

    val isRemote get() = name.isRemote
    val localName get() = name.localName
    val remote get() = name.remote
    val isDiverged get() = aheadCount > 0 && behindCount > 0
}

/**
 * A group of bookmarks sharing the same [localName], e.g. `master` (local) + `master@origin` + `master@github`.
 * Used for collapsed display: `master (@origin, @github)`.
 */
data class BookmarkGroup(val localName: String, val local: Bookmark?, val remotes: List<Bookmark>) {
    val tracked get() = local != null || remotes.any { it.tracked }
}

fun List<Bookmark>.grouped(): List<BookmarkGroup> =
    groupBy { it.localName }.map { (localName, bookmarks) ->
        BookmarkGroup(
            localName,
            local = bookmarks.find { !it.isRemote },
            remotes = bookmarks.filter { it.isRemote }
        )
    }

/**
 * The remote-tracking entries (e.g. `main@origin`, `main@github`) sharing [localName], each
 * carrying tracking state specific to its own remote — unlike a local [Bookmark]'s own
 * [Bookmark.aheadCount]/[Bookmark.behindCount], which (in a colocated repo) is always relative to
 * every remote the bookmark tracks, including the automatic `@git` backing-store remote.
 */
fun List<Bookmark>.remoteEntriesFor(localName: String): List<Bookmark> =
    filter { it.isRemote && it.localName == localName }

/**
 * `git` is not a peer remote: it's jj's own view of a colocated repo's local Git refs (`jj git
 * remote add git ...` fails with "reserved for local Git repository"), so it must be excluded
 * wherever remotes are enumerated for display or aggregation — see
 * [in.kkkev.jjidea.ui.log.bookmarks.buildBookmarkTree] (jj-idea-j0zv, GitHub #48) and
 * [withDivergenceFrom] below.
 */
const val GIT_PSEUDO_REMOTE = "git"

/**
 * Derives this local bookmark's own ahead/behind divergence from its tracked remote-tracking
 * rows (jj-idea-we1n, GitHub #110) — [Bookmark.aheadCount]/[Bookmark.behindCount] as parsed from
 * `jj bookmark list` are always 0/0 for a local ref (`bookmarkListTemplate` can't ask jj's
 * `tracking_ahead_count`/`tracking_behind_count` keywords about a local ref directly — they error
 * "Not a tracked remote ref" — so it only ever populates them for remote rows).
 *
 * jj reports those counts from the *remote's* own perspective (confirmed against `jj bookmark
 * list`'s own text, e.g. `@origin (behind by 1 commits)` for a local bookmark that is 1 commit
 * ahead), so the local bookmark's ahead/behind are the remote row's counts **swapped**.
 *
 * [remotes] should be every entry sharing this bookmark's [Bookmark.localName]; entries that are
 * themselves local, untracked, or the [GIT_PSEUDO_REMOTE] pseudo-remote are ignored. With more
 * than one real tracked remote, this takes the max ahead and max behind across them rather than
 * summing — summing would double-count the same local commits when multiple remotes are behind
 * by an overlapping range. That collapses distinct per-remote divergence into one number; a
 * per-remote notation (e.g. `master @origin1 ↑2 @origin2 ↑5`) is tracked separately as a
 * follow-up and out of scope here. Returns this bookmark unchanged if it is itself remote, or if
 * there is no tracked non-git remote to derive from.
 */
fun Bookmark.withDivergenceFrom(remotes: List<Bookmark>): Bookmark {
    if (isRemote) return this
    val tracked = remotes.filter { it.isRemote && it.remote != GIT_PSEUDO_REMOTE && it.tracked }
    if (tracked.isEmpty()) return this
    return copy(aheadCount = tracked.maxOf { it.behindCount }, behindCount = tracked.maxOf { it.aheadCount })
}

/**
 * Local bookmark names present only as a pending-deletion row: `jj bookmark delete foo` leaves
 * `foo`'s local ref absent (no target) while `foo@origin` still exists, so `bookmarkListTemplate`
 * parses it as `Bookmark(deleted = true)` with no matching target commit. See
 * [zeroedIfLocalDeleted] for what this is used to correct.
 */
fun List<Bookmark>.deletedLocalNames(): Set<String> =
    filterTo(mutableSetOf()) { it.deleted && !it.isRemote }.mapTo(mutableSetOf()) { it.localName }

/**
 * Zeroes the tracking counts jj reports for a remote-tracking row whose local side is absent
 * (jj-idea-lc43, GitHub #110): with no local `foo` to measure from, jj's `tracking_ahead_count`
 * for `foo@origin` is the distance from the *absent* local to the repo root — a huge number with
 * no relation to real divergence — rather than erroring or reporting 0. Returns this bookmark
 * unchanged unless it is itself a remote row whose [Bookmark.localName] is in [deletedLocalNames].
 */
fun Bookmark.zeroedIfLocalDeleted(deletedLocalNames: Set<String>): Bookmark =
    if (isRemote && localName in deletedLocalNames) copy(aheadCount = 0, behindCount = 0) else this

@JvmInline
value class Remote(val name: String) {
    override fun toString() = name
}

@JvmInline
value class Tag(val name: String) : Ref {
    override fun toString() = name
}

@JvmInline
value class Expression(val value: String) : Revset {
    override fun toString() = value

    companion object {
        val ALL = Expression("all()")

        /**
         * All visible commits and their ancestors. Equivalent to [ALL] when
         * every ancestor of a visible commit is also visible, while still
         * traversing full file history on backends with lazy or external
         * ancestry.
         */
        val ALL_ANCESTORS = Expression("::all()")
    }
}

/**
 * An expression that points to a single revision
 */
@JvmInline
value class RevisionExpression(val value: String) : Revision {
    override fun toString() = value
}

object WorkingCopy : Ref, ContentLocator {
    override fun toString() = REF
    override val title = JujutsuBundle.message("diff.label.current")
    override val full = REF
    override val short = REF

    const val REF = "@"
}

/**
 * Identifier that can be used to identify content within the repository. Includes individual revisions and locators
 * from which content can be constructed.
 */
sealed interface ContentLocator : Shortenable {
    /**
     * Title to give to editors etc. that display content behind this locator.
     */
    val title: String

    object Empty : ContentLocator {
        override val title = JujutsuBundle.message("diff.label.empty")
        override val full = ""
        override val short = ""
    }
}

/**
 * Signals that content should be obtained by reverse-applying `jj diff --git -r [childRevision]`
 * to the file content at [childRevision], reconstructing the auto-merged parent tree content.
 *
 * Used when [childRevision] is a merge commit (working copy or historical), where
 * `jj file show -r <firstParent>` would give only the first parent's content rather than
 * the auto-merged tree that jj actually diffs against.
 */
data class MergeParentOf(val childRevision: Revision) : ContentLocator {
    override fun toString() = "MergeParent($childRevision)"
    override val title get() = JujutsuBundle.message("diff.label.merged.parents", childRevision.short)
    override val full get() = title
    override val short = title
}

data class RefAtCommit(val commitId: CommitId, val ref: Ref)

/** How to select source revisions for `jj rebase`. */
enum class RebaseSourceMode(val flag: String) {
    /** Rebase only the specified revisions; descendants stay in place. */
    REVISION("-r"),

    /** Rebase the revision and all its descendants. */
    SOURCE("-s"),

    /** Rebase the entire branch containing the revision. */
    BRANCH("-b")
}

/**
 * Parses [in.kkkev.jjidea.settings.JujutsuSettingsState.dragRebaseSourceMode]'s stored enum name
 * back to a [RebaseSourceMode] (jj-idea-j8ij), falling back to [RebaseSourceMode.REVISION] for an
 * unrecognised or stale value - the same fallback-on-unrecognised idiom
 * `GitPushDialog.parsePushScope` uses for `defaultPushScope`.
 */
fun parseRebaseSourceMode(value: String): RebaseSourceMode =
    RebaseSourceMode.entries.find { it.name == value } ?: RebaseSourceMode.REVISION

/** Where to place rebased revisions. */
enum class RebaseDestinationMode(val flag: String) {
    /** Standard rebase: become children of the destination. */
    ONTO("--onto"),

    /** Insert after the destination, before its current children. */
    INSERT_AFTER("-A"),

    /** Insert before the destination, after its parents. */
    INSERT_BEFORE("-B")
}
