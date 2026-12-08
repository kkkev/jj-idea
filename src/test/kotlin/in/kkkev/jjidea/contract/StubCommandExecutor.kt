package `in`.kkkev.jjidea.contract

import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vfs.VirtualFile
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.jj.cli.bookmarkListArgs
import `in`.kkkev.jjidea.jj.cli.newArgs
import `in`.kkkev.jjidea.jj.commandResult

/**
 * Adapts [JjStub] to the [CommandExecutor] interface for integration tests.
 * Only implements methods needed by [CliLogService][in.kkkev.jjidea.jj.cli.CliLogService]
 * and [AnnotationParser][in.kkkev.jjidea.jj.cli.AnnotationParser].
 */
class StubCommandExecutor(private val stub: JjStub) : CommandExecutor {
    private fun toResult(r: JjBackend.Result) =
        commandResult(r.exitCode, r.stdout, r.stderr)

    override fun log(
        revset: Revset,
        template: String?,
        filePaths: List<FilePath>,
        limit: Int?,
        quiet: Boolean,
        atOperation: OperationId?
    ) = toResult(
        stub.run(
            *buildList {
                add("log")
                if (revset !is Revset.Default) {
                    add("-r")
                    add(revset.toString())
                }
                add("--no-graph")
                if (template != null) {
                    add("-T")
                    add(template)
                }
                if (limit != null) {
                    add("--limit")
                    add(limit.toString())
                }
            }.toTypedArray()
        )
    )

    override fun diffSummary(revision: Revision, filePath: FilePath?) = toResult(
        stub.run(
            *listOfNotNull(
                "diff",
                "--summary",
                "-r",
                revision.toString(),
                filePath?.path
            ).toTypedArray()
        )
    )

    override fun diffSummaryBetween(from: ContentLocator, to: ContentLocator, filePath: FilePath?) = toResult(
        stub.run(
            *listOfNotNull(
                "diff",
                "--summary",
                "--from",
                from.toString(),
                "--to",
                to.toString(),
                filePath?.path
            ).toTypedArray()
        )
    )

    override fun bookmarkList(
        template: String?,
        remote: Remote?,
        tracked: Boolean,
        revision: Revision?
    ) = toResult(
        stub.run(*bookmarkListArgs(template, remote, tracked, revision).args.toTypedArray())
    )

    override fun tagList(template: String?) = toResult(
        stub.run(
            *buildList {
                add("tag")
                add("list")
                if (template != null) {
                    add("-T")
                    add(template)
                }
            }.toTypedArray()
        )
    )

    override fun annotate(
        file: VirtualFile,
        revision: Revision,
        template: String?
    ) = toResult(
        stub.run(
            *buildList {
                add("file")
                add("annotate")
                add("-r")
                add(revision.toString())
                if (template != null) {
                    add("-T")
                    add(template)
                }
                add(file.path)
            }.toTypedArray()
        )
    )

    override fun status() = toResult(stub.run("status"))

    // -- Methods not needed for integration tests --

    override fun diff(filePath: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun show(
        filePath: FilePath,
        revision: Revision
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun showBytes(filePath: FilePath, revision: Revision): ByteArray =
        TODO("Not needed for integration tests")

    override fun isAvailable() = true
    override fun version() = "stub-1.0"

    override fun gitInit(colocate: Boolean): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun describe(
        description: Description,
        revision: Revision
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun new(
        description: Description,
        parentRevisions: List<Revision>,
        destinationMode: RebaseDestinationMode,
        edit: Boolean
    ): CommandExecutor.CommandResult =
        toResult(stub.run(*newArgs(description, parentRevisions, destinationMode, edit).args.toTypedArray()))

    override fun abandon(revisions: List<Revision>): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun opLog(limit: Int, template: String?): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun opRestore(id: OperationId): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun undo(): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun redo(): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun filesChangedByRestoring(target: OperationId, fileset: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun opRevert(
        id: OperationId,
        what: Set<CommandExecutor.OpRevertScope>
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun edit(revision: Revision): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun workspaceUpdateStale(): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun duplicate(
        revisions: List<Revision>,
        destinations: List<Revision>,
        destinationMode: RebaseDestinationMode
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun bookmarkCreate(
        name: BookmarkName,
        revision: Revision
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun bookmarkDelete(name: BookmarkName): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun bookmarkForget(name: BookmarkName): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun bookmarkRename(
        oldName: BookmarkName,
        newName: BookmarkName
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun bookmarkSet(
        name: BookmarkName,
        revision: Revision,
        allowBackwards: Boolean
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun bookmarkAdvance(names: List<BookmarkName>, to: Revision?): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun bookmarkTrack(names: List<BookmarkName>): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun bookmarkUntrack(name: BookmarkName): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun tagSet(tag: Tag, revision: Revision, allowMove: Boolean): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun tagDelete(tag: Tag): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun diffGit(revision: Revision): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun diffGitFile(revision: Revision, filePath: FilePath): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun restore(
        filePaths: List<FilePath>,
        revision: Revision
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun restoreChangesIn(
        filePaths: List<FilePath>,
        revision: Revision
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun fileTrack(filePaths: List<FilePath>): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun fileUntrack(filePaths: List<FilePath>): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun fileList(filePaths: List<FilePath>, revision: Revision): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun resolveList(revision: Revision): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun resolve(
        paths: List<String>,
        tool: String,
        revision: Revision,
        configArgs: List<String>
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun rebase(
        revisions: List<Revision>,
        destinations: List<Revision>,
        sourceMode: RebaseSourceMode,
        destinationMode: RebaseDestinationMode
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun gitFetch(
        remote: Remote?,
        allRemotes: Boolean,
        ignoreWorkingCopy: Boolean
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun gitPush(
        remote: Remote?,
        bookmark: Bookmark?,
        allBookmarks: Boolean,
        changeRevisions: List<Revision>,
        revision: Revision?,
        dryRun: Boolean,
        tag: Tag?
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun squash(
        revision: Revision,
        filePaths: List<FilePath>,
        description: Description?,
        keepEmptied: Boolean
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun squashInto(
        sources: List<Revision>,
        destination: Revision,
        filePaths: List<FilePath>,
        description: Description?,
        keepEmptied: Boolean,
        ignoreImmutable: Boolean,
        useDestinationMessage: Boolean
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun squashIntoInteractive(
        source: Revision,
        destination: Revision,
        description: Description?,
        keepEmptied: Boolean,
        configArgs: List<String>,
        tool: String
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun split(
        revision: Revision,
        filePaths: List<FilePath>,
        description: Description?,
        parallel: Boolean,
        insertBefore: Revision?
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun splitInteractive(
        revision: Revision,
        description: Description?,
        parallel: Boolean,
        configArgs: List<String>,
        tool: String,
        insertBefore: Revision?
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun commit(filePaths: List<FilePath>, description: Description): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun commitInteractive(
        description: Description,
        configArgs: List<String>,
        tool: String
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun gitRemoteList(): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun gitRemoteAdd(name: String, url: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun gitRemoteRemove(name: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun gitRemoteRename(oldName: String, newName: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun gitRemoteSetUrl(name: String, url: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun latestPushedAncestorCommitId(revision: Revision, remoteName: String): String? =
        TODO("Not needed for integration tests")

    override fun latestPushedAncestorCommitId(remoteName: String): String? =
        TODO("Not needed for integration tests")

    override fun gitClone(
        source: String,
        destination: String,
        colocate: Boolean
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun configGet(key: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun configList(
        key: String?,
        scope: CommandExecutor.ConfigScope?
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun configListDetailed(
        key: String,
        scope: CommandExecutor.ConfigScope?
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun configListSources(key: String): CommandExecutor.CommandResult =
        TODO("Not needed for integration tests")

    override fun configSetUser(
        scope: CommandExecutor.ConfigScope,
        key: String,
        value: String
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")

    override fun configUnset(
        scope: CommandExecutor.ConfigScope,
        key: String
    ): CommandExecutor.CommandResult = TODO("Not needed for integration tests")
}
