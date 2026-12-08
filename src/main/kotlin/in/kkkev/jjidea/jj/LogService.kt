package `in`.kkkev.jjidea.jj

import com.intellij.openapi.vcs.FilePath

/**
 * Service for querying Jujutsu log and change information.
 * Encapsulates template generation, command execution, and parsing.
 * This interface allows future replacement with a native JJ library.
 */
interface LogService {
    /**
     * Get log entries with full metadata (author, committer, timestamps)
     * @param revset Revset to query (default: "all()")
     * @param filePaths Optional file paths to filter by
     * @param quiet If true, log a failure (e.g. an unresolvable revision) at INFO rather than WARN —
     * use when failure is an expected possibility, such as resolving a free-form user-typed revision
     * @return List of log entries with complete metadata
     */
    fun getLog(
        revset: Revset = Expression.ALL,
        filePaths: List<FilePath> = emptyList(),
        limit: Int? = null,
        quiet: Boolean = false
    ): Result<List<LogEntry>>

    /**
     * Get log entries with minimal metadata (no author/committer info)
     * More efficient when only basic commit info is needed.
     * @param revset Revset to query (default: "all()")
     * @param filePaths Optional file paths to filter by
     * @return List of log entries with basic metadata
     */
    fun getLogBasic(
        revset: Revset = Expression.ALL,
        filePaths: List<FilePath> = emptyList(),
        limit: Int? = null
    ): Result<List<LogEntry>>

    fun getLogAndFileStatuses(
        revset: Revset = Expression.ALL,
        filePath: FilePath,
        limit: Int? = null
    ): Result<List<FileRevision>>

    /**
     * Get file changes for a specific log entry.
     * @param logEntry log entry pointing to the revision whose file changes should be retrieved
     * @param filePath if specified, path of the single file change to get
     * @return List of file changes
     */
    fun getFileChanges(logEntry: LogEntry, filePath: FilePath? = null): Result<List<FileChange>>

    /**
     * Get file changes between two arbitrary content locators (e.g. a commit and the working copy).
     * @param from Content locator for the "before" side
     * @param to Content locator for the "after" side
     * @return List of file changes
     */
    fun getFileChangesBetween(from: ContentLocator, to: ContentLocator): Result<List<FileChange>>

    /**
     * Get all bookmarks in the repository
     * @return List of bookmarks with their associated change IDs
     */
    fun getBookmarks(): Result<List<BookmarkItem>>

    /**
     * Get all tags in the repository
     * @return List of tags with their associated change IDs
     */
    fun getTags(): Result<List<TagItem>>

    /**
     * Get the heads (commits with no children) of [revset] — the seed for
     * [in.kkkev.jjidea.ui.log.UnifiedJujutsuLogDataLoader]'s paged-loading frontier cursor. A single,
     * cheap, unrestricted query (independent of repo size) so the frontier's completeness invariant
     * — every branch has a guaranteed entry point — holds from the first page. See
     * docs/design/jj-idea-2c8k-paged-log-loading.md for the full mechanism.
     * @param revset Revset to compute heads of (default: "all()")
     * @param quiet If true, log a failure at INFO rather than WARN, as for [getLog]: set for a revset the user typed,
     *   where a half-typed one failing is expected
     * @return List of change IDs at the heads of [revset], in jj's own returned order
     */
    fun getLogHeads(revset: Revset = Expression.ALL, quiet: Boolean = false): Result<List<ChangeId>>

    /**
     * Get just the change ids matching [revset] — no other metadata. Used by [getLogHeads].
     * A failure carries jj's own error message (e.g. an invalid revset).
     * @param revset Revset to query (default: "all()")
     * @param quiet As for [getLogHeads]
     * @return List of change ids matching [revset], in jj's own returned order
     */
    fun getChangeIds(revset: Revset = Expression.ALL, quiet: Boolean = false): Result<List<ChangeId>>

    /**
     * Exact `empty` for each of [commitIds] in one `jj log` call - the expensive keyword the log template skips for
     * immutable merges (see [MergeEmptiness]). Fails if any id can't be resolved.
     */
    fun getEmptiness(commitIds: Collection<CommitId>): Result<Map<CommitId, Boolean>>

    /**
     * jj's elided-edge targets (jj-idea-5syz, GitHub #131): for each of [ids] that [scope] *excludes*, the nearest
     * ancestors that [scope] includes - the commits jj draws a `~ (elided revisions)` edge to. Ids [scope] includes,
     * or merely hasn't paged in yet, are absent; an excluded id with no included ancestor maps to an empty list.
     * Every excluded id in [ids] is answered, however many (one jj call per 64) - callers record an id as asked once
     * this returns, so one left out would keep its stub for good (jj-idea-p5pq).
     * A failure to resolve the scope (e.g. a `revsets.log` that can't be read) yields an empty success, so the
     * caller keeps today's NOT_LOADED stubs. Costs no jj call when [scope] is `all()`.
     */
    fun getElidedAncestors(scope: Revset, ids: Collection<ChangeId>): Result<Map<ChangeId, List<ChangeId>>>
}
