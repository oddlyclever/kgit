package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.RawEntry

/**
 * What to look for in [Index.status].
 *
 * @property untracked whether to list files git does not track and does not ignore.
 * @property ignored whether to list what is ignored.
 * @property excludesFile a file of ignore patterns of the person's own, git's `core.excludesFile`, to apply besides the
 *   repository's: kgit does not read the person's git configuration to find it. Null for none.
 */
class StatusOptions(
    val untracked: Boolean = true,
    val ignored: Boolean = false,
    val excludesFile: String? = null,
)

/** What [Index.status] found. */
class Status internal constructor(
    /** Each tracked file that is staged, changed, or both, in order of path. */
    val files: List<FileStatus>,
    /** Each path with a conflict not resolved yet, which has no place in [files]. */
    val conflicted: List<String>,
    /** Each file git does not track and does not ignore, in order; another repository inside, as one path ending in `/`. */
    val untracked: List<String>,
    /** What is ignored, when it was asked for: a file, or a directory ignored as a whole, ending in `/`. */
    val ignored: List<String>,
) {
    /** Whether nothing is staged, changed, conflicted or untracked. What is ignored does not count. */
    val isClean: Boolean get() = files.isEmpty() && conflicted.isEmpty() && untracked.isEmpty()

    override fun toString(): String = buildString {
        files.forEach { appendLine("${it.staged.letter}${it.unstaged.letter} ${it.path}") }
        conflicted.forEach { appendLine("UU $it") }
        untracked.forEach { appendLine("?? $it") }
        ignored.forEach { appendLine("!! $it") }
    }.trimEnd()
}

/** A tracked file's state; see [Status.files]. */
class FileStatus internal constructor(
    val path: String,
    /** The index against `HEAD`: what the next commit would change. */
    val staged: Change,
    /**
     * The working tree against the index: what is changed and not staged. A submodule is [Change.Modified] when
     * [submodule] says something changed in it.
     */
    val unstaged: Change,
    /** For a submodule checked out that changed, what changed in it, as git's status says it; null otherwise. */
    val submodule: SubmoduleChanges? = null,
) {
    override fun toString(): String = "${staged.letter}${unstaged.letter} $path"
}

/**
 * What changed in a submodule checked out, as `git status` says it after the submodule's path: `new commits`,
 * `modified content` and `untracked content`. What git is told to ignore of it, by `submodule.<name>.ignore` in the
 * repository's configuration or `.gitmodules`, or else `diff.ignoreSubmodules`, is not looked for.
 */
class SubmoduleChanges internal constructor(
    /** The commit checked out in it. */
    val checkedOut: ObjectId,
    /** Whether [checkedOut] is another commit than the one the index records. */
    val newCommits: Boolean,
    /** Whether a file it tracks is changed, staged or not, or has a conflict, in it or a submodule inside it. */
    val modifiedContent: Boolean,
    /** Whether it has files it does not track and does not ignore. */
    val untrackedContent: Boolean,
) {
    internal val changed: Boolean get() = newCommits || modifiedContent || untrackedContent

    override fun toString(): String =
        listOfNotNull("new commits".takeIf { newCommits }, "modified content".takeIf { modifiedContent }, "untracked content".takeIf { untrackedContent }).joinToString(", ")
}

/** How a file differs; see [FileStatus]. */
enum class Change(internal val letter: Char) {
    Unchanged('.'),
    Added('A'),
    Modified('M'),
    Removed('D'),

    /** It became something of another kind: a file a symbolic link, or a link a file. */
    TypeChanged('T'),
}

/** One entry of the [Index]. */
class IndexEntry internal constructor(private val raw: RawEntry) {
    /** From the top of the working tree, with `/` between its parts. git keeps bytes; any that are not UTF-8 are replacement characters here. */
    val path: String get() = raw.pathText

    val mode: FileMode get() = raw.fileMode

    /** What is staged: a [Blob], or for a [FileMode.Submodule] a commit of the other repository. */
    val id: ObjectId get() = raw.id

    /** 0, or for a conflict 1 for the common ancestor, 2 for this side, 3 for the other. */
    val stage: Int get() = raw.stage

    /** Whether it was added with `git add --intent-to-add`: tracked, with nothing staged yet. */
    val intentToAdd: Boolean get() = raw.intentToAdd

    /** Whether it is outside a sparse checkout, and not in the working tree on purpose. */
    val skipWorktree: Boolean get() = raw.skipWorktree

    override fun toString(): String = "IndexEntry($mode $id $stage $path)"
}
