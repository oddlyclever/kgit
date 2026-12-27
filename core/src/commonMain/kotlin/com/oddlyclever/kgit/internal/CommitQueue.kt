package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.TreeEntry

/** Commits waiting their turn: the newest first, and of those with one date the one that was added first. A binary heap. */
internal class CommitQueue {
    /** What a commit has at the path its history is limited to, kept so that it is looked up once. */
    class Found(val commit: Commit, val entry: TreeEntry?)

    private class Waiting(val commit: Commit, val found: Found?, val order: Long) {
        val time: Long = commit.committer.at.epochSeconds
        fun isBefore(other: Waiting): Boolean = if (time != other.time) time > other.time else order < other.order
    }

    private val heap = ArrayList<Waiting>()
    private var added = 0L

    fun add(commit: Commit, found: Found? = null) {
        heap += Waiting(commit, found, added++)
        var at = heap.lastIndex
        while (at > 0) {
            val above = (at - 1) / 2
            if (!heap[at].isBefore(heap[above])) break
            swap(at, above)
            at = above
        }
    }

    /** Takes the next one out, or returns null when there is none. */
    fun next(): Pair<Commit, Found?>? {
        if (heap.isEmpty()) return null
        swap(0, heap.lastIndex)
        val first = heap.removeAt(heap.lastIndex)
        var at = 0
        while (true) {
            var best = at
            for (below in 2 * at + 1..minOf(2 * at + 2, heap.lastIndex)) if (heap[below].isBefore(heap[best])) best = below
            if (best == at) break
            swap(at, best)
            at = best
        }
        return first.commit to first.found
    }

    private fun swap(a: Int, b: Int) {
        val held = heap[a]
        heap[a] = heap[b]
        heap[b] = held
    }
}
