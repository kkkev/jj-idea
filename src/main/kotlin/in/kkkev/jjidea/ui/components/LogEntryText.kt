package `in`.kkkev.jjidea.ui.components

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.io.URLUtil
import com.intellij.vcs.log.VcsUser
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.JujutsuMessage
import `in`.kkkev.jjidea.jj.*
import `in`.kkkev.jjidea.message
import `in`.kkkev.jjidea.settings.JujutsuApplicationSettings
import `in`.kkkev.jjidea.ui.common.JujutsuColors
import `in`.kkkev.jjidea.ui.common.JujutsuIcons
import `in`.kkkev.jjidea.ui.log.RepositoryColors
import `in`.kkkev.jjidea.ui.log.bookmarks.divergenceText
import kotlinx.datetime.Instant
import java.net.URI
import java.net.URLEncoder
import javax.swing.Icon
import kotlin.reflect.KProperty0

/**
 * The jj-domain rendering vocabulary built on the generic [TextCanvas] DSL - `append(Bookmark)`,
 * `appendSummaryAndStatuses`, ref chips, etc. Split from `TextCanvas.kt` so the generic canvas
 * mechanism isn't coupled to `jj`/`JujutsuRepository` types.
 */
fun TextCanvas.append(message: JujutsuMessage) = append(JujutsuBundle.message(message.key))

fun TextCanvas.append(shortenable: ShortenableImpl) {
    bold { append(shortenable.short) }
    shortenable.displayRemainder.takeIf { it.isNotEmpty() }?.let { remainder -> smaller { grey { append(remainder) } } }
}

fun TextCanvas.append(changeId: ChangeId) {
    append(changeId.shortenable)
    changeId.offset?.let { smaller { bold { colored(JujutsuColors.DIVERGENT) { append(changeId.optionalOffset) } } } }
}

fun TextCanvas.append(changeKey: ChangeKey) {
    linked(URI("jjc://${URLUtil.encodePath(changeKey.repo.directory.path)}?${changeKey.revision}")) {
        with(changeKey.revision) {
            when (this) {
                is ChangeId -> append(this)
                is BookmarkName -> append(this)
                else -> append(this.toString())
            }
        }
    }
}

/**
 * Append [description], linkifying issue-tracker references and bare URLs via [TextCanvas.linkifier]
 * as clickable links (jj-idea-10fo) - see [appendLinkified] and [underlining] for hover.
 */
fun TextCanvas.append(description: Description) {
    if (description.empty) {
        grey { italic { append(description.display) } }
    } else {
        appendLinkified(description.display)
    }
}

/** As [append], but only the first line of [description], for summary contexts. */
fun TextCanvas.appendSummary(description: Description) = truncate {
    if (description.empty) {
        grey { italic { append(description.summary) } }
    } else {
        appendLinkified(description.summary)
    }
}

fun TextCanvas.append(user: VcsUser) = user.email.takeIf { it.isNotEmpty() }
    ?.let { email -> linked(URI("mailto", email, null)) { append(user.name) } }
    ?: append(user.name)

/**
 * Renders a user as `Name <email>` for detailed views, as a single unbreakable mailto-linked unit — the surrounding
 * layout can wrap before or after it, but the name and email never split from each other or internally.
 */
fun TextCanvas.appendWithEmail(user: VcsUser) {
    val email = user.email.takeIf { it.isNotEmpty() }
    if (email != null) {
        linked(URI("mailto", email, null)) { appendUnbreakable("${user.name} <$email>") }
    } else {
        append(user.name)
    }
}

fun TextCanvas.append(instant: Instant) = append(DateTimeFormatter.formatRelative(instant))

/**
 * Canonical `jjref://` URI identifying a specific ref (bookmark or tag) on a log entry. Wrapping a
 * chip in [linked] with this URI makes it resolvable by right-click
 * ([in.kkkev.jjidea.ui.log.LogClickTarget.resolve]) - bookmark/tag chips have no left-click action
 * or hover cue of their own (jj-idea-wkcz), only the right-click context menu.
 */
fun refUri(entry: LogEntry, kind: String, name: String): URI =
    URI(
        "jjref://${URLUtil.encodePath(entry.repo.directory.path)}?${entry.id}" +
            "&kind=$kind&name=${URLEncoder.encode(name, "UTF-8")}"
    )

fun TextCanvas.append(name: BookmarkName) = colored(JujutsuColors.BOOKMARK) {
    smaller {
        appendUnbreakable {
            append(icon(JujutsuIcons::Bookmark))
            appendLinkified(name.name)
        }
    }
}

/**
 * The glyph for a single bookmark, by precedence: a conflicted bookmark always shows the conflict
 * glyph, even if it's also pending deletion (still conveyed by strikethrough in
 * [appendBookmarkChip]); otherwise deleted beats tracked/plain. Shared with the "+N more" overflow
 * chip and its hidden-refs popup (jj-idea-lm3o), which pick a glyph for a bookmark without
 * re-rendering its full chip.
 */
internal fun bookmarkIcon(bookmark: Bookmark): KProperty0<Icon> = when {
    bookmark.conflict -> JujutsuIcons::BookmarkConflict
    bookmark.deleted -> JujutsuIcons::BookmarkDeleted
    !bookmark.isRemote || bookmark.tracked -> JujutsuIcons::BookmarkTracked
    else -> JujutsuIcons::Bookmark
}

/**
 * Whether bookmark chips show their ↑n↓m counts (jj-idea-qr78, GitHub #128). Read live so the View
 * Options toggle applies without reinstalling renderers; defaults to on when there is no
 * Application (plain unit tests).
 */
internal fun showBookmarkDivergence(): Boolean = ApplicationManager.getApplication()
    ?.let { JujutsuApplicationSettings.getInstance().state.showBookmarkDivergence } ?: true

/**
 * Renders a single bookmark's chip (icon, name, strikethrough if pending deletion, ahead/behind
 * divergence) with an explicit [label] rather than [bookmark]'s own full name — used by
 * [in.kkkev.jjidea.ui.log.bookmarks.JujutsuBookmarksPanel] to show just a name's last `/`-segment
 * while still getting the same icon/colour/strikethrough/divergence rendering as the log table.
 */
internal fun TextCanvas.appendBookmarkChip(bookmark: Bookmark, label: String) = colored(JujutsuColors.BOOKMARK) {
    smaller {
        val divergence = if (showBookmarkDivergence()) {
            divergenceText(bookmark.aheadCount, bookmark.behindCount)
        } else {
            ""
        }
        appendUnbreakable {
            append(icon(bookmarkIcon(bookmark)))
            if (bookmark.deleted) strikethrough { appendLinkified(label) } else appendLinkified(label)
            if (divergence.isNotEmpty()) colored(JujutsuColors.DIVERGENT) { append(divergence) }
        }
    }
}

fun TextCanvas.append(bookmark: Bookmark) = appendBookmarkChip(bookmark, bookmark.name.name)

fun TextCanvas.append(group: BookmarkGroup) {
    group.local?.let { appendBookmarkChip(it, group.localName) }
    group.remotes.forEach { appendBookmarkChip(it, if (group.local != null) "@${it.remote}" else it.name.name) }
}

fun TextCanvas.append(repo: JujutsuRepository) {
    val color = RepositoryColors.getColor(repo)
    colored(color) {
        append(icon(JujutsuIcons::Repo))
        space()
        bold { append(repo.displayName) }
    }
}

fun <T> TextCanvas.append(
    source: List<T>,
    separator: String = ", ",
    prefix: String = "",
    suffix: String = "",
    partBuilder: TextCanvas.(part: T) -> Unit
) {
    val map = source.map { { tc: TextCanvas -> tc.partBuilder(it) } }
    append(map, separator, prefix, suffix)
}

fun TextCanvas.append(
    parts: List<TextCanvas.() -> Unit>,
    separator: String = ", ",
    prefix: String = "",
    suffix: String = ""
) {
    if (parts.isNotEmpty()) {
        parts.forEachIndexed { i, part ->
            append(if (i > 0) separator else prefix)
            part()
        }
        append(suffix)
    }
}

/** Longest description (lines, chars) the Annotate tooltip shows before cutting it with an ellipsis (jj-idea-u3jv). */
internal const val TOOLTIP_DESCRIPTION_MAX_LINES = 15
internal const val TOOLTIP_DESCRIPTION_MAX_CHARS = 1000

/** [description] cut to [TOOLTIP_DESCRIPTION_MAX_LINES] lines / [TOOLTIP_DESCRIPTION_MAX_CHARS] chars, with `…` if cut. */
internal fun capTooltipDescription(description: String): String {
    var end = description.length
    var lines = 0
    for ((i, c) in description.withIndex()) {
        if (c == '\n' && ++lines == TOOLTIP_DESCRIPTION_MAX_LINES) {
            end = i
            break
        }
    }
    end = minOf(end, TOOLTIP_DESCRIPTION_MAX_CHARS)
    return if (end >= description.length) description else description.substring(0, end).trimEnd() + "\u2026"
}

/**
 * Change-id/commit-id/author/date block plus the description: only its first line by default, or the
 * description up to [TOOLTIP_DESCRIPTION_MAX_LINES] lines when [fullDescription] (the Annotate gutter, which
 * has no details pane beside it - GitHub #161; capped so it can't cover the screen - jj-idea-u3jv).
 */
fun TextCanvas.appendChangeTooltip(detail: ChangeDetail, fullDescription: Boolean = false) {
    append(detail.id)
    append(" (")
    append(detail.commitId)
    append(")\n")
    detail.author?.let { append(it) }
    detail.authorTimestamp?.let { ts ->
        if (detail.author != null) append(" \u00b7 ")
        append(DateTimeFormatter.formatAbsolute(ts))
    }
    control("<pre style='white-space: pre-wrap;'>") {
        when {
            !fullDescription -> appendSummary(detail.description)
            detail.description.empty -> append(detail.description)
            else -> append(Description(capTooltipDescription(detail.description.actual)))
        }
    }
}

fun TextCanvas.appendSummary(entry: LogEntry) {
    append(entry.key)
    append(" (")
    append(entry.commitId)
    append(")\n")

    appendBookmarks(entry, "\n")
    appendTags(entry, "\n")
}

/**
 * Append the description summary and "(empty)" indicator for a log entry, linkifying via
 * [TextCanvas.linkifier] (jj-idea-91qf) - see [appendLinkified].
 */
fun TextCanvas.appendDescriptionAndEmptyIndicator(entry: LogEntry) {
    appendSummary(entry.description)
    val suffix = when (entry.emptiness) {
        Emptiness.EMPTY -> "description.empty.suffix"
        Emptiness.PENDING -> "description.empty.pending.suffix"
        Emptiness.NOT_EMPTY -> null
    }
    if (suffix != null) {
        grey {
            italic {
                append(" ")
                append(message(suffix))
            }
        }
    }
}

/**
 * Wrap [build] (a chip) in a [linked] `jjref://` ref for [entry]'s [kind]/[name] - the one place
 * that pairing is built, shared by [appendBookmarks]/[appendTags] and their [RefChip]-producing
 * counterparts below, so a bookmark/tag chip and a plain hyperlink aren't built two different ways.
 */
private fun TextCanvas.refChip(entry: LogEntry, kind: String, name: String, build: TextCanvas.() -> Unit) =
    linked(refUri(entry, kind, name), build)

/**
 * Bookmark chips for [entry], excluding the `git` pseudo-remote (jj-idea-e4ln, GitHub #120): it's
 * jj's own view of a colocated repo's local Git refs, always mirrors the local jj bookmark, and
 * adds no information - the bookmarks panel already hides it (see [GIT_PSEUDO_REMOTE]'s doc).
 */
internal fun LogEntry.chipBookmarks() = bookmarks.filterNot { it.isRemote && it.remote == GIT_PSEUDO_REMOTE }

/**
 * Append every bookmark chip for [entry]. [TextCanvas.linkifier] linkifies any issue-tracker
 * reference within a bookmark's own name (e.g. `jira-123-fix-thing`) (jj-idea-vrmv) - see
 * [appendBookmarkChip].
 */
fun TextCanvas.appendBookmarks(entry: LogEntry, suffix: String = "") {
    val groups = entry.chipBookmarks().grouped()
    var first = true
    for (group in groups) {
        group.local?.let { local ->
            if (!first) space()
            first = false
            refChip(entry, "bookmark", local.name.name) { appendBookmarkChip(local, group.localName) }
        }
        for (remote in group.remotes) {
            if (!first) space()
            first = false
            val label = if (group.local != null) "@${remote.remote}" else remote.name.name
            refChip(entry, "bookmark", remote.name.name) { appendBookmarkChip(remote, label) }
        }
    }
    if (suffix.isNotEmpty()) append(suffix)
}

/**
 * A single bookmark or tag chip, paired with its underlying ref. Used by `cappedDecorations`
 * (jj-idea-w61m) to measure and selectively render decoration chips within a width budget,
 * collapsing the rest behind a "+N more" indicator.
 */
internal data class RefChip(val ref: Any, val build: TextCanvas.() -> Unit)

/** One [RefChip] per bookmark chip that [appendBookmarks] would render, in the same order. */
internal fun bookmarkRefChips(entry: LogEntry): List<RefChip> {
    val units = mutableListOf<RefChip>()
    for (group in entry.chipBookmarks().grouped()) {
        group.local?.let { local ->
            units += RefChip(local) {
                refChip(entry, "bookmark", local.name.name) { appendBookmarkChip(local, group.localName) }
            }
        }
        for (remote in group.remotes) {
            val label = if (group.local != null) "@${remote.remote}" else remote.name.name
            units += RefChip(remote) {
                refChip(entry, "bookmark", remote.name.name) { appendBookmarkChip(remote, label) }
            }
        }
    }
    return units
}

/** One [RefChip] per tag chip that [appendTags] would render, in the same order. */
internal fun tagRefChips(entry: LogEntry): List<RefChip> =
    entry.tags.map { tag -> RefChip(tag) { refChip(entry, "tag", tag.name) { append(tag) } } }

/**
 * Renders a single tag's chip (icon, name) with an explicit [label] rather than [tag]'s own full
 * name — used by [in.kkkev.jjidea.ui.log.bookmarks.JujutsuBookmarksPanel] to show just a name's
 * last `/`-segment while still getting the same icon/colour rendering as the log table.
 */
internal fun TextCanvas.appendTagChip(tag: Tag, label: String) = colored(JujutsuColors.TAG) {
    smaller {
        appendUnbreakable {
            append(icon(JujutsuIcons::Tag))
            appendLinkified(label)
        }
    }
}

/**
 * [TextCanvas.linkifier] linkifies any issue-tracker reference within the tag's own name
 * (jj-idea-vrmv) - see [appendUnbreakable].
 */
fun TextCanvas.append(tag: Tag) = appendTagChip(tag, tag.name)

fun TextCanvas.appendTags(entry: LogEntry, suffix: String = "") {
    var first = true
    for (tag in entry.tags) {
        if (!first) space()
        first = false
        refChip(entry, "tag", tag.name) { append(tag) }
    }
    if (entry.tags.isNotEmpty() && suffix.isNotEmpty()) append(suffix)
}

fun TextCanvas.appendParents(entry: LogEntry) = smaller {
    if (entry.parentIds.isNotEmpty()) {
        append(message("details.parents.label"))
        append(entry.parentKeys, partBuilder = TextCanvas::append, prefix = " ")
    } else {
        append(message("details.parents.none"))
    }
}

fun TextCanvas.append(item: RefItem) = when (item) {
    is BookmarkItem -> append(item.bookmark)
    is TagItem -> append(item.tag)
}

fun TextCanvas.append(choice: RevisionChoice, entries: List<LogEntry> = emptyList()) {
    when (choice) {
        is RevisionChoice.Ref -> {
            append(choice.item)
            val entry = choice.item.id?.let { id -> entries.find { it.id == id } }
                ?: (choice.item as? TagItem)?.let { t -> entries.find { e -> e.tags.any { it.name == t.tag.name } } }
            if (entry != null) {
                space()
                appendSummary(entry.description)
            }
        }

        is RevisionChoice.Change -> {
            append(icon(AllIcons.Vcs::CommitNode))
            append(choice.id)
            // Commit id too: the search matches it, and a hidden commit otherwise looks like the visible one
            // sharing its change id (jj-idea-wiz0).
            grey {
                space()
                append(choice.entry.commitId)
                if (choice.entry.isHidden) append(" ${JujutsuBundle.message("dialog.revisionselector.hidden")}")
            }
            append(" ")
            appendSummary(choice.description)
        }

        is RevisionChoice.FreeForm -> grey {
            append(icon(AllIcons.Actions::Search))
            space()
            append(JujutsuBundle.message("dialog.revisionselector.freeform", choice.text))
        }
    }
}

fun TextCanvas.appendConflict(entry: LogEntry) {
    if (entry.hasConflict) {
        colored(JujutsuColors.CONFLICT) {
            append(icon(JujutsuIcons::Conflict))
        }
    }
}

/**
 * Minimal row/tooltip content for a [LogEntry.pending] entry - a not-yet-created change
 * previewed by e.g. [in.kkkev.jjidea.ui.newchange.NewChangeDialog]. Deliberately doesn't touch
 * bookmarks/tags/status badges, or build a [ChangeKey]-based `jjc://` navigation link the way
 * [appendSummary]/[appendSummaryAndStatuses] do for a real entry: a pending entry structurally
 * has none of that (no backing commit to link to), so the renderer never attempts to paint it,
 * rather than needing believable placeholder values on a synthetic [LogEntry].
 */
fun TextCanvas.appendPendingSummary(entry: LogEntry) {
    grey { italic { append(message("status.pending")) } }
    append(" ")
    appendDescriptionAndEmptyIndicator(entry)
}

/**
 * "N commit(s) ahead of [icon]foo[, [icon]bar]" - the compact distance-to-nearest-bookmark phrase
 * shared by the bookmarks panel's working-copy/dangling-head tooltips
 * ([in.kkkev.jjidea.ui.log.bookmarks.bookmarkNodeTooltip]) and [appendSummaryAndStatuses]'s own
 * status tag for a dangling-head row (jj-idea-uyu9 follow-up). "1 commit", singular, only for
 * exactly one - "N commits" otherwise. No comma before the first name; comma-separated after
 * that.
 */
fun TextCanvas.appendClosestBookmarkStatus(closest: ClosestBookmarks) {
    val key = if (closest.distance == 1) {
        "bookmarks.panel.tooltip.closest.one"
    } else {
        "bookmarks.panel.tooltip.closest.plural"
    }
    append(JujutsuBundle.message(key, closest.distance))
    closest.names.forEachIndexed { i, name ->
        append(if (i == 0) " " else ", ")
        append(icon(JujutsuIcons::Bookmark))
        append(name.name)
    }
}

/**
 * [danglingHeadClosest] is this dangling-head [entry]'s nearest ancestor bookmark distance, or
 * `null` for a non-dangling-head row (the common case) or one whose data isn't available (e.g.
 * beyond the bounded `danglingHeads` list's cap, or the entry is the working copy itself - already
 * covered by its own `@ Working Copy` tag below). Resolving it is the caller's job
 * ([in.kkkev.jjidea.ui.log.JujutsuGraphAndDescriptionRenderer] looks it up via the state model),
 * since this function has no `Project` to ask itself (jj-idea-uyu9 follow-up).
 */
fun TextCanvas.appendSummaryAndStatuses(entry: LogEntry, danglingHeadClosest: ClosestBookmarks? = null) {
    if (entry.pending) {
        appendPendingSummary(entry)
        return
    }

    append(entry.repo)
    append("\n")

    appendSummary(entry)
    appendStatuses(entry, danglingHeadClosest, prefix = " ", suffix = "\n")
}

fun LogEntry.hasStatuses(danglingHeadClosest: ClosestBookmarks? = null): Boolean =
    isWorkingCopy ||
        danglingHeadClosest != null ||
        hasConflict ||
        emptiness != Emptiness.NOT_EMPTY ||
        isDivergent ||
        immutable

fun TextCanvas.appendStatuses(
    entry: LogEntry,
    danglingHeadClosest: ClosestBookmarks? = null,
    prefix: String = "",
    suffix: String = ""
): Boolean {
    val statusParts = mutableListOf<TextCanvas.() -> Unit>()
    if (entry.isWorkingCopy) {
        statusParts.add {
            colored(JujutsuColors.WORKING_COPY) {
                append("@ ")
                append(message("status.workingcopy"))
            }
        }
    }
    if (danglingHeadClosest != null) {
        statusParts.add {
            colored(JujutsuColors.BOOKMARK) {
                append(icon(JujutsuIcons::BookmarkNone))
                space()
                appendClosestBookmarkStatus(danglingHeadClosest)
            }
        }
    }
    if (entry.hasConflict) {
        statusParts.add {
            colored(JujutsuColors.CONFLICT) {
                append(icon(JujutsuIcons::Conflict))
                space()
                append(message("status.conflict"))
            }
        }
    }
    when (entry.emptiness) {
        Emptiness.EMPTY -> statusParts.add { append(message("status.empty")) }
        Emptiness.PENDING -> statusParts.add { grey { italic { append(message("status.empty.pending")) } } }
        Emptiness.NOT_EMPTY -> {}
    }
    if (entry.isDivergent) {
        statusParts.add { colored(JujutsuColors.DIVERGENT) { append(message("status.divergent")) } }
    }
    if (entry.immutable) {
        statusParts.add {
            append(icon(JujutsuIcons::Immutable))
            space()
            append(message("status.immutable"))
        }
    }
    if (statusParts.isEmpty()) return false
    if (prefix.isNotEmpty()) append(prefix)
    appendBracket(statusParts)
    if (suffix.isNotEmpty()) append(suffix)
    return true
}

/**
 * Append `[part, part, ...]`, icon-safely comma-separated - shared by
 * [appendSummaryAndStatuses]'s commit-status tags and
 * [in.kkkev.jjidea.ui.log.bookmarks.bookmarkNodeTooltip]'s group-identity/rollup tags. Not the
 * generic [append] `(parts, separator=", ", ...)` overload: a part that starts with an icon (e.g.
 * [JujutsuIcons.Conflict]/[JujutsuIcons.Immutable]) would have a plain separator's trailing space
 * collapse against that icon's `<img>` element the same way any other icon-adjacent space would
 * (jj-idea-myje) - [space] doesn't.
 */
internal fun TextCanvas.appendBracket(parts: List<TextCanvas.() -> Unit>) {
    append("[")
    parts.forEachIndexed { i, part ->
        if (i > 0) {
            append(",")
            space()
        }
        part()
    }
    append("]")
}
