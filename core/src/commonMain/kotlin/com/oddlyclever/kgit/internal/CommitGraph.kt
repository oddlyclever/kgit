package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage

/**
 * git's commit-graph file, version 1, as `git commit-graph write` writes it without `--split` and as `git gc` leaves
 * it: written from git's description of the format, not from its code.
 *
 * The file is `CGPH`, its version, the hash version, the number of chunks and of base graphs (none), a table of chunks
 * and where each starts, the chunks, and a SHA-1 of everything before. The chunks are, in git's order:
 * - `OIDF`, for each first byte of an id, how many commits have an id that begins at or below it;
 * - `OIDL`, the commits' ids, in order;
 * - `CDAT`, for each commit, its tree, its first two parents by their place in `OIDL`, and its topological level with
 *   its commit time;
 * - `GDA2`, for each commit, how far its corrected commit date is past its commit time, with `GDO2` for the few too far
 *   to fit in 31 bits;
 * - `EDGE`, the parents past the first of a commit that has more than two.
 *
 * Changed-path Bloom filters are not written; git uses a graph without them, and its `gc` writes none unless asked.
 */
internal object CommitGraph {
    private const val SIGNATURE = 0x43475048 // CGPH
    private const val OIDF = 0x4f494446
    private const val OIDL = 0x4f49444c
    private const val CDAT = 0x43444154
    private const val GDA2 = 0x47444132
    private const val GDO2 = 0x47444f32
    private const val EDGE = 0x45444745
    private const val PARENT_NONE = 0x70000000
    private const val OCTOPUS = 0x80000000.toInt()
    private const val LAST_EDGE = 0x80000000.toInt()
    private const val LEVEL_MAX = 0x3fffffff
    private const val OFFSET_MAX = 0x7fffffffL

    /** The commit-graph of [commits], which must hold every parent of each. */
    fun write(commits: Collection<Commit>): ByteArray {
        val sorted = commits.sortedBy { it.id }
        val place = HashMap<ObjectId, Int>(sorted.size * 2)
        sorted.forEachIndexed { i, commit -> place[commit.id] = i }
        val levels = IntArray(sorted.size)
        val corrected = LongArray(sorted.size)
        // Parents before children, without recursion, so a long history cannot overflow the stack.
        val done = BooleanArray(sorted.size)
        for (start in sorted.indices) {
            if (done[start]) continue
            val stack = ArrayDeque<Int>().apply { addLast(start) }
            while (stack.isNotEmpty()) {
                val at = stack.last()
                if (done[at]) {
                    stack.removeLast()
                    continue
                }
                val waiting = sorted[at].parents.map { place.getValue(it) }.filter { !done[it] }
                if (waiting.isNotEmpty()) {
                    waiting.forEach(stack::addLast)
                    continue
                }
                val commit = sorted[at]
                val parents = commit.parents.map { place.getValue(it) }
                levels[at] = ((parents.maxOfOrNull { levels[it] } ?: 0) + 1).coerceAtMost(LEVEL_MAX)
                corrected[at] = maxOf(timeOf(commit), (parents.maxOfOrNull { corrected[it] } ?: Long.MIN_VALUE) + 1)
                done[at] = true
                stack.removeLast()
            }
        }

        val fanout = ByteArray(256 * 4)
        var count = 0
        var next = 0
        for (b in 0 until 256) {
            while (next < sorted.size && (sorted[next].id.toByteArray()[0].toInt() and 0xff) <= b) next++
            count = next
            put(fanout, b * 4, count)
        }
        val ids = ByteArray(sorted.size * ObjectId.SIZE)
        sorted.forEachIndexed { i, commit -> commit.id.toByteArray().copyInto(ids, i * ObjectId.SIZE) }
        val edges = ArrayList<Int>()
        val data = ByteArray(sorted.size * (ObjectId.SIZE + 16))
        val generations = ByteArray(sorted.size * 4)
        val overflows = ArrayList<Long>()
        sorted.forEachIndexed { i, commit ->
            val at = i * (ObjectId.SIZE + 16)
            commit.tree.toByteArray().copyInto(data, at)
            val parents = commit.parents.map { place.getValue(it) }
            put(data, at + 20, parents.getOrNull(0) ?: PARENT_NONE)
            put(data, at + 24, when {
                parents.size <= 1 -> PARENT_NONE
                parents.size == 2 -> parents[1]
                else -> OCTOPUS or edges.size
            })
            if (parents.size > 2) parents.drop(1).forEachIndexed { k, p -> edges += if (k == parents.size - 2) p or LAST_EDGE else p }
            val time = timeOf(commit)
            put(data, at + 28, (levels[i] shl 2) or ((time ushr 32).toInt() and 3))
            put(data, at + 32, time.toInt())
            val offset = corrected[i] - time
            if (offset > OFFSET_MAX) {
                put(generations, i * 4, OCTOPUS or overflows.size)
                overflows += offset
            } else {
                put(generations, i * 4, offset.toInt())
            }
        }

        val chunks = buildList {
            add(OIDF to fanout)
            add(OIDL to ids)
            add(CDAT to data)
            add(GDA2 to generations)
            if (overflows.isNotEmpty()) add(GDO2 to ByteArray(overflows.size * 8).also { b -> overflows.forEachIndexed { i, v -> putLong(b, i * 8, v) } })
            if (edges.isNotEmpty()) add(EDGE to ByteArray(edges.size * 4).also { b -> edges.forEachIndexed { i, v -> put(b, i * 4, v) } })
        }
        val header = 8 + (chunks.size + 1) * 12
        val size = header + chunks.sumOf { it.second.size } + ObjectId.SIZE
        val out = ByteArray(size)
        put(out, 0, SIGNATURE)
        out[4] = 1
        out[5] = 1
        out[6] = chunks.size.toByte()
        out[7] = 0
        var offset = header.toLong()
        chunks.forEachIndexed { i, (id, bytes) ->
            put(out, 8 + i * 12, id)
            putLong(out, 12 + i * 12, offset)
            bytes.copyInto(out, offset.toInt())
            offset += bytes.size
        }
        putLong(out, 12 + chunks.size * 12, offset)
        Sha1().apply { update(out, 0, size - ObjectId.SIZE) }.digest().copyInto(out, size - ObjectId.SIZE)
        return out
    }

    /**
     * The commits the commit-graph files in [objectsDirectory] name: the single file and every file of a split chain.
     * Null when there are none; a file kgit cannot read names, as far as it knows, every commit, so that it is replaced.
     */
    suspend fun named(storage: GitStorage, objectsDirectory: String, limits: GitLimits): Set<ObjectId>? {
        val files = files(storage, objectsDirectory)
        if (files.isEmpty()) return null
        val named = HashSet<ObjectId>()
        for (file in files) {
            if (file.endsWith("/commit-graph-chain")) continue
            val bytes = storage.readWhole(file, limits) ?: continue
            named += idsIn(bytes) ?: return null
        }
        return named
    }

    /** Every commit-graph file there is, the chain's list included. */
    suspend fun files(storage: GitStorage, objectsDirectory: String): List<String> = buildList {
        val single = "$objectsDirectory/info/commit-graph"
        if (storage.kind(single) == StorageKind.File) add(single)
        val chain = "$objectsDirectory/info/commit-graphs"
        if (storage.kind(chain) == StorageKind.Directory) {
            for (name in storage.list(chain).sorted()) {
                if (name == "commit-graph-chain" || (name.startsWith("graph-") && name.endsWith(".graph"))) add("$chain/$name")
            }
        }
    }

    /** Removes the split chain and its files, leaving the single file alone. */
    suspend fun removeChain(storage: WritableGitStorage, objectsDirectory: String) {
        for (file in files(storage, objectsDirectory)) if (!file.endsWith("/info/commit-graph")) bestEffort { storage.remove(file) }
    }

    /** The ids a graph file's `OIDL` holds, or null for a file that is not one kgit can read. */
    private fun idsIn(bytes: ByteArray): List<ObjectId>? {
        if (bytes.size < 8 || int(bytes, 0) != SIGNATURE) return null
        val chunks = bytes[6].toInt() and 0xff
        if (8 + (chunks + 1) * 12 > bytes.size) return null
        for (i in 0 until chunks) {
            if (int(bytes, 8 + i * 12) != OIDL) continue
            val from = long(bytes, 12 + i * 12)
            val to = long(bytes, 12 + (i + 1) * 12)
            if (from < 0 || to > bytes.size || to < from || (to - from) % ObjectId.SIZE != 0L) return null
            return (from until to step ObjectId.SIZE.toLong()).map { ObjectId.fromBytes(bytes, it.toInt()) }
        }
        return null
    }

    private fun timeOf(commit: Commit): Long = commit.committer.at.epochSeconds

    private fun put(to: ByteArray, at: Int, value: Int) {
        to[at] = (value ushr 24).toByte()
        to[at + 1] = (value ushr 16).toByte()
        to[at + 2] = (value ushr 8).toByte()
        to[at + 3] = value.toByte()
    }

    private fun putLong(to: ByteArray, at: Int, value: Long) {
        put(to, at, (value ushr 32).toInt())
        put(to, at + 4, value.toInt())
    }

    private fun int(from: ByteArray, at: Int): Int =
        ((from[at].toInt() and 0xff) shl 24) or ((from[at + 1].toInt() and 0xff) shl 16) or ((from[at + 2].toInt() and 0xff) shl 8) or (from[at + 3].toInt() and 0xff)

    private fun long(from: ByteArray, at: Int): Long = (int(from, at).toLong() shl 32) or (int(from, at + 4).toLong() and 0xffffffffL)
}
