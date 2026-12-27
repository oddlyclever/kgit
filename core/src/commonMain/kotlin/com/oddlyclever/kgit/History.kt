package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.CommitQueue
import com.oddlyclever.kgit.internal.Shallow
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The commits that led to others. See [Repository.history].
 */
class History internal constructor(
    private val storage: GitStorage,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val files: RepositoryFiles,
) {
    /** [from] and what led to it; see the function that takes several. */
    fun from(from: ObjectId, path: String? = null, since: Instant? = null, until: Instant? = null, limit: Int? = null): Flow<Commit> =
        from(listOf(from), path, since, until, limit)

    /**
     * The commits [from] names and everything that led to them, each once, in the order `git log` gives them: the newest
     * first by the committer's date, and never reading ahead further than that order needs.
     *
     * Nothing is read until the flow is collected, and no more than is collected: `take(20)` on a history of a million
     * commits reads about twenty. Collecting it again starts again.
     *
     * A repository cloned without all of its history ends where what it has ends.
     *
     * @param from commits, or tags that lead to commits.
     * @param path only commits that changed this file, or anything in this directory. As in git, a merge that took the
     *   path as it was on one side is left out, and only that side is followed. Finding each may mean reading many.
     * @param since no commit before this moment, and nothing that led to one.
     * @param until no commit after this moment, though what led to it is still looked at.
     * @param limit this many commits at most.
     * @throws IllegalArgumentException if [limit] is negative.
     */
    fun from(
        from: List<ObjectId>,
        path: String? = null,
        since: Instant? = null,
        until: Instant? = null,
        limit: Int? = null,
    ): Flow<Commit> {
        require(limit == null || limit >= 0) { "limit is $limit" }
        val wanted = path?.trim('/')?.ifEmpty { null }
        return flow {
            if (limit == 0) return@flow
            val shallow = shallow()
            val queue = CommitQueue()
            val seen = HashSet<ObjectId>()
            for (id in from) objects.commit(id).let { if (seen.add(it.id)) queue.add(it) }

            var given = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val (commit, found) = queue.next() ?: break
                val at = commit.committer.at
                if (since != null && at < since) continue

                val parents = if (commit.id in shallow) emptyList() else commit.parents
                var changed = true
                var followed = parents
                var known: List<CommitQueue.Found> = emptyList()
                if (wanted != null) {
                    val mine = found ?: look(commit, wanted)
                    if (parents.isEmpty()) {
                        changed = mine.entry != null
                    } else {
                        known = parents.map { id -> look(objects.commit(id), wanted) }
                        // The first that has the path as it is here explains it, and the others are not followed.
                        val same = known.indexOfFirst { it.entry.sameAs(mine.entry) }
                        if (same >= 0) {
                            changed = false
                            followed = listOf(parents[same])
                            known = listOf(known[same])
                        }
                    }
                }
                followed.forEachIndexed { i, id ->
                    if (seen.add(id)) queue.add(known.getOrNull(i)?.commit ?: parent(commit, id), known.getOrNull(i))
                }
                if (!changed || until != null && at > until) continue
                emit(commit)
                if (++given == limit) return@flow
            }
        }
    }

    private suspend fun parent(commit: Commit, id: ObjectId): Commit =
        objects.read(id) as? Commit ?: damaged("Commit ${commit.id} has a parent that is not a commit")

    private suspend fun look(commit: Commit, path: String): CommitQueue.Found =
        CommitQueue.Found(commit, files.entry(objects.tree(commit.tree), path))

    private fun TreeEntry?.sameAs(other: TreeEntry?): Boolean =
        if (this == null || other == null) this == null && other == null else id == other.id && mode == other.mode

    /** The commits a shallow clone stopped at: their parents are named and not there. */
    private suspend fun shallow(): Set<ObjectId> = Shallow.read(storage, commonDirectory, limits)
}
