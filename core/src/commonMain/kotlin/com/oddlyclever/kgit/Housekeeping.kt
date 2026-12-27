package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Repacking
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keeping a repository small, as `git gc` does. See [Repository.housekeeping].
 *
 * A repository that syncs for months keeps every object it was given or made: one file for each change staged or
 * committed here, and a pack for each fetch. Housekeeping expires old reflog entries, packs the objects together, each
 * stored as a delta of a similar one where that is smaller, removes what nothing reaches any more once it is old enough
 * that no one can still be writing it, and packs the branches and tags into one file.
 *
 * ```kotlin
 * if (repository.housekeeping.isNeeded()) {
 *     val result = repository.housekeeping.run()
 *     println("${result.bytesBefore} bytes before, ${result.bytesAfter} after")
 * }
 * repository.housekeeping.automatic = true   // or let kgit run it after a fetch or a commit, as git does
 * ```
 *
 * git can use the repository meanwhile: housekeeping takes git's own lock for it, so git's `gc` and kgit's never run at
 * once, and it removes only what it has packed, or what nothing reaches and has not changed for the grace period.
 */
class Housekeeping internal constructor(private val repacking: Repacking) {
    /**
     * Whether kgit runs housekeeping by itself, after a fetch or a commit, when [isNeeded] says it would be worth it, as
     * git does with `gc.auto`. False unless the application sets it: housekeeping can take a while in a large
     * repository, and runs before the fetch or commit returns. A failure there does not fail the fetch or commit, which
     * has succeeded; [run] reports it.
     */
    @Volatile
    var automatic: Boolean = false

    /**
     * Whether the repository has grown past git's own thresholds, so that [run] is worth its cost: more loose objects than
     * `gc.auto` says, 6,700 unless set, counted as git estimates them, or more packs than `gc.autoPackLimit`, 50 unless
     * set. A threshold of 0 or less turns it off, as in git.
     */
    suspend fun isNeeded(): Boolean = withContext(Dispatchers.Default) { repacking.isNeeded() }

    /**
     * Expires reflogs, packs, prunes and packs references, as `git gc` does, and says what it did.
     *
     * - Reflog entries are expired first, as [expireReflogs] does, unless [expireReflogs] is false here: what only an
     *   expired entry named then counts as reached by nothing.
     * - The objects anything reaches, from a branch, tag, remote branch or other reference, `HEAD` and git's other
     *   names for commits such as `MERGE_HEAD` and `ORIG_HEAD`, a reflog, an index, or what a stopped cherry-pick,
     *   revert or rebase still has to apply, in this checkout or another of the same repository, are packed into one
     *   new pack, each stored as a delta of a similar one where that is smaller. What the packs already store is kept
     *   as git's `gc` keeps it: a delta whose base is packed too is copied as it is, unless [reuseDeltas] is false or
     *   [aggressive], and the rest are looked for; a chain of deltas longer than `pack.depth` is broken. git verifies
     *   and reads the pack as its own. The loose objects and packs that held them are then
     *   removed, but a pack marked to be kept, a partial clone's packs from its remote, and git's cruft packs stay as
     *   they are.
     * - Objects nothing reaches are removed once they are older than [pruneOlderThan]; until then they stay, loose, since
     *   git or another program may be about to name them. On storage that cannot say when a file changed, they stay
     *   unless [pruneOlderThan] is zero.
     * - Branches, tags and other references kept one to a file are written into `packed-refs`.
     * - Where git would, a bitmap index is written beside the new pack: in a bare repository, or wherever
     *   `repack.writeBitmaps` is true, and only when the new pack holds everything reachable, so not with a pack that is
     *   kept, in a partial or shallow clone, or where objects are borrowed from another repository. It makes counting
     *   what a push sends a matter of joining a few bitmaps instead of walking the history the server has; git uses it
     *   as its own. Housekeeping itself still reads every tree, as git's does, since the paths it finds choose better
     *   deltas than a bitmap's hashes of them. Where the packs it replaces have bitmaps, git's or kgit's, a commit one of
     *   them covers takes what it reaches from there rather than from its trees, as git builds a bitmap, with the same
     *   result as building it from scratch; [HousekeepingResult.bitmapsReused] counts them.
     * - A reverse index, git's `.rev` file, is written beside the new pack, as git writes one, unless
     *   `pack.writeReverseIndex` is false.
     * - git's commit-graph is written, of every commit the references reach, the same file
     *   `git commit-graph write --reachable` writes, in place of any git left, a split chain included, as `git gc` does.
     *   Not where `core.commitGraph` or `gc.writeCommitGraph` is false, nor in a shallow repository, one with grafts or
     *   one with replacements, where git uses none; there a graph that names a commit housekeeping removed is removed, so
     *   git never trusts one that is wrong. It has no changed-path Bloom filters.
     *
     * The new pack is read back and every object checked before anything is removed. Cancelling it, or a failure, leaves
     * every object reachable; at worst some are in the new pack and an old one both.
     *
     * @param pruneOlderThan how old an object nothing reaches must be to be removed: `gc.pruneExpire` unless given, two
     *   weeks unless that is set. [Duration.ZERO] removes them all now, and [Duration.INFINITE] never.
     * @param expireReflogs whether to expire reflog entries first, as `git gc` does; true unless given.
     * @param reuseDeltas whether to keep the deltas the packs already store, as `git gc` does; false finds every delta
     *   afresh, as `git repack -f` does, which is slower and can find smaller ones.
     * @param aggressive whether to pack as `git gc --aggressive` does: every delta found afresh, looking further, through
     *   `gc.aggressiveWindow` objects, 250 unless set, with chains up to `gc.aggressiveDepth`, 50 unless set. Much slower,
     *   and worth it rarely.
     * @param progress told as objects are counted, compressed, written and pruned.
     * @throws GitException [GitFailure.Unsupported] when the storage cannot be written or the repository holds what kgit
     *   cannot keep track of, such as a split index; [GitFailure.Storage] when git's own `gc` is running, or a lock it
     *   needs is held; [GitFailure.Damaged] when an object something reaches is missing or damaged, in which case nothing
     *   is removed.
     */
    suspend fun run(
        pruneOlderThan: Duration? = null,
        expireReflogs: Boolean = true,
        reuseDeltas: Boolean = true,
        aggressive: Boolean = false,
        progress: ((HousekeepingProgress) -> Unit)? = null,
    ): HousekeepingResult = withContext(Dispatchers.Default + StoredObjects) { repacking.run(pruneOlderThan, expireReflogs, progress, reuseDeltas, aggressive) }

    /**
     * Expires reflog entries, as `git reflog expire --all` does, which `git gc` runs first, and returns how many went.
     * [run] does this itself; this is for expiring without packing.
     *
     * Each reference's entries older than `gc.reflogExpire`, 90 days unless set, go; so do those older than
     * `gc.reflogExpireUnreachable`, 30 days unless set, that name a commit its current value does not reach. For
     * `HEAD`, a commit any branch, tag or other reference reaches is reachable; a reflog whose reference is gone keeps
     * none of the latter. `gc.<pattern>.reflogExpire` and `gc.<pattern>.reflogExpireUnreachable` speak for the
     * references a pattern such as `refs/remotes/<anything>` matches, the first such pattern in the configuration deciding, and
     * what it leaves unset is never. `never` and `false` keep entries, `now` and `all` expire them, and an age is
     * written as git writes one, `90.days.ago`. Every reflog of the repository is expired, those of its other checkouts
     * too, each under its reference's lock; one whose reference git holds locked is left for the next time. An entry
     * is removed even when it is the newest, as git removes it, and the file stays.
     *
     * Where the defaults are left unset, kgit follows git's documentation, 90 and 30 days. Some versions of git behave
     * otherwise when neither is set, so set both where git and kgit must agree.
     *
     * @throws GitException [GitFailure.Unsupported] when the storage cannot be written, and the failures of reading
     *   the repository.
     */
    suspend fun expireReflogs(): Int = withContext(Dispatchers.Default + StoredObjects) { repacking.reflogs.run() }

    /** Runs housekeeping if [automatic] and [isNeeded], after something was written; a failure is not the caller's. */
    internal suspend fun afterWrite() {
        if (!automatic) return
        try {
            withContext(Dispatchers.Default) { if (repacking.isNeeded()) repacking.run(null, true, null) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: GitException) {
        }
    }
}

/** What [Housekeeping.run] did. */
class HousekeepingResult internal constructor(
    /** How many objects the new pack holds; 0 when there was nothing to pack and no pack was written. */
    val objectsPacked: Int,
    /** How many of them are stored as deltas of others. */
    val deltas: Int,
    /** How many packs were removed, their objects now in the new one. */
    val packsRemoved: Int,
    /** How many loose objects were removed, packed or pruned. */
    val looseRemoved: Int,
    /** How many objects nothing reached were removed, loose or from a pack. */
    val unreachableRemoved: Int,
    /** How many references were moved into `packed-refs`. */
    val referencesPacked: Int,
    /** How many reflog entries were expired; 0 when asked not to expire them. */
    val reflogEntriesExpired: Int,
    /** How many bytes the repository's objects took before: its packs, their indexes, and its loose objects. */
    val bytesBefore: Long,
    /** How many they take now. */
    val bytesAfter: Long,
    /** Whether a bitmap index was written for the new pack, as git writes one: see [Housekeeping.run]. */
    val bitmapWritten: Boolean = false,
    /**
     * How many of the new bitmap's commits took what they reach from the bitmaps of the packs it replaced, git's or
     * kgit's, rather than from reading their trees; 0 when there were none or no bitmap was written.
     */
    val bitmapsReused: Int = 0,
    /**
     * Whether git's commit-graph was written, of every commit the references reach, as `git gc` writes it; false where
     * `core.commitGraph` or `gc.writeCommitGraph` is false, or git would not use one: then any graph that names a commit
     * housekeeping removed is removed.
     */
    val commitGraphWritten: Boolean = false,
) {
    override fun toString(): String =
        "HousekeepingResult($objectsPacked packed, $deltas deltas, $packsRemoved packs and $looseRemoved loose removed, " +
            "$unreachableRemoved unreachable removed, $referencesPacked references packed, $reflogEntriesExpired reflog entries expired, " +
            "$bytesBefore to $bytesAfter bytes" + (if (bitmapWritten) ", bitmap written, $bitmapsReused old bitmaps reused" else "") +
            (if (commitGraphWritten) ", commit-graph written" else "") + ")"
}

/** How far [Housekeeping.run] has got: in [phase], [done] of [total]. */
class HousekeepingProgress internal constructor(
    val phase: HousekeepingPhase,
    val done: Long,
    /** How many there are in this phase, or 0 while that is not known yet. */
    val total: Long,
) {
    override fun toString(): String = "$phase $done/$total"
}

/** What [Housekeeping.run] is doing. */
enum class HousekeepingPhase {
    /** Finding what is reachable: [HousekeepingProgress.done] counts objects found. */
    Counting,

    /** Choosing deltas: objects looked at, of all to be packed. */
    Compressing,

    /** Writing the pack: objects written, of all. */
    Writing,

    /** Checking the pack, and removing what it replaces and what nothing reaches. */
    Pruning,
}
