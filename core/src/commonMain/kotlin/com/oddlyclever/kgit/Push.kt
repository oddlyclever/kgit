package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.RefNames

/**
 * One reference to push; see [Repository.push].
 *
 * ```kotlin
 * repository.push(Push.branch("main"))                                   // as `git push origin main`
 * repository.push(Push.branch("work", to = "review/work"))               // to another name there
 * repository.push(Push.branch("main", force = true))                     // as `git push --force-with-lease origin main`
 * repository.push(Push.tag("v1.0"), Push.delete("refs/heads/old"))       // a tag, and a branch removed
 * ```
 *
 * @property source what to push: a reference by its whole or short name, or an object id, as [Repository.resolve] reads
 *   it; null to delete [destination] on the server, as `git push origin :name` does.
 * @property destination the whole name the server is to have it under, such as `refs/heads/main`.
 * @property force whether to replace what the server has even where that discards commits there, or moves a tag. Never
 *   blindly: only when the server still has what [expected] says, as `git push --force-with-lease` does.
 * @property expected with [force], what the server must have at [destination] for it to be replaced: the value this
 *   repository last fetched from there unless given, its remote branch such as `origin/main`, and nothing at all when it
 *   has none.
 */
class Push(
    val source: String?,
    val destination: String,
    val force: Boolean = false,
    val expected: ObjectId? = null,
) {
    init {
        require(destination.startsWith("refs/") && RefNames.isWellFormed(destination)) { "\"$destination\" is not a whole reference name, such as refs/heads/main" }
        require(expected == null || force) { "An expected value is what a forced push checks: give force = true with it" }
    }

    override fun toString(): String = (if (force) "+" else "") + (source ?: "") + ":" + destination

    companion object {
        /** The branch [name] here, pushed to the branch [to] on the server, the same name unless given. */
        fun branch(name: String, to: String = name, force: Boolean = false, expected: ObjectId? = null): Push =
            Push("refs/heads/$name", "refs/heads/$to", force, expected)

        /** The tag [name] here, pushed to the same tag on the server. */
        fun tag(name: String, force: Boolean = false, expected: ObjectId? = null): Push = Push("refs/tags/$name", "refs/tags/$name", force, expected)

        /**
         * Deletes [destination], a whole name such as `refs/heads/old`, on the server; with [expected], only while the
         * server still has that.
         */
        fun delete(destination: String, expected: ObjectId? = null): Push = Push(null, destination, expected != null, expected)
    }
}

/** What a push did; see [Repository.push]. */
class PushResult internal constructor(
    /** Each reference asked for, in the order asked. */
    val references: List<PushedReference>,
) {
    /** Whether the server has every reference as asked: each [PushedReference.isAccepted]. */
    val isAccepted: Boolean get() = references.all { it.isAccepted }

    override fun toString(): String = references.joinToString("\n")
}

/** What became of one reference in a push; see [PushResult]. */
class PushedReference internal constructor(
    /** The whole name on the server, such as `refs/heads/main`. */
    val name: String,
    /** What the server had before, or null when it had nothing there. */
    val before: ObjectId?,
    /** What was pushed, or null for a deletion. The server has it now only when [isAccepted]. */
    val after: ObjectId?,
    val status: PushStatus,
    /** Why it was refused: the server's own words for [PushStatus.RefusedByServer], and kgit's otherwise. Null when accepted. */
    val reason: String?,
) {
    /** Whether the server has what was asked: the push made it so, or it was so already. */
    val isAccepted: Boolean get() = status in accepted

    override fun toString(): String = "$name ${before?.abbreviated() ?: "(none)"} -> ${after?.abbreviated() ?: "(deleted)"} $status" + (reason?.let { ": $it" } ?: "")

    private companion object {
        val accepted = setOf(PushStatus.UpToDate, PushStatus.Created, PushStatus.FastForward, PushStatus.Forced, PushStatus.Deleted)
    }
}

/** What became of a reference in a push. The last seven are refusals, and leave the server's reference as it was. */
enum class PushStatus {
    /** The server had it already, and nothing was sent for it. */
    UpToDate,

    /** It is new on the server. */
    Created,

    /** It moved forward on the server, onto commits that follow those it named. */
    FastForward,

    /** It was replaced on the server, as asked with [Push.force], leaving commits there behind or moving a tag. */
    Forced,

    /** It was removed from the server. */
    Deleted,

    /**
     * Refused before sending: the server has commits it would leave behind, as `git push` refuses a push that is not a
     * fast-forward. Fetch and merge them first, or push with [Push.force].
     */
    NotFastForward,

    /**
     * Refused before sending: the server has a commit this repository does not, so whether pushing would leave it behind
     * cannot be told. Fetch first, as `git push` says.
     */
    FetchFirst,

    /** Refused before sending: forced, and the server no longer has what [Push.expected] said, as git's lease is "stale". */
    Stale,

    /** Refused before sending: a tag the server already has, which moves only with [Push.force]. */
    AlreadyExists,

    /** Refused before sending: a deletion of something the server does not have. */
    NothingToDelete,

    /**
     * Refused before sending: an atomic push, in which another reference was refused here, so none was sent, as
     * `git push --atomic` reports "atomic push failed".
     */
    AtomicPushFailed,

    /**
     * The server refused it, for the reason it gave, such as a hook of its own, a protected branch, or deleting where it
     * does not allow deleting.
     */
    RefusedByServer,
}

/** How far a push has got; see [Repository.push]. */
class PushProgress internal constructor(
    /** How many objects have been sent. */
    val objectsSent: Long,
    /** How many objects the push sends. */
    val objects: Long,
    /** How many bytes of objects have been sent. */
    val bytesSent: Long,
) {
    override fun toString(): String = "$objectsSent of $objects objects, $bytesSent bytes"
}
