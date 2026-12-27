package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.TreeMerge

/**
 * Proposes how to resolve the conflicts a merge left: a person's own rules, a coding agent, a model, or anything else an
 * application writes. kgit calls it and checks what it proposes; it is never part of kgit itself, but for
 * [RulesResolver], the one kgit ships.
 *
 * ```kotlin
 * val mine = ConflictResolver { merge ->
 *     merge.conflicts.flatMap { conflict ->
 *         conflict.hunks.indices.map { i ->
 *             val hunk = conflict.hunks[i]
 *             if (conflict.path.endsWith(".log")) Proposal.OneHunk(conflict.path, i, hunk.ours + hunk.theirs)
 *             else Proposal.Declined(conflict.path, i, "Only logs are joined")
 *         }
 *     }
 * }
 * val result = repository.merges.merge("topic", MergeOptions(resolver = mine))
 * if (result is MergeResult.Conflicted) repository.merges.accept(result.proposals.filter { it.passed })
 * ```
 *
 * It is given the whole merge, so a resolver that needs the whole project to judge a resolution can read it: every
 * conflict, both sides' commits and their common ancestors, and [ConflictedMerge.files] and [ConflictedMerge.history]
 * to read the repository at any of them. One that wants a conflict, or a hunk, at a time takes them one at a time. It
 * may suspend for as long as it needs, and call out of process.
 *
 * What it answers are [Proposal]s: kgit checks each and returns it as a [CheckedProposal], and writes nothing until the
 * application passes the ones it wants to [Merges.accept]. kgit never commits a resolution itself.
 */
fun interface ConflictResolver {
    /**
     * Proposals for [merge]'s conflicts: for a whole file, for one hunk of one, or none, with a reason. Several for the
     * same hunk are alternatives for the application to choose among. Conflicts left without any are left as they are.
     */
    suspend fun propose(merge: ConflictedMerge): List<Proposal>
}

/** What a [ConflictResolver] is given: the whole of a merge that stopped with conflicts. */
class ConflictedMerge internal constructor(
    /** Each path in conflict, with its kind, its base, ours and theirs, and for text, its hunks. */
    val conflicts: List<Conflict>,
    /** The commit merged into: the one checked out. */
    val ours: ObjectId,
    /** The commits being merged in, as `MERGE_HEAD` lists them; for a cherry-pick, revert or rebase, the commit being applied. */
    val theirs: List<ObjectId>,
    /**
     * The best common ancestors of [ours] and the first of [theirs], oldest first; none for unrelated histories. For a
     * cherry-pick or a rebase, the commit's parent, and for a revert, the reverted commit, which are what git merges against.
     */
    val bases: List<ObjectId>,
    /** How the hunks were found: their bounds depend on it, as the markers' do. */
    val style: ConflictStyle,
    /** The files of any commit, [ours], [theirs] and [bases] among them. */
    val files: RepositoryFiles,
    /** The commits that led to any of them. */
    val history: History,
) {
    override fun toString(): String = "ConflictedMerge(${conflicts.size} conflicts, $ours with ${theirs.joinToString()})"
}

/**
 * How a [ConflictResolver] proposes to resolve a conflict, or declines to. Text is as the repository stores it, as
 * [ConflictSide.contents] gives it: line endings are converted as the file is written, as any checkout converts them.
 */
sealed interface Proposal {
    /** The conflicted path this is for. */
    val path: String

    /**
     * The whole of [path] as it should be, or [contents] null to remove it. [mode] is ours, or else theirs, unless given,
     * and is a file's, an executable's or a link's: a directory or a submodule is refused with [IllegalArgumentException].
     * Removing a file both sides kept is a rewrite: say so with [rewrites], or it is rejected as
     * [ProposalCheck.KeptLinesDropped]; removing one a side removed is not.
     * [rewrites] says the resolver means to write lines that are in none of the three versions, which a proposal is
     * otherwise refused for; see [ProposalCheck.ContentFromNowhere].
     */
    class WholeFile(override val path: String, val contents: ByteArray?, val mode: FileMode? = null, val rewrites: Boolean = false) : Proposal {
        init {
            require(mode == null || mode == FileMode.File || mode == FileMode.Executable || mode == FileMode.SymbolicLink) {
                "A whole file is a file, an executable or a link, not a ${mode?.name?.lowercase()}"
            }
        }

        override fun toString(): String = "WholeFile($path, ${contents?.let { "${it.size} bytes" } ?: "removed"})"
    }

    /**
     * The lines [hunk], an index into [Conflict.hunks], should be instead of its markers, without line endings.
     * [rewrites] as for [WholeFile]. A file is written only when every one of its hunks has one accepted.
     */
    class OneHunk(override val path: String, val hunk: Int, val lines: List<String>, val rewrites: Boolean = false) : Proposal {
        override fun toString(): String = "OneHunk($path #$hunk, ${lines.size} lines)"
    }

    /** No proposal for [path], or for its [hunk] when given, and why. */
    class Declined(override val path: String, val hunk: Int?, val reason: String) : Proposal {
        override fun toString(): String = "Declined($path${hunk?.let { " #$it" } ?: ""}: $reason)"
    }
}

/** A check a [Proposal] failed; see [CheckedProposal.rejected]. */
enum class ProposalCheck {
    /** It names a path that is not in conflict, or a hunk the conflict does not have. */
    NoSuchConflict,

    /** It leaves a line that is a conflict marker, `<<<<<<<`, `|||||||`, `=======` or `>>>>>>>`, that none of the three versions has. */
    MarkersLeft,

    /**
     * It has a line that none of the base, ours and theirs has, and does not say it [Proposal.WholeFile.rewrites]; for a
     * binary file, contents that are none of the three.
     */
    ContentFromNowhere,

    /**
     * It drops a line that ours, theirs and the base all have, as often as all three have it; or it removes a file both
     * sides kept without saying it [Proposal.WholeFile.rewrites].
     */
    KeptLinesDropped,
}

/**
 * A [Proposal], checked: it [passed], or was [rejected] by the check it failed. A [Proposal.Declined] neither passes
 * nor is rejected.
 */
class CheckedProposal internal constructor(
    val proposal: Proposal,
    /** The check it failed, or null. */
    val rejected: ProposalCheck?,
    internal val style: ConflictStyle,
) {
    /** Whether it may be given to [Merges.accept]. */
    val passed: Boolean get() = rejected == null && proposal !is Proposal.Declined

    override fun toString(): String = "$proposal: " + when {
        rejected != null -> "rejected, $rejected"
        proposal is Proposal.Declined -> "declined"
        else -> "passed"
    }
}

/**
 * The resolver kgit ships: it proposes only what is certain, and declines everything else. For each hunk of text:
 * - both sides made the same change: that change;
 * - one side's change contains the other's, as when one added lines and the other added the same ones and more, or
 *   both removed lines and one removed more: the larger change;
 * - both only added lines at the same place: both, offered as two proposals, ours then theirs and theirs then ours,
 *   for the application to choose between, and never chosen for it.
 *
 * A change contained in the other is judged against the hunk's base, which is exact only in [ConflictStyle.Diff3]; in
 * the other styles a hunk is narrowed and its base is wider than it, so that rule is used there only where the base
 * is empty. Binary files, and conflicts between a change and a removal, get no proposal.
 */
object RulesResolver : ConflictResolver {
    override suspend fun propose(merge: ConflictedMerge): List<Proposal> = merge.conflicts.flatMap { conflict ->
        if (conflict.hunks.isEmpty()) {
            listOf(Proposal.Declined(conflict.path, null, "Not text changed by both sides"))
        } else {
            conflict.hunks.flatMapIndexed { i, hunk -> forHunk(conflict.path, i, hunk, merge.style) }
        }
    }

    private fun forHunk(path: String, i: Int, hunk: ConflictHunk, style: ConflictStyle): List<Proposal> {
        val (base, ours, theirs) = Triple(hunk.base, hunk.ours, hunk.theirs)
        val exactBase = style == ConflictStyle.Diff3 || base.isEmpty()
        return when {
            ours == theirs -> listOf(Proposal.OneHunk(path, i, ours))
            exactBase && within(base, theirs) && within(theirs, ours) -> listOf(Proposal.OneHunk(path, i, ours))
            exactBase && within(base, ours) && within(ours, theirs) -> listOf(Proposal.OneHunk(path, i, theirs))
            exactBase && within(ours, theirs) && within(theirs, base) -> listOf(Proposal.OneHunk(path, i, ours))
            exactBase && within(theirs, ours) && within(ours, base) -> listOf(Proposal.OneHunk(path, i, theirs))
            base.isEmpty() -> listOf(Proposal.OneHunk(path, i, ours + theirs), Proposal.OneHunk(path, i, theirs + ours))
            else -> listOf(Proposal.Declined(path, i, "Both sides changed these lines differently"))
        }
    }

    /** Whether [small]'s lines are all in [large], in order. */
    private fun within(small: List<String>, large: List<String>): Boolean {
        var at = 0
        for (line in large) if (at < small.size && small[at] == line) at++
        return at == small.size
    }
}

/** The checks every proposal goes through, whichever resolver made it. */
internal object ProposalChecks {
    private val markers = listOf("<<<<<<<", "|||||||", "=======", ">>>>>>>")

    fun check(proposal: Proposal, conflicts: Map<String, Conflict>, sides: Map<String, List<ByteArray?>>): ProposalCheck? {
        val conflict = conflicts[proposal.path] ?: return ProposalCheck.NoSuchConflict
        return when (proposal) {
            is Proposal.Declined -> if (proposal.hunk != null && proposal.hunk !in conflict.hunks.indices) ProposalCheck.NoSuchConflict else null
            is Proposal.OneHunk -> {
                val hunk = conflict.hunks.getOrNull(proposal.hunk) ?: return ProposalCheck.NoSuchConflict
                lines(proposal.lines, hunk.base, hunk.ours, hunk.theirs, proposal.rewrites, haveBase = true)
            }
            is Proposal.WholeFile -> {
                val (base, ours, theirs) = sides.getValue(proposal.path)
                val contents = proposal.contents
                // A removal is what one side did already, or a choice the resolver says it makes; text or binary alike.
                if (contents == null) return if (conflict.ours == null || conflict.theirs == null || proposal.rewrites) null else ProposalCheck.KeptLinesDropped
                val binary = listOfNotNull(base, ours, theirs, contents).any(TreeMerge::binary)
                if (binary) {
                    if (proposal.rewrites || listOf(base, ours, theirs).any { it != null && it.contentEquals(contents) }) null
                    else ProposalCheck.ContentFromNowhere
                } else {
                    lines(text(contents), text(base), text(ours), text(theirs), proposal.rewrites, haveBase = base != null)
                }
            }
        }
    }

    private fun text(bytes: ByteArray?): List<String> =
        if (bytes == null || bytes.isEmpty()) emptyList() else bytes.decodeToString().removeSuffix("\n").split('\n').map { it.removeSuffix("\r") }

    private fun lines(proposed: List<String>, base: List<String>, ours: List<String>, theirs: List<String>, rewrites: Boolean, haveBase: Boolean): ProposalCheck? {
        val known = (base + ours + theirs).toSet()
        if (proposed.any { line -> line !in known && markers.any { line.startsWith(it) && (line.length == 7 || line[7] == ' ') } }) return ProposalCheck.MarkersLeft
        if (!rewrites && proposed.any { it !in known }) return ProposalCheck.ContentFromNowhere
        val counted = proposed.groupingBy { it }.eachCount()
        val inOurs = ours.groupingBy { it }.eachCount()
        val inTheirs = theirs.groupingBy { it }.eachCount()
        val inBase = base.groupingBy { it }.eachCount()
        for ((line, n) in inOurs) {
            val kept = minOf(n, inTheirs[line] ?: 0, if (haveBase) inBase[line] ?: 0 else Int.MAX_VALUE)
            if ((counted[line] ?: 0) < kept) return ProposalCheck.KeptLinesDropped
        }
        return null
    }
}
