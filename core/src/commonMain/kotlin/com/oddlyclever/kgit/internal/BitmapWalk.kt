package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.damaged

/**
 * A pack's objects by position, and for some commits everything each reaches, ready-made: a [PackBitmap] git or kgit
 * wrote, or the bitmaps being built for a pack just written.
 */
internal interface Positions {
    /** How many objects the pack holds. */
    val count: Int

    /** The position of [id] in the pack, or -1 when the pack does not hold it. */
    fun positionOf(id: ObjectId): Int

    /** Adds to [into] everything the commit at [position] reaches, when it has a bitmap, and says whether it had. */
    fun addReachable(position: Int, into: Bits): Boolean
}

/**
 * What a walk with bitmaps found: the pack's objects as [bits], and the objects outside the pack, each with its kind and
 * the path it was first reached by, in the order found.
 */
internal class Reached(val bits: Bits, val outside: LinkedHashMap<ObjectId, PackItem>)

/**
 * Everything [starts] reach, as `git rev-list --objects` lists it, using the bitmaps of [positions] where a commit has
 * one: a commit with a bitmap is not walked, and neither is a tree already counted, since everything below it is too.
 * Objects outside the pack, loose or in another pack, are walked as without bitmaps.
 *
 * History is not followed past [shallow]. A start that is not here is passed over. Any other object that is not here is
 * passed over when [missingAllowed], as in a partial clone or for what a server says it has, and is damage otherwise.
 *
 * @throws BitmapDamaged when a bitmap turns out to be wrong, so that the caller counts without bitmaps instead.
 */
internal suspend fun walkReachable(
    objects: ObjectDatabase,
    positions: Positions,
    starts: Collection<ObjectId>,
    shallow: Set<ObjectId>,
    missingAllowed: Boolean,
): Reached {
    val bits = Bits(positions.count)
    val outside = LinkedHashMap<ObjectId, PackItem>()

    class Waiting(val id: ObjectId, val path: String, val start: Boolean)
    val waiting = ArrayDeque<Waiting>()
    for (start in starts.distinct().reversed()) waiting.addLast(Waiting(start, "", true))

    fun counted(id: ObjectId, position: Int) = if (position >= 0) bits[position] else id in outside

    fun count(id: ObjectId, position: Int, kind: ObjectKind, path: String) {
        if (position >= 0) bits.set(position) else outside[id] = PackItem(id, kind, path)
    }

    suspend fun here(id: ObjectId, start: Boolean): Boolean {
        if (objects.contains(id)) return true
        if (start || missingAllowed) return false
        damaged("Object $id is reachable and not in the repository")
    }

    while (waiting.isNotEmpty()) {
        val next = waiting.removeLast()
        val id = next.id
        val position = positions.positionOf(id)
        if (counted(id, position)) continue
        if (position >= 0 && positions.addReachable(position, bits)) continue
        if (position < 0 && !here(id, next.start)) continue
        when (val found = objects.read(id)) {
            is Commit -> {
                count(id, position, ObjectKind.Commit, "")
                if (id !in shallow) for (parent in found.parents.reversed()) waiting.addLast(Waiting(parent, "", false))
                waiting.addLast(Waiting(found.tree, "", false))
            }
            is Tag -> {
                count(id, position, ObjectKind.Tag, "")
                waiting.addLast(Waiting(found.target, "", false))
            }
            is Tree -> {
                count(id, position, ObjectKind.Tree, next.path)
                for (entry in found.entries.reversed()) {
                    val at = if (next.path.isEmpty()) entry.name else "${next.path}/${entry.name}"
                    when (entry.mode) {
                        FileMode.Directory -> waiting.addLast(Waiting(entry.id, at, false))
                        // A submodule's commit is in another repository.
                        FileMode.Submodule -> {}
                        else -> {
                            val file = positions.positionOf(entry.id)
                            if (counted(entry.id, file)) continue
                            if (file < 0 && !here(entry.id, false)) continue
                            count(entry.id, file, ObjectKind.Blob, at)
                        }
                    }
                }
            }
            else -> count(id, position, ObjectKind.Blob, next.path)
        }
    }
    return Reached(bits, outside)
}

/** [PackBitmap] as [Positions]. */
internal fun PackBitmap.positions(): Positions = object : Positions {
    override val count: Int get() = this@positions.count
    override fun positionOf(id: ObjectId): Int = this@positions.positionOf(id)
    override fun addReachable(position: Int, into: Bits): Boolean = this@positions.addReachable(position, into)
}
