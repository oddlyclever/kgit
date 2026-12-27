package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.ConflictStyle
import com.oddlyclever.kgit.DiffAlgorithm
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind

/**
 * The merge git's `resolve` and `octopus` strategies make of one branch: what git's three-way `read-tree --aggressive`
 * settles is taken, path by path, and what is left is merged as `git merge-one-file` merges it, with no renames followed.
 * Written from what those document and do, not from their code.
 *
 * Path by path, with the ancestors' versions, ours and theirs:
 * - ours and theirs the same, or one side what an ancestor had and the other not: the side that changed;
 * - removed on one side and as an ancestor had it on the other, or removed on both: removed;
 * - otherwise a conflict, recorded as git records it, the first ancestor that has the path at stage 1, and merged as
 *   `merge-one-file` merges it. Text both sides changed is merged line by line, by Myers' algorithm with conflicts
 *   joined as `git merge-file` joins them, and is clean only where nothing conflicts and both kept the mode. Text both
 *   added differently is merged against nothing, as git merges it where it has the empty file, and is never clean; where
 *   git does not have it, git's merge fails and leaves ours, and so does this. A link or a submodule both changed, a
 *   removal against a change, and a binary file are conflicts, ours left in the working tree.
 */
internal class SimpleMerge(
    private val objects: ObjectDatabase,
    private val style: ConflictStyle,
    private val oursLabel: String,
    private val theirsLabel: String,
) {
    /** What the merge made, in the shape [TreeMerge.Outcome] has, so it is written the same way. */
    suspend fun merge(bases: List<Map<String, TreeFile>>, ours: Map<String, TreeFile>, theirs: Map<String, TreeFile>): TreeMerge.Outcome {
        val out = TreeMerge.Outcome()
        val paths = HashSet<String>().apply {
            addAll(ours.keys)
            addAll(theirs.keys)
            bases.forEach { addAll(it.keys) }
        }.sorted()
        for (path in paths) {
            val a = ours[path]
            val r = theirs[path]
            val ancestors = bases.map { it[path] }
            if (a == r) {
                if (a != null) out.clean[path] = a
                continue
            }
            val headMatch = ancestors.any { it == a }
            val remoteMatch = ancestors.any { it == r }
            if (remoteMatch && !headMatch) {
                if (a != null) out.clean[path] = a
                continue
            }
            if (headMatch && !remoteMatch) {
                if (r != null) out.clean[path] = r
                continue
            }
            oneFile(out, path, ancestors.firstOrNull { it != null }, a, r)
        }
        return out
    }

    /** A path read-tree left in conflict, as `git merge-one-file` takes it. */
    private suspend fun oneFile(out: TreeMerge.Outcome, path: String, base: TreeFile?, ours: TreeFile?, theirs: TreeFile?) {
        out.stages[path] = arrayOf(base, ours, theirs)
        out.kinds[path] = "content"
        ours?.let { out.shown[path] = it }
        if (ours == null || theirs == null) return
        val special = listOf(ours, theirs).any { it.first == FileMode.SymbolicLink || it.first == FileMode.Submodule }
        if (ours.second == theirs.second || special) return
        if (base == null && !objects.contains(EMPTY_BLOB)) return
        val baseBytes = base?.let { bytes(it.second) } ?: ByteArray(0)
        val oursBytes = bytes(ours.second)
        val theirsBytes = bytes(theirs.second)
        if (TreeMerge.binary(baseBytes) || TreeMerge.binary(oursBytes) || TreeMerge.binary(theirsBytes)) return
        val merged = TextMerge(baseBytes, oursBytes, theirsBytes, DiffAlgorithm.Myers, style, alnum = true)
        val id = objects.insert(ObjectKind.Blob, merged.text(oursLabel, "base", theirsLabel))
        out.shown[path] = ours.first to id
        if (merged.clean && base != null && ours.first == theirs.first) {
            out.stages.remove(path)
            out.kinds.remove(path)
            out.shown.remove(path)
            out.clean[path] = ours.first to id
        }
    }

    private suspend fun bytes(id: ObjectId): ByteArray = (objects.read(id) as? Blob)?.bytes ?: ByteArray(0)

    companion object {
        /** The empty file's id, which git's `merge-one-file` merges two files added differently against. */
        val EMPTY_BLOB = ObjectId.parse("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")
    }
}
