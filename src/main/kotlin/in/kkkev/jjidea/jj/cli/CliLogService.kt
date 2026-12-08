package `in`.kkkev.jjidea.jj.cli

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsException
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.util.measurePerf
import `in`.kkkev.jjidea.util.splitByComma
import `in`.kkkev.jjidea.vcs.getChildPath
import kotlinx.datetime.Instant
import org.jetbrains.annotations.TestOnly
import java.io.File
import java.util.concurrent.ConcurrentHashMap

interface LogSpec<T> {
    val spec: String
    val count: Int

    fun take(input: Iterator<String>): T
}

abstract class SingleField<T>(
    private val fieldName: String
) : LogSpec<T> {
    override val spec get() = "$fieldName ++ \"\\0\""
    override val count get() = 1

    abstract fun parse(input: String): T

    override fun take(input: Iterator<String>) = parse(input.next())
}

// TODO Need a way to ensure that only single fields are terminated
interface MultipleFields<T> : LogSpec<T> {
    val fields: Array<out LogSpec<*>>
    override val spec get() = fields.joinToString(" ++ ") { it.spec }
    override val count get() = fields.sumOf { it.count }
}

abstract class LogTemplate<T>(
    override vararg val fields: LogSpec<*>
) : MultipleFields<T>

fun <T> logTemplate(
    vararg fields: LogSpec<*>,
    taker: (Iterator<String>) -> T
) = object : LogTemplate<T>(*fields) {
    override fun take(input: Iterator<String>) = taker(input)
}

/**
 * CLI-based implementation of JujutsuLogService.
 * Centralizes all template generation and parsing logic.
 */
class CliLogService(private val repo: JujutsuRepository) : LogService {
    private val log = Logger.getInstance(javaClass)

    private val executor = repo.commandExecutor
    val logTemplates = LogTemplates()

    override fun getLog(revset: Revset, filePaths: List<FilePath>, limit: Int?, quiet: Boolean) =
        if (supportsPushedAncestor()) {
            getLog(
                logTemplates.fullLogTemplate,
                revset,
                filePaths,
                limit,
                quiet,
                fallbackTemplate = logTemplates.fullLogTemplateWithoutPushedAncestor
            )
        } else {
            getLog(logTemplates.fullLogTemplateWithoutPushedAncestor, revset, filePaths, limit, quiet)
        }

    override fun getLogBasic(revset: Revset, filePaths: List<FilePath>, limit: Int?) =
        if (supportsPushedAncestor()) {
            getLog(
                logTemplates.basicLogTemplate,
                revset,
                filePaths,
                limit,
                fallbackTemplate = logTemplates.basicLogTemplateWithoutPushedAncestor
            )
        } else {
            getLog(logTemplates.basicLogTemplateWithoutPushedAncestor, revset, filePaths, limit)
        }

    private fun supportsPushedAncestor() = repo.directory.path !in pushedAncestorUnsupported
    private fun markPushedAncestorUnsupported() {
        if (pushedAncestorUnsupported.add(repo.directory.path)) {
            log.warn(
                "jj backend for ${repo.directory.path} cannot evaluate one of the pushed-ancestor / " +
                    "dangling-head revsets (descendants(::remote_bookmarks()) / " +
                    "heads(all()) ~ (bookmarks() | remote_bookmarks())); falling back to a reduced " +
                    "log template for the rest of this session."
            )
        }
    }

    override fun getLogAndFileStatuses(revset: Revset, filePath: FilePath, limit: Int?) =
        if (supportsPushedAncestor()) {
            val fallbackTemplate = logTemplates.fileStatusesFor(
                filePath,
                logTemplates.fullLogTemplateWithoutPushedAncestor
            )
            getLog(
                logTemplates.fileStatusesFor(filePath, logTemplates.fullLogTemplate),
                revset,
                listOf(filePath),
                limit,
                fallbackTemplate = fallbackTemplate
            )
        } else {
            getLog(
                logTemplates.fileStatusesFor(filePath, logTemplates.fullLogTemplateWithoutPushedAncestor),
                revset,
                listOf(filePath),
                limit
            )
        }

    override fun getLogHeads(revset: Revset, quiet: Boolean): Result<List<ChangeId>> {
        // Revset.Default means "omit -r, let jj's own revsets.log config decide" - there's no
        // revset syntax to wrap an *implicit* default in heads(...), only an explicit one.
        // Callers needing the frontier-cursor's heads seed must resolve to a concrete revset
        // first (see UnifiedJujutsuLogDataLoader) and treat Default as the "can't page" case.
        if (revset == Revset.Default) {
            return Result.failure(VcsException("getLogHeads requires an explicit revset, not the default"))
        }
        return getChangeIds(Expression("heads($revset)"), quiet)
    }

    override fun getChangeIds(revset: Revset, quiet: Boolean): Result<List<ChangeId>> = getLog(
        logTemplates.changeIdOnlyTemplate,
        revset,
        quiet = quiet
    )

    override fun getEmptiness(commitIds: Collection<CommitId>): Result<Map<CommitId, Boolean>> {
        if (commitIds.isEmpty()) return Result.success(emptyMap())
        // Plain commit ids (not present()): every id came from a loaded entry, so a missing one is a bug and
        // jj's own error is the right outcome (see MergeEmptiness).
        val revset = Expression(commitIds.joinToString(" | ") { it.full })
        return getLog(logTemplates.commitIdEmptyTemplate, revset).map { rows -> rows.toMap() }
    }

    override fun getElidedAncestors(scope: Revset, ids: Collection<ChangeId>): Result<Map<ChangeId, List<ChangeId>>> {
        if (ids.isEmpty()) return Result.success(emptyMap())
        val resolved = resolveScope(scope) ?: return Result.success(emptyMap())
        if (resolved == "all()" || resolved == "::") return Result.success(emptyMap())
        val distinct = ids.distinct()
        // One view for every query below (jj-idea-dpdd): a fetch or snapshot landing between the classify call and a
        // bridge call must not give edges from two different repo states. Unpinned if the op log can't be read.
        val operation = currentOperation()
        // Step 1: which parents does the scope actually exclude (vs. just not paged in yet)?
        val excluded = LinkedHashSet<ChangeId>()
        for (chunk in distinct.chunked(CLASSIFY_CHUNK)) {
            val revset = Expression("(${chunk.joinToString(" | ") { "present($it)" }}) ~ ($resolved)")
            excluded += getLog(logTemplates.changeIdOnlyTemplate, revset, quiet = true, atOperation = operation)
                .getOrElse { return Result.failure(it) }
        }
        if (excluded.isEmpty()) return Result.success(emptyMap())
        // Step 2: each excluded id's nearest in-scope ancestors, BRIDGE_CHUNK per jj call so a wide page can't make one
        // huge call. Every excluded id is answered: the loader records an id as asked once this returns, so one left
        // out here would keep its stub for good (jj-idea-p5pq).
        val result = LinkedHashMap<ChangeId, List<ChangeId>>()
        for (chunk in excluded.chunked(BRIDGE_CHUNK)) {
            val heads = chunk.map { "heads(($resolved) & ::present($it))" }
            val marker = logTemplates.stringField(
                chunk.indices.joinToString(" ++ ") { i ->
                    """if(self.contained_in(${quoteRevsetString(heads[i])}), "$i,", "")"""
                }
            )
            val template = logTemplate(logTemplates.changeId, marker) {
                logTemplates.changeId.take(it) to
                    marker.take(it)
            }
            val rows = getLog(template, Expression(heads.joinToString(" | ")), quiet = true, atOperation = operation)
                .getOrElse { return Result.failure(it) }
            val byIndex = HashMap<Int, MutableList<ChangeId>>()
            for ((target, indices) in rows) {
                indices.split(',').mapNotNull { it.toIntOrNull() }.forEach {
                    byIndex.getOrPut(it) { ArrayList() } +=
                        target
                }
            }
            chunk.forEachIndexed { i, id -> result[id] = byIndex[i].orEmpty() }
        }
        return Result.success(result)
    }

    /** The repo's current operation id, or null when the op log can't be read (callers then read unpinned). */
    private fun currentOperation(): OperationId? =
        (executor.opLog(1, "id") as? CommandExecutor.CommandResult.Success)
            ?.stdout?.trim()?.takeIf { it.isNotEmpty() }?.let(::OperationId)

    /** [scope] as revset text; [Revset.Default] is jj's `revsets.log` config, or null when that can't be read. */
    private fun resolveScope(scope: Revset): String? = when (scope) {
        Revset.Default -> (executor.configGet("revsets.log") as? CommandExecutor.CommandResult.Success)
            ?.stdout?.trim()?.takeIf { it.isNotEmpty() }
        else -> scope.toString()
    }

    override fun getBookmarks() = getRefs("bookmark", logTemplates.bookmarkListTemplate) {
        executor.bookmarkList(it)
    }

    override fun getTags() = getRefs("tag", logTemplates.tagListTemplate) {
        executor.tagList(it)
    }

    private fun <T> getRefs(
        noun: String,
        template: LogTemplate<T?>,
        list: (String) -> CommandExecutor.CommandResult
    ): Result<List<T>> {
        log.debug("Getting ${noun}s")
        val result = list(template.spec)
        return if (result is CommandExecutor.CommandResult.Success) {
            toResult("Failed to parse ${noun}s") {
                parse(template, result.stdout).filterNotNull()
            }
        } else {
            log.warn("${noun.replaceFirstChar { it.uppercase() }} list command failed: ${result.stderr}")
            Result.failure(VcsException("Error from jj $noun list: " + result.stderr))
        }
    }

    private fun <T> toResult(failureMessage: String, block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: Exception) {
        log.warn("$failureMessage: ${e.message}")
        Result.failure(e)
    }

    override fun getFileChanges(logEntry: LogEntry, filePath: FilePath?): Result<List<FileChange>> {
        // Read by commit id: a hidden commit shares its change id with the visible one (jj-idea-wiz0).
        val target = logEntry.readRevision
        log.debug("Getting file changes for: $target")

        val result = executor.diffSummary(target, filePath)

        return if (result is CommandExecutor.CommandResult.Success) {
            toResult("Failed to parse file changes") {
                parseFileChanges(result.stdout, logEntry.contentLocator, logEntry.parentContentLocator).also {
                    log.debug("Parsed ${it.size} file changes")
                }
            }
        } else {
            Result.failure(Exception("Diff summary command failed: ${result.stderr}"))
        }
    }

    override fun getFileChangesBetween(from: ContentLocator, to: ContentLocator): Result<List<FileChange>> {
        log.debug("Getting file changes between: $from and $to")

        val result = executor.diffSummaryBetween(from, to)

        return if (result is CommandExecutor.CommandResult.Success) {
            toResult("Failed to parse file changes") {
                parseFileChanges(result.stdout, afterContentLocator = to, beforeContentLocator = from).also {
                    log.debug("Parsed ${it.size} file changes")
                }
            }
        } else {
            Result.failure(Exception("Diff summary command failed: ${result.stderr}"))
        }
    }

    /**
     * Parse diff summary output.
     * Format: "M path/to/file" or "A path/to/file" or "D path/to/file" or "R prefix{old => new}suffix"
     */
    private fun parseFileChanges(
        output: String,
        afterContentLocator: ContentLocator,
        beforeContentLocator: ContentLocator
    ): List<FileChange> {
        val trimmed = output.trim()
        if (trimmed.isBlank()) return emptyList()

        return trimmed.lines().mapNotNull { line ->
            val cleanLine = line.trim()
            if (cleanLine.isEmpty() || cleanLine.length < 3) {
                return@mapNotNull null
            }

            val statusChar = cleanLine[0]
            val changeFileSpec = cleanLine.substring(2).trim()
            val filePath = repo.directory.getChildPath(changeFileSpec)

            when (statusChar) {
                'M' -> FileChange.Modified(
                    filePath.fileAt(beforeContentLocator),
                    filePath.fileAt(afterContentLocator)
                )
                'A' -> FileChange.Added(filePath.fileAt(afterContentLocator))
                'D' -> FileChange.Deleted(filePath.fileAt(beforeContentLocator))
                'R', 'C' -> {
                    val (oldPath, newPath) = parseRenameSpec(changeFileSpec)

                    if (statusChar == 'R') {
                        log.info("Detected rename: $oldPath => $newPath")
                    } else {
                        log.info("Detected copy: $oldPath => $newPath")
                    }

                    FileChange.Renamed(
                        repo.directory.getChildPath(oldPath).fileAt(beforeContentLocator),
                        repo.directory.getChildPath(newPath).fileAt(afterContentLocator)
                    )
                }

                else -> {
                    log.debug("Unknown file status '$statusChar' in line: $cleanLine")
                    null
                }
            }
        }
    }

    private fun <T> getLog(
        template: LogTemplate<T>,
        revset: Revset = Expression.ALL,
        filePaths: List<FilePath> = emptyList(),
        limit: Int? = null,
        quiet: Boolean = false,
        fallbackTemplate: LogTemplate<T>? = null,
        atOperation: OperationId? = null
    ): Result<List<T>> {
        log.debug("Getting log for revset: $revset, files: $filePaths, limit: $limit")
        val context = "${File(repo.directory.path).name}:${limit ?: "∞"}"
        return log.measurePerf("log-load", context) { report ->
            fun parseSuccess(stdout: String, parseTemplate: LogTemplate<T>) =
                toResult("Failed to parse") { parse(parseTemplate, stdout) }
                    .also { r -> r.onSuccess { report.count("entries", it.size.toLong()) } }

            val result = executor.log(revset, template.spec, filePaths, limit, quiet, atOperation)
            if (result is CommandExecutor.CommandResult.Success) {
                parseSuccess(result.stdout, template)
            } else if (fallbackTemplate != null && TEMPLATE_EVALUATION_FAILURE in result.stderr) {
                markPushedAncestorUnsupported()
                val retry = executor.log(revset, fallbackTemplate.spec, filePaths, limit, quiet, atOperation)
                if (retry is CommandExecutor.CommandResult.Success) {
                    parseSuccess(retry.stdout, fallbackTemplate)
                } else {
                    Result.failure(logFailure(retry))
                }
            } else {
                // TODO Improve logging
                Result.failure(logFailure(result))
            }
        }
    }

    /** A timeout becomes a [JjTimedOutException] (jj-idea-1bio) so callers don't mistake it for a broken repo. */
    private fun logFailure(result: CommandExecutor.CommandResult): VcsException {
        val message = "Error from jj log: " + result.stderr
        return if (result is CommandExecutor.CommandResult.Failure.TimedOut) {
            JjTimedOutException(message, result.timeoutMillis)
        } else {
            VcsException(message)
        }
    }

    private fun <T> parse(template: LogTemplate<T>, logOutput: String): List<T> {
        val trimmed = logOutput.trim()
        if (trimmed.isEmpty()) return emptyList()
        val fields = trimmed.split(FIELD_SEPARATOR)
        // Every field's spec appends its own "\0" (SingleField.spec), so raw output always ends
        // with a NUL terminator - split() therefore always yields exactly one spurious trailing
        // empty element, regardless of template width. Harmless for a multi-field template (the
        // resulting incomplete last chunk already fails the size check below), but for a
        // single-field template (recordSize == 1) that trailing "" is itself a syntactically
        // *complete*, spurious extra record - relying on the size-coincidence to filter it out
        // silently breaks at width 1. Drop it explicitly instead (jj-idea-2c8k, found via
        // getLogHeads's changeIdOnlyTemplate - the first width-1 template).
        val withoutTrailingSeparatorArtifact = if (fields.last().isEmpty()) fields.dropLast(1) else fields
        val recordSize = template.count
        return withoutTrailingSeparatorArtifact
            .chunked(recordSize)
            .filter { it.size == recordSize }
            .map { chunk -> template.take(chunk.iterator()) }
    }

    open class LogFields {
        fun <T> singleField(spec: String, parser: (String) -> T) = object : SingleField<T>(spec) {
            override fun parse(input: String) = parser(input)
        }

        fun stringField(spec: String) = singleField(spec) { it }

        fun booleanField(spec: String) = singleField("""if($spec, "true", "false")""") { it.toBoolean() }

        fun timestampField(spec: String) =
            singleField("""$spec.timestamp().utc().format("%s")""") {
                Instant.fromEpochSeconds(it.toLong())
            }

        inner class SignatureFields(spec: String) : MultipleFields<Signature> {
            val name = stringField("$spec.name()")
            val email = stringField("$spec.email()")
            val timestamp = timestampField(spec)

            override val fields: Array<LogSpec<*>> = arrayOf(name, email, timestamp)

            override fun take(input: Iterator<String>) = Signature(
                name.take(input),
                email.take(input),
                timestamp.take(input)
            )
        }

        val changeId = singleField(TemplateParts.qualifiedChangeId()) {
            val (full, short, offset) = it.split("~")
            ChangeId(full, short, offset)
        }
        val commitId = singleField(TemplateParts.commitId()) {
            val (full, short) = it.split("~")
            CommitId(full, short)
        }
        val description = singleField("description") { it.removeSuffix("\n") }
        val currentWorkingCopy = booleanField("current_working_copy")
        val conflict = booleanField("conflict")

        // jj's `empty` on a merge has to merge every parent tree before comparing: ~2 s per 500
        // rows on git/git (193 of 500 rows are merges), vs ~0.1 s without it (jj-idea-2570.8).
        // So the log template skips it for immutable merges - see [isEmptyDeferred] - and
        // MergeEmptiness fetches the real value in the background. (`if(c, false, empty)` doesn't
        // type-check in a jj template - the result is `Any` - hence the boolean `&&` form.)
        val empty = booleanField("!(immutable && parents.len() > 1) && empty")

        /** [empty] by itself: the exact, expensive value, for [getEmptiness]. */
        val exactEmpty = booleanField("empty")

        /** Mirrors the guard in [empty]'s spec: the rows whose parsed `empty` is not meaningful. */
        fun isEmptyDeferred(immutable: Boolean, parentCount: Int) = immutable && parentCount > 1

        // b.tracking_ahead_count()/tracking_behind_count() error ("Not a tracked remote ref") on
        // a local ref, so they're guarded the same way bookmarkListTemplate already guards them
        // (jj-idea-ks5k, GitHub #110) — a local row always carries 0/0 here; its real divergence
        // is derived once per repo by LogService.withDerivedDivergence and merged back into log
        // entries by UnifiedJujutsuLogDataLoader's enrichBookmarks.
        private val localBookmarkTemplate =
            """bookmarks.map(|b| ${TemplateParts.nameWithRemote(
                "b"
            )} ++ ";" ++ if(b.remote(), b.tracked(), "true") ++ ";" ++ b.conflict() ++ ";" ++ if(b.remote() && b.tracked(), b.tracking_ahead_count().lower(), "0") ++ ";" ++ if(b.remote() && b.tracked(), b.tracking_behind_count().lower(), "0")).join(",")"""

        // Same error as localBookmarkTemplate's guard above, on the untracked side: an untracked
        // remote_bookmarks row also errors "Not a tracked remote ref" on tracking_ahead_count()/
        // tracking_behind_count() (pre-existing gap, fixed alongside jj-idea-ks5k since it's the
        // same guard, on the same field, in the same template).
        private val remoteBookmarkTemplate =
            """remote_bookmarks.map(|b| b.name() ++ "@" ++ b.remote() ++ ";" ++ b.tracked() ++ ";" ++ b.conflict() ++ ";" ++ if(b.tracked(), b.tracking_ahead_count().lower(), "0") ++ ";" ++ if(b.tracked(), b.tracking_behind_count().lower(), "0")).join(",")"""
        val bookmarks = singleField(
            """separate(",", $localBookmarkTemplate, $remoteBookmarkTemplate)"""
        ) {
            it.splitByComma { part ->
                val parts = part.split(";")
                Bookmark(
                    name = parts[0],
                    tracked = parts.getOrNull(1) == "true",
                    conflict = parts.getOrNull(2) == "true",
                    aheadCount = parts.getOrNull(3)?.toIntOrNull() ?: 0,
                    behindCount = parts.getOrNull(4)?.toIntOrNull() ?: 0
                )
            }.distinctBy { b -> b.name }
        }
        val tags = singleField("""tags.map(|t| t.name()).join(",")""") {
            it.splitByComma { name -> Tag(name) }
        }
        val parents = singleField(
            """parents.map(|c| ${TemplateParts.qualifiedChangeId("c")}).join(",")"""
        ) {
            it.splitByComma { p -> changeId.parse(p) }
        }

        // Reads address parents by commit id: a parent's change id can resolve to a different (visible) commit.
        val parentCommitIds = singleField("""parents.map(|c| c.commit_id()).join(",")""") {
            it.splitByComma { p -> CommitId(p) }
        }
        val author = SignatureFields("author")
        val committer = SignatureFields("committer")
        val immutable = booleanField("immutable")
        val hidden = booleanField("hidden")
        val hasPushedAncestor = booleanField("""self.contained_in("descendants(::remote_bookmarks())")""")
        val isDanglingHead =
            booleanField("""self.contained_in("heads(all()) ~ (bookmarks() | remote_bookmarks())")""")
    }

    inner class LogTemplates : LogFields() {
        /**
         * Builds the basic log template, optionally omitting [hasPushedAncestor] and
         * [isDanglingHead]. Both fields' specs embed a `self.contained_in(...)` revset predicate
         * (`descendants(::remote_bookmarks())` / `heads(all()) ~ (bookmarks() | remote_bookmarks())`)
         * that some non-standard jj backends cannot evaluate (see [CliLogService.getLog]); when
         * omitted, [LogEntry.hasPushedAncestor] and [LogEntry.isDanglingHead] default to false.
         */
        private fun buildBasicTemplate(includePushedAncestor: Boolean): LogTemplate<LogEntry> {
            val fields = buildList<LogSpec<*>> {
                add(changeId)
                add(commitId)
                add(description)
                add(bookmarks)
                add(tags)
                add(parents)
                add(parentCommitIds)
                add(currentWorkingCopy)
                add(conflict)
                add(empty)
                add(immutable)
                add(hidden)
                if (includePushedAncestor) {
                    add(hasPushedAncestor)
                    add(isDanglingHead)
                }
            }
            return logTemplate(*fields.toTypedArray()) {
                // Taken in template order; the iterator is consumed once.
                val changeId = changeId.take(it)
                val commitId = commitId.take(it)
                val description = description.take(it)
                val bookmarks = bookmarks.take(it)
                val tags = tags.take(it)
                val parents = parents.take(it)
                val parentCommitIds = parentCommitIds.take(it)
                val currentWorkingCopy = currentWorkingCopy.take(it)
                val conflict = conflict.take(it)
                val empty = empty.take(it)
                val immutable = immutable.take(it)
                val hidden = hidden.take(it)
                LogEntry(
                    repo,
                    changeId,
                    commitId,
                    description,
                    bookmarks,
                    tags,
                    parents,
                    currentWorkingCopy,
                    conflict,
                    empty,
                    immutable = immutable,
                    isHidden = hidden,
                    parentCommitIds = parentCommitIds,
                    hasPushedAncestor = if (includePushedAncestor) hasPushedAncestor.take(it) else false,
                    isDanglingHead = if (includePushedAncestor) isDanglingHead.take(it) else false,
                    emptyDeferred = isEmptyDeferred(immutable, parents.size)
                )
            }
        }

        private fun buildFullTemplate(basic: LogTemplate<LogEntry>) = logTemplate(basic, author, committer) {
            val parsedBasic = basic.take(it)
            val jjAuthor = author.take(it)
            val jjCommitter = committer.take(it)
            parsedBasic.copy(
                authorTimestamp = jjAuthor.timestamp,
                committerTimestamp = jjCommitter.timestamp,
                author = jjAuthor.user,
                committer = jjCommitter.user
            )
        }

        val basicLogTemplate = buildBasicTemplate(includePushedAncestor = true)
        val basicLogTemplateWithoutPushedAncestor = buildBasicTemplate(includePushedAncestor = false)
        val fullLogTemplate = buildFullTemplate(basicLogTemplate)
        val fullLogTemplateWithoutPushedAncestor = buildFullTemplate(basicLogTemplateWithoutPushedAncestor)

        /** (commit id, exact `empty`) pairs, for [getEmptiness]. */
        val commitIdEmptyTemplate = logTemplate(commitId, exactEmpty) { commitId.take(it) to exactEmpty.take(it) }

        /** Just the (offset-qualified) change id — for [getLogHeads]'s frontier-seed query. */
        val changeIdOnlyTemplate = logTemplate(changeId) { changeId.take(it) }

        fun fileChangeStatusFor(filePath: FilePath) = singleField<FileChange.Status>(
            "diff.files().filter(|e| e.path().display() == \"${filePath.toString().escapeJjString()}\")" +
                ".map(|e| e.status()).join(',')"
        ) {
            when (it) {
                "added" -> FileChange.Status.ADDED
                "modified" -> FileChange.Status.MODIFIED
                "renamed" -> FileChange.Status.RENAMED
                "removed" -> FileChange.Status.DELETED
                else -> FileChange.Status.UNKNOWN
            }
        }

        fun fileStatusesFor(filePath: FilePath, baseTemplate: LogTemplate<LogEntry>): LogTemplate<FileRevision> {
            val fileStatus = fileChangeStatusFor(filePath)
            return logTemplate(baseTemplate, fileStatus) {
                val basic = baseTemplate.take(it)
                FileRevision(basic, fileStatus.take(it))
            }
        }

        /**
         * Each `added_targets` commit as `commit_id~shortest`, comma-joined. A remote ref left at a hidden commit shares
         * its change id with the visible commit, so only the commit id says which one it targets (jj-idea-wiz0, #130).
         */
        private val addedTargetCommitIds =
            singleField("""added_targets.map(|c| ${TemplateParts.commitId("c")}).join(",")""") {
                it.splitByComma { id -> commitId.parse(id) }
            }

        /** Whether each `added_targets` commit is hidden, comma-joined, aligned with [addedTargetCommitIds]. */
        private val addedTargetHiddens =
            singleField("""added_targets.map(|c| if(c.hidden(), "true", "false")).join(",")""") {
                it.splitByComma { b -> b.toBoolean() }
            }

        /**
         * Template for tag list parsing.
         * Fields: present, name, change_ids (comma-joined, qualified), immutable flags (comma-joined),
         * commit_ids (comma-joined), hidden flags (comma-joined)
         * Note: jj tag list exposes `normal_target`/`added_targets` (same as bookmarks) since jj 0.37+.
         *
         * Uses `added_targets` rather than `normal_target`: on a conflicted/divergent ref,
         * `normal_target` resolves to no commit and jj renders every sub-expression evaluated on
         * it as the literal text `<Error: No Commit available>`, which then fails to parse as a
         * [ChangeId] (see [bookmarkListTemplate]'s identical note) — `take()`'s catch-all swallows
         * that exception and silently drops the whole tag. `added_targets` is the list jj's own
         * `tag (conflicted): + x + y` display uses; it has one element for a normal tag and is
         * empty for a pending-delete (`present == false`) row, so the earlier `if(present, …)`
         * guards are no longer needed. jj-idea-bico: the full list is kept (not just the first
         * element) so a conflicted/divergent tag's every target stays reachable, e.g. by drag.
         */
        val tagListTemplate = object : LogTemplate<TagItem?>(
            booleanField("present"),
            stringField("name"),
            singleField("""added_targets.map(|c| ${TemplateParts.qualifiedChangeId("c")}).join(",")""") {
                it.splitByComma { id -> changeId.parse(id) }
            },
            singleField("""added_targets.map(|c| if(c.immutable(), "true", "false")).join(",")""") {
                it.splitByComma { b -> b.toBoolean() }
            },
            addedTargetCommitIds,
            addedTargetHiddens
        ) {
            override fun take(input: Iterator<String>): TagItem? = try {
                val present = fields[0].take(input) as Boolean
                val name = fields[1].take(input) as String
                val ids = (fields[2].take(input) as List<*>).filterIsInstance<ChangeId>()
                val immutables = (fields[3].take(input) as List<*>).filterIsInstance<Boolean>()
                val commitIds = (fields[4].take(input) as List<*>).filterIsInstance<CommitId>()
                val hiddens = (fields[5].take(input) as List<*>).filterIsInstance<Boolean>()
                if (name.isNotEmpty()) TagItem(Tag(name), ids, immutables, commitIds, hiddens) else null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Template for bookmark list parsing.
         * Fields: present, name, conflict, tracked, ahead_count, behind_count, change_ids
         * (comma-joined, qualified), immutable flags (comma-joined), commit_ids (comma-joined),
         * hidden flags (comma-joined)
         *
         * tracked/ahead_count/behind_count added for jj-idea-ita2 (GitHub #48) — without them every
         * [Bookmark] built here defaulted to tracked=true, ahead=behind=0 regardless of reality.
         * This template's context is a single `CommitRef` per row covering both local and remote
         * refs (unlike [localBookmarkTemplate]/[remoteBookmarkTemplate]'s two separate `.map()`
         * expressions), and jj's own `tracked`/`tracking_ahead_count`/`tracking_behind_count`
         * keywords error ("Not a tracked remote ref") on a local ref or an untracked remote ref, so
         * each is guarded: `!remote || tracked` treats an untracked local ref as tracked (mirroring
         * `if(b.remote(), b.tracked(), "true")` in [localBookmarkTemplate]), and the counts fall
         * back to 0 unless the ref is both remote and tracked.
         *
         * Targets use `added_targets` rather than `normal_target` (jj-idea-5r0g, GitHub #110): on a
         * conflicted/divergent bookmark, `normal_target` resolves to no commit, and jj renders
         * every sub-expression evaluated on it — including inside `if(present, …)` — as the literal
         * text `<Error: No Commit available>`. That text then fails `ChangeId`'s offset parse, the
         * `catch (_: Exception) { null }` below swallows the exception, and the whole bookmark
         * silently vanished from the panel even though the log table (which reads `b.conflict()`
         * off the per-commit template, not this one) still showed it. `added_targets` is the exact
         * list jj's own `bar (conflicted): + x + y` display uses; it has one element for a normal
         * bookmark and is empty for a pending-delete (`present == false`) row, so the earlier
         * `if(present, …)` guards on the target fields are no longer needed.
         *
         * jj-idea-bico: the full target list is kept on [BookmarkItem] (not just its first
         * element) so a conflicted/divergent bookmark's every target stays reachable, e.g. by drag.
         */
        val bookmarkListTemplate = object : LogTemplate<BookmarkItem?>(
            booleanField("present"),
            stringField(TemplateParts.nameWithRemote()),
            booleanField("conflict"),
            booleanField("!remote || tracked"),
            singleField("if(remote && tracked, tracking_ahead_count.lower(), \"0\")") { it.toIntOrNull() ?: 0 },
            singleField("if(remote && tracked, tracking_behind_count.lower(), \"0\")") { it.toIntOrNull() ?: 0 },
            singleField("""added_targets.map(|c| ${TemplateParts.qualifiedChangeId("c")}).join(",")""") {
                it.splitByComma { id -> changeId.parse(id) }
            },
            singleField("""added_targets.map(|c| if(c.immutable(), "true", "false")).join(",")""") {
                it.splitByComma { b -> b.toBoolean() }
            },
            addedTargetCommitIds,
            addedTargetHiddens
        ) {
            override fun take(input: Iterator<String>): BookmarkItem? = try {
                val present = fields[0].take(input) as Boolean
                val name = fields[1].take(input) as String
                val conflict = fields[2].take(input) as Boolean
                val tracked = fields[3].take(input) as Boolean
                val aheadCount = fields[4].take(input) as Int
                val behindCount = fields[5].take(input) as Int
                val ids = (fields[6].take(input) as List<*>).filterIsInstance<ChangeId>()
                val immutables = (fields[7].take(input) as List<*>).filterIsInstance<Boolean>()
                val commitIds = (fields[8].take(input) as List<*>).filterIsInstance<CommitId>()
                val hiddens = (fields[9].take(input) as List<*>).filterIsInstance<Boolean>()
                val bookmark = Bookmark(
                    name,
                    tracked = tracked,
                    conflict = conflict,
                    aheadCount = aheadCount,
                    behindCount = behindCount
                )
                when {
                    present && ids.isNotEmpty() -> BookmarkItem(bookmark, ids, immutables, commitIds, hiddens)
                    !present -> BookmarkItem(bookmark.copy(deleted = true), emptyList())
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        private const val FIELD_SEPARATOR = "\u0000" // Null byte
        private const val TEMPLATE_EVALUATION_FAILURE = "Failed to evaluate revset"

        /** [getElidedAncestors]: ids per classify call (~22 KB of argv, far below Linux's 128 KB per-arg cap). */
        const val CLASSIFY_CHUNK = 500

        /** [getElidedAncestors]: excluded ids per bridge call - each costs one `heads(R & ::e)` walk in jj. */
        const val BRIDGE_CHUNK = 64

        /**
         * Repo paths whose jj backend cannot evaluate the pushed-ancestor revset
         * (`descendants(::remote_bookmarks())`). This is a permanent property of the backend/executable
         * (not the repo data or the queried revset), so once detected it's cached for the rest of the IDE
         * session rather than re-attempted on every query. Survives [CliLogService] recreation across
         * repository-map rebuilds; reset on IDE restart so a jj upgrade is picked up.
         */
        private val pushedAncestorUnsupported = ConcurrentHashMap.newKeySet<String>()

        @TestOnly
        internal fun resetBackendCapabilityCache() = pushedAncestorUnsupported.clear()
    }
}
