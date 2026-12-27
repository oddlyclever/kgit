package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ewah.EwahBitmap
import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind

/**
 * Writes the bitmap index of a pack just written, in git's `.bitmap` format, version 1, with a name-hash cache and no
 * lookup table, which git reads and need not have.
 *
 * Which commits get a bitmap is kgit's choice, made as git's documentation describes its own: every commit a reference
 * names, every one of the most recent, and then fewer the older they are, so that a walk from any commit soon meets one
 * that has a bitmap. They need not be the commits git would choose. Each bitmap is stored as the difference from one
 * of the few before it where that is smaller, as git stores them.
 *
 * What a commit reaches is taken from [previous], the bitmaps of the packs being replaced, where one of them has a bitmap
 * for that commit, as git builds a new bitmap from the old: each bit is moved to where its object now is, so the result
 * is the same as walking, and a commit's trees are read only where no old bitmap covers it. An old bitmap found wrong
 * while it is used, or naming an object the new pack does not hold, is set aside and the commit walked instead.
 *
 * Returns the file's bytes and how many old bitmaps were used, or null when the pack is not one a bitmap can be written
 * for: one with an object that reaches outside it.
 *
 * @param placed each object written, with where in the pack it starts.
 * @param items each object's kind and the path it was reached by, by id.
 * @param tips the commits references name, which always get a bitmap.
 * @param previous the bitmaps of the packs being replaced, which may be used and are never trusted further than their
 *   bits can be placed in the new pack.
 * @param mostBytes how much memory the bitmaps may take while they are built, uncompressed: fewer commits get one
 *   when the pack is large.
 */
internal suspend fun writeBitmap(
    objects: ObjectDatabase,
    placed: List<Pair<ObjectId, Long>>,
    items: Map<ObjectId, PackItem>,
    tips: Collection<ObjectId>,
    checksum: ObjectId,
    previous: List<PackBitmap> = emptyList(),
    mostBytes: Long = MOST_BITMAP_BYTES,
): WrittenBitmap? {
    val count = placed.size
    if (count == 0) return null
    val byPack = placed.sortedBy { it.second }
    val position = HashMap<ObjectId, Int>(count * 2)
    byPack.forEachIndexed { i, (id, _) -> position[id] = i }
    val byIndex = placed.map { it.first }.sorted()

    val types = Array(4) { Bits(count) }
    for ((i, entry) in byPack.withIndex()) {
        val kind = items[entry.first]?.kind ?: return null
        types[kindSlot(kind)].set(i)
    }

    // The commits, newest first, and which of them get a bitmap.
    val commits = ArrayList<Pair<ObjectId, Long>>()
    types[0].forEach { i ->
        val id = byPack[i].first
        val commit = objects.read(id) as? Commit ?: return null
        commits += id to commit.committer.at.epochSeconds
    }
    commits.sortWith(compareByDescending<Pair<ObjectId, Long>> { it.second }.thenBy { it.first })
    val tipSet = tips.toHashSet()
    val most = maxOf(MOST_RECENT.toLong(), mostBytes / ((count + 7) / 8 + 1)).toInt()
    val chosen = LinkedHashSet<ObjectId>()
    for ((id, _) in commits) if (id in tipSet && chosen.size < most) chosen += id
    for ((i, entry) in commits.withIndex()) {
        if (chosen.size >= most) break
        val every = when {
            i < MOST_RECENT -> 1
            i < NEARER -> NEAR_SPACING
            else -> FAR_SPACING
        }
        if (i % every == 0) chosen += entry.first
    }

    // Oldest first, so that a commit's bitmap is built from those of the commits before it where they have one.
    val order = commits.asReversed().map { it.first }.filter { it in chosen }
    val built = HashMap<Int, Bits>()
    val reuse = Reuse(previous, count, position, byPack)
    val positions = object : Positions {
        override val count: Int get() = count
        override fun positionOf(id: ObjectId): Int = position[id] ?: -1
        override fun addReachable(position: Int, into: Bits): Boolean {
            into.or(built[position] ?: reuse.reached(position) ?: return false)
            return true
        }
    }
    for (id in order) {
        val reached = walkReachable(objects, positions, listOf(id), emptySet(), missingAllowed = false)
        if (reached.outside.isNotEmpty()) return null
        built[position.getValue(id)] = reached.bits
    }

    val indexOf = HashMap<ObjectId, Int>(count * 2)
    byIndex.forEachIndexed { i, id -> indexOf[id] = i }

    val pieces = ArrayList<ByteArray>()
    pieces += bigEndian(PackBitmap.SIGNATURE) + byteArrayOf(0, 1) + byteArrayOf(0, (PackBitmap.FULL_DAG or PackBitmap.HASH_CACHE).toByte()) +
        bigEndian(order.size) + checksum.toByteArray()
    for (type in types) pieces += type.toEwah().serialize()
    val previous = ArrayList<EwahBitmap>()
    for (id in order) {
        val bitmap = built.getValue(position.getValue(id)).toEwah()
        var best = bitmap
        var offset = 0
        for (back in 1..minOf(MOST_XOR_TRIED, previous.size)) {
            val difference = bitmap xor previous[previous.size - back]
            if (difference.serializedSizeInBytes < best.serializedSizeInBytes) {
                best = difference
                offset = back
            }
        }
        previous += bitmap
        pieces += bigEndian(indexOf.getValue(id)) + byteArrayOf(offset.toByte(), 0) + best.serialize()
    }
    val hashes = ByteArray(count * 4)
    byIndex.forEachIndexed { i, id ->
        val hash = nameHash(items.getValue(id).path)
        bigEndian(hash).copyInto(hashes, i * 4)
    }
    pieces += hashes

    val sha1 = Sha1()
    pieces.forEach { sha1.update(it) }
    pieces += sha1.digest()
    val out = ByteArray(pieces.sumOf { it.size })
    var at = 0
    for (piece in pieces) {
        piece.copyInto(out, at)
        at += piece.size
    }
    return WrittenBitmap(out, reuse.used)
}

/** A bitmap index's [bytes], and how many of the old bitmaps were [reused] to build it. */
internal class WrittenBitmap(val bytes: ByteArray, val reused: Int)

/**
 * The old packs' bitmaps, for the new pack's positions: what a commit reaches, from the first old bitmap that has one
 * for it, with each bit moved to where its object is in the new pack.
 */
private class Reuse(
    private val previous: List<PackBitmap>,
    private val count: Int,
    private val position: Map<ObjectId, Int>,
    private val byPack: List<Pair<ObjectId, Long>>,
) {
    /** How many old bitmaps were used. */
    var used = 0
        private set

    /** Where each old pack's objects are in the new pack, by old position, -1 for one it does not hold; made when first wanted. */
    private val moved = arrayOfNulls<IntArray>(previous.size)
    private val setAside = BooleanArray(previous.size)
    private val found = HashMap<Int, Bits?>()

    /** What the commit at [at], a position in the new pack, reaches, by an old bitmap; null where none has it. */
    fun reached(at: Int): Bits? = found.getOrPut(at) { find(at) }

    private fun find(at: Int): Bits? {
        val id = byPack[at].first
        for ((i, old) in previous.withIndex()) {
            if (setAside[i]) continue
            val there = old.positionOf(id)
            if (there < 0 || !old.hasBitmap(there)) continue
            val bits = Bits(old.count)
            try {
                if (!old.addReachable(there, bits)) continue
            } catch (_: BitmapDamaged) {
                setAside[i] = true
                continue
            }
            val map = moved[i] ?: IntArray(old.count) { p -> position[old.idAt(p)] ?: -1 }.also { moved[i] = it }
            val now = Bits(count)
            var whole = true
            bits.forEach { p ->
                val to = map[p]
                if (to < 0) whole = false else now.set(to)
            }
            // What a commit in the new pack reaches is all in it, so an old bitmap naming something else is wrong.
            if (!whole) {
                setAside[i] = true
                continue
            }
            used++
            return now
        }
        return null
    }
}

private fun kindSlot(kind: ObjectKind): Int = when (kind) {
    ObjectKind.Commit -> 0
    ObjectKind.Tree -> 1
    ObjectKind.Blob -> 2
    ObjectKind.Tag -> 3
}

/** Every one of this many of the most recent commits gets a bitmap. */
private const val MOST_RECENT = 100

/** Up to this many commits back, one in every [NEAR_SPACING] does. */
private const val NEARER = 20_000
private const val NEAR_SPACING = 100

/** Beyond that, one in every [FAR_SPACING]. */
private const val FAR_SPACING = 1_000

/** How many of the bitmaps before one are tried as what it is stored as the difference from. */
private const val MOST_XOR_TRIED = 10

/** How much memory the uncompressed bitmaps may take while they are built. */
internal const val MOST_BITMAP_BYTES = 64L * 1024 * 1024
