package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.TreeEntry

/**
 * Where a tree belongs in another, for git's subtree merges: the other side moved down into a directory of this one, or
 * a directory of the other side taken up as the whole, as git's `subtree` strategy and `-X subtree` find it. Written
 * from git's documented behaviour and its scoring of how alike two trees are, not from its code.
 *
 * Two trees are scored entry by entry, by name: an entry only one has costs 1000 for a directory, 500 for a link and 50
 * for a file; one both have with different contents costs 100 where one is a directory and the other not, 50 where one
 * is a link and the other not, and 5 otherwise; and one both have the same is worth 1000 for a directory, 500 for a link
 * and 250 for a file.
 */
internal class Subtrees(private val objects: ObjectDatabase) {
    /** How to move the other side's files so they line up with this side's. */
    sealed interface Shift {
        /** As they are. */
        data object None : Shift

        /** Into [prefix], this side's files elsewhere kept as they are. */
        class Down(val prefix: String) : Shift

        /** Only those in [prefix], taken out of it. */
        class Up(val prefix: String) : Shift
    }

    /** The other side, tree [two], moved to line up with this side, tree [one], by the best guess, as `subtree` guesses. */
    suspend fun guess(one: ObjectId, two: ObjectId): Shift {
        val whole = score(one, two)
        val down = Best(whole, "")
        // A directory of one that looks like two: two goes down into it.
        match(one, two, down, "", DEPTH)
        val up = Best(whole, "")
        // A directory of two that looks like one: only it is taken.
        match(two, one, up, "", DEPTH)
        if (down.score < up.score) return if (up.path.isEmpty()) Shift.None else Shift.Up(up.path)
        return if (down.path.isEmpty()) Shift.None else Shift.Down(down.path)
    }

    /** The other side, tree [two], moved by [prefix] to line up with this side, tree [one], as `-X subtree=<prefix>` moves it. */
    suspend fun by(one: ObjectId, two: ObjectId, prefix: String): Shift {
        val path = prefix.trim('/')
        if (path.isEmpty()) return Shift.None
        val inOne = directoryAt(one, path)
        val inTwo = directoryAt(two, path)
        var candidate = (if (inOne != null) 1 else 0) or (if (inTwo != null) 2 else 0)
        if (candidate == 3) {
            var best = score(one, two)
            candidate = 0
            score(inOne!!, two).let { if (it > best) { candidate = 1; best = it } }
            score(inTwo!!, one).let { if (it > best) candidate = 2 }
        }
        return when (candidate) {
            1 -> Shift.Down(path)
            2 -> Shift.Up(path)
            else -> Shift.None
        }
    }

    private class Best(var score: Int, var path: String)

    private suspend fun match(one: ObjectId, two: ObjectId, best: Best, base: String, depth: Int) {
        for (entry in objects.tree(one).entries) {
            if (entry.mode != FileMode.Directory) continue
            val score = score(entry.id, two)
            if (best.score < score) {
                best.score = score
                best.path = base + entry.name
            }
            if (depth > 0) match(entry.id, two, best, "$base${entry.name}/", depth - 1)
        }
    }

    private suspend fun directoryAt(tree: ObjectId, path: String): ObjectId? {
        var here: Tree = objects.tree(tree)
        var id = tree
        for (part in path.split('/')) {
            val entry = here.entry(part)?.takeIf { it.mode == FileMode.Directory } ?: return null
            id = entry.id
            here = objects.tree(id)
        }
        return id
    }

    /** How alike trees [a] and [b] are, as git scores them. */
    suspend fun score(a: ObjectId, b: ObjectId): Int {
        val one = objects.tree(a).entries.sortedWith(ORDER)
        val two = objects.tree(b).entries.sortedWith(ORDER)
        var i = 0
        var j = 0
        var score = 0
        while (i < one.size || j < two.size) {
            val cmp = when {
                i >= one.size -> 1
                j >= two.size -> -1
                else -> ORDER.compare(one[i], two[j])
            }
            when {
                cmp < 0 -> score += missing(one[i++].mode)
                cmp > 0 -> score += missing(two[j++].mode)
                else -> {
                    val x = one[i++]
                    val y = two[j++]
                    score += if (x.id == y.id) matches(x.mode, y.mode) else differs(x.mode, y.mode)
                }
            }
        }
        return score
    }

    private companion object {
        const val DEPTH = 2

        /** Tree order, a directory's name read with a `/` after it, as git orders entries. */
        val ORDER = Comparator<TreeEntry> { x, y ->
            val a = x.nameBytes + if (x.mode == FileMode.Directory) byteArrayOf('/'.code.toByte()) else ByteArray(0)
            val b = y.nameBytes + if (y.mode == FileMode.Directory) byteArrayOf('/'.code.toByte()) else ByteArray(0)
            var k = 0
            while (k < a.size && k < b.size) {
                val d = (a[k].toInt() and 0xff) - (b[k].toInt() and 0xff)
                if (d != 0) return@Comparator d
                k++
            }
            a.size - b.size
        }

        fun missing(mode: FileMode) = when (mode) {
            FileMode.Directory -> -1000
            FileMode.SymbolicLink -> -500
            else -> -50
        }

        fun differs(m1: FileMode, m2: FileMode) = when {
            (m1 == FileMode.Directory) != (m2 == FileMode.Directory) -> -100
            (m1 == FileMode.SymbolicLink) != (m2 == FileMode.SymbolicLink) -> -50
            else -> -5
        }

        fun matches(m1: FileMode, m2: FileMode) = when {
            (m1 == FileMode.Directory) != (m2 == FileMode.Directory) -> -100
            (m1 == FileMode.SymbolicLink) != (m2 == FileMode.SymbolicLink) -> -50
            m1 == FileMode.Directory -> 1000
            m1 == FileMode.SymbolicLink -> 500
            else -> 250
        }

        /** [files] of the other side moved by [shift], [ours] standing in for what lies outside a directory it moves into. */
        fun shifted(shift: Shift, files: Map<String, TreeFile>, ours: Map<String, TreeFile>): Map<String, TreeFile> = when (shift) {
            Shift.None -> files
            is Shift.Down -> HashMap<String, TreeFile>().apply {
                for ((path, file) in ours) if (path != shift.prefix && !path.startsWith(shift.prefix + "/")) put(path, file)
                for ((path, file) in files) put(shift.prefix + "/" + path, file)
            }
            is Shift.Up -> files.filterKeys { it.startsWith(shift.prefix + "/") }.mapKeys { it.key.substring(shift.prefix.length + 1) }
        }
    }

    /** [files] of the other side moved by [shift], this side's [ours] kept outside the directory it moves into. */
    fun apply(shift: Shift, files: Map<String, TreeFile>, ours: Map<String, TreeFile>): Map<String, TreeFile> = shifted(shift, files, ours)
}
