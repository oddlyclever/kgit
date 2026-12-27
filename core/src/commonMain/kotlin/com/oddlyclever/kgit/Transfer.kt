package com.oddlyclever.kgit

import kotlin.time.Instant

/**
 * How to clone a repository; see [Repository.clone].
 *
 * @property contents whether the files' contents come now or as each is first opened.
 * @property depth how much of the history comes: all of it, or a [shallow clone][Depth] of the recent commits alone.
 * @property branch the branch to have as the repository's own, which `HEAD` then leads to; the one the server has checked
 *   out unless given.
 * @property singleBranch whether to fetch [branch] alone, with the tags on its history, rather than every branch and tag.
 *   Unlike git's `--depth`, a [depth] does not make it a single branch: say so here.
 * @property bare whether the repository is bare, its own files directly at the path, rather than in a `.git` there.
 * @property remote the name the server's repository has in the clone, as git names it `origin`.
 * @property checkout whether to check out [branch] as the clone is made, as `git clone` does; unless asked, nothing is
 *   checked out, as `git clone --no-checkout` leaves it, which suits a partial clone that is only browsed.
 * @property person who made the clone, and when, for the first reflog line git writes as it clones, `clone: from` and
 *   the address, for [branch], `HEAD` and the remote's `HEAD`. Without one no reflog is begun, as kgit writes no reflog
 *   line without someone to name in it; a bare clone, and a clone of an empty repository, begin none either, as git's
 *   do not.
 * @property submodules whether to clone the submodules too, each checked out at the commit recorded, and those inside
 *   them, as `git clone --recurse-submodules` does; see [Submodules.update]. Only with [checkout]: without it nothing is
 *   checked out to hold them. Each is cloned whole, whatever [contents] and [depth] say of the repository itself.
 */
class CloneOptions(
    val contents: Contents = Contents.All,
    val branch: String? = null,
    val singleBranch: Boolean = false,
    val bare: Boolean = false,
    val remote: String = "origin",
    val depth: Depth = Depth.Whole,
    val checkout: Boolean = false,
    val person: Person? = null,
    val submodules: Boolean = false,
) {
    init {
        require(remote.isNotEmpty() && remote.all { it.isLetterOrDigit() || it in "-_." } && !remote.startsWith('.')) { "\"$remote\" cannot name a remote" }
    }
}

/** When the contents of a clone's files arrive; see [CloneOptions.contents]. */
enum class Contents {
    /** All of them, for every commit, as git clones. */
    All,

    /**
     * Each the first time it is opened, as git's partial clone with `--filter=blob:none`: every commit and folder comes
     * at once, and a file's contents are fetched from the server when [RepositoryFiles.read] first needs them. The server
     * must offer it, which GitHub and GitLab do.
     */
    WhenOpened,

    /** As [WhenOpened] where the server offers it, and [All] where it does not. */
    WhenOpenedIfOffered,
}

/**
 * How much of the history a clone or fetch brings; see [CloneOptions.depth] and [Repository.fetch].
 *
 * Anything but [Whole] makes a shallow clone, as git's `--depth` and `--shallow-since` do: the recent commits come with
 * every file of each, and the history before them does not. The repository records where its history stops, in git's
 * own `shallow` file, and [History] ends there. Everything a shallow clone has is on the device, so it works without a
 * network, which a [partial clone][Contents.WhenOpened] does not for a file not yet opened; a partial clone has all the
 * history instead, and is the better choice for browsing a repository than for keeping files in one.
 */
sealed interface Depth {
    /** All of it, as git clones without `--depth`. In [Repository.fetch], a shallow repository fetches the rest and is whole. */
    data object Whole : Depth

    /**
     * The last [commits] commits of each branch and tag fetched, counting the one it names, as git's `--depth`: 1 is
     * each one's last commit alone.
     */
    class Commits(val commits: Int) : Depth {
        init {
            require(commits >= 1) { "A depth is at least one commit: $commits" }
        }

        override fun equals(other: Any?): Boolean = other is Commits && other.commits == commits
        override fun hashCode(): Int = commits
        override fun toString(): String = "Commits($commits)"
    }

    /** The commits made at or after [since], by their committer's date, as git's `--shallow-since`. */
    class Since(val since: Instant) : Depth {
        override fun equals(other: Any?): Boolean = other is Since && other.since == since
        override fun hashCode(): Int = since.hashCode()
        override fun toString(): String = "Since($since)"
    }
}

/** What a fetch changed; see [Repository.fetch]. */
class FetchResult internal constructor(
    /**
     * Each reference that was made, moved, pruned, or left as it was because it may not be moved, by name: those pruned
     * first, in the order they were removed. Those unchanged are not here.
     */
    val updates: List<ReferenceUpdate>,
) {
    override fun toString(): String = if (updates.isEmpty()) "nothing new" else updates.joinToString("\n")
}

/** A reference a fetch made, moved or removed, or would have; see [FetchResult]. */
class ReferenceUpdate internal constructor(
    /** The whole name, such as `refs/remotes/origin/main` or `refs/tags/v1.0`. */
    val name: String,
    /** What it named before, or null when it is new. */
    val before: ObjectId?,
    /** What the server has, and it names now unless [kind] is [UpdateKind.Refused]; null when [UpdateKind.Pruned]. */
    val after: ObjectId?,
    val kind: UpdateKind,
    /**
     * Why it was [UpdateKind.Refused], in git's words: `would clobber existing tag` for a tag the server moved,
     * `non-fast-forward` for a branch the rules do not let move back, and `unable to update local ref` for one another
     * reference is in the way of, as `fresh` is of `fresh/inner`. Null otherwise.
     */
    val reason: String? = null,
) {
    override fun toString(): String =
        "$name ${before?.abbreviated() ?: "(new)"} -> ${after?.abbreviated() ?: "(none)"} $kind" + (reason?.let { " ($it)" } ?: "")
}

/** How a reference changed in a fetch. */
enum class UpdateKind {
    /** It is new. */
    Created,

    /** It moved forward, onto commits that follow those it named. */
    FastForward,

    /** It moved elsewhere, leaving commits behind, which the remote's settings allow for its branches, as git's do. */
    Forced,

    /** It was left as it was: a tag that the server has moved, which git does not follow unless told to, or a branch whose settings do not allow it to move back. */
    Refused,

    /** It was removed, as a prune removes a reference whose branch or tag the server no longer has. */
    Pruned,
}
