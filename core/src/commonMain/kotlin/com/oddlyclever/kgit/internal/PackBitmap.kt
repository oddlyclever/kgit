package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ewah.EwahBitmap
import com.oddlyclever.kgit.ewah.EwahException
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import kotlin.coroutines.cancellation.CancellationException

/**
 * A pack's bitmap index, as git keeps it in a `.bitmap` file beside the pack: for some of the pack's commits, every
 * object of the pack that commit reaches, one bit each, so that what a set of commits reaches is a few bitmaps joined
 * instead of a walk through every tree.
 *
 * Positions here are pack positions: the n-th object in the order the pack holds them, by where each starts. The
 * index orders the same objects by id, and git's `.rev` file, or the positions themselves, turn one order into the
 * other.
 *
 * A bitmap is never needed for a right answer, and one that is not exactly right would give a wrong one, so anything
 * unexpected in it, a checksum, a count, a flag or a bit out of place, makes it unusable: [load] returns null and
 * the objects are counted without it.
 */
internal class PackBitmap private constructor(
    /** How many objects the pack holds. */
    val count: Int,
    /** Every id, in the index's order, [ObjectId.SIZE] bytes each. */
    private val ids: ByteArray,
    /** The index position of the object at each pack position. */
    private val indexAt: IntArray,
    /** The pack position of the object at each index position. */
    private val packAt: IntArray,
    /** The commits, trees, files and tags, by pack position. */
    private val types: Array<Bits>,
    /** What each commit with a bitmap reaches, by the commit's pack position. */
    private val commits: Map<Int, EwahBitmap>,
    /** The hash of the path each object was found at, by index position, or null where the file keeps none. */
    private val hashes: IntArray?,
) {
    /** How many commits have a bitmap. */
    val commitsWithBitmaps: Int get() = commits.size

    /** The commits that have a bitmap. */
    fun bitmapped(): List<ObjectId> = commits.keys.map { idAt(it) }

    /** Whether the commit at [position] has a bitmap. */
    fun hasBitmap(position: Int): Boolean = position in commits

    /** The pack position of [id], or -1 when the pack does not hold it. */
    fun positionOf(id: ObjectId): Int {
        val key = id.toByteArray()
        var low = 0
        var high = count
        while (low < high) {
            val middle = (low + high) ushr 1
            val order = compare(middle, key)
            when {
                order < 0 -> low = middle + 1
                order > 0 -> high = middle
                else -> return packAt[middle]
            }
        }
        return -1
    }

    fun idAt(position: Int): ObjectId = ObjectId.fromBytes(ids, indexAt[position] * ObjectId.SIZE)

    fun kindAt(position: Int): ObjectKind = when {
        types[COMMITS][position] -> ObjectKind.Commit
        types[TREES][position] -> ObjectKind.Tree
        types[BLOBS][position] -> ObjectKind.Blob
        else -> ObjectKind.Tag
    }

    /** The objects of one kind, by pack position. */
    fun ofKind(kind: ObjectKind): Bits = types[
        when (kind) {
            ObjectKind.Commit -> COMMITS
            ObjectKind.Tree -> TREES
            ObjectKind.Blob -> BLOBS
            ObjectKind.Tag -> TAGS
        },
    ]

    /** The hash of the path the object at [position] was found at, as git computes it, or 0 where it is not known. */
    fun nameHashAt(position: Int): Int = hashes?.get(indexAt[position]) ?: 0

    /**
     * Adds to [into] everything the commit at [position] reaches, and says whether it has a bitmap to add. A bitmap that
     * names an object past the pack's end, or leaves out the commit itself, is damage.
     */
    fun addReachable(position: Int, into: Bits): Boolean {
        val bitmap = commits[position] ?: return false
        var own = false
        val iterator = bitmap.iterator()
        while (iterator.hasNext()) {
            val bit = iterator.next()
            if (bit >= count) throw BitmapDamaged("A bitmap names object $bit of a pack of $count")
            if (bit == position) own = true
            into.set(bit)
        }
        if (!own) throw BitmapDamaged("The bitmap of the commit at $position leaves it out")
        return true
    }

    private fun compare(index: Int, key: ByteArray): Int {
        val at = index * ObjectId.SIZE
        for (i in 0 until ObjectId.SIZE) {
            val a = ids[at + i].toInt() and 0xff
            val b = key[i].toInt() and 0xff
            if (a != b) return a - b
        }
        return 0
    }

    companion object {
        private const val COMMITS = 0
        private const val TREES = 1
        private const val BLOBS = 2
        private const val TAGS = 3

        const val SIGNATURE = 0x4249544d // BITM
        const val FULL_DAG = 0x1
        const val HASH_CACHE = 0x4
        const val LOOKUP_TABLE = 0x10

        /** How far back git lets a bitmap be stored as the difference from an earlier one. */
        const val MOST_XOR_OFFSET = 160

        private const val HEADER = 12 + ObjectId.SIZE
        private const val REVERSE_SIGNATURE = 0x52494458 // RIDX

        /**
         * The bitmap of the pack at [path], given without its `.pack`, or null when there is none or it cannot be used:
         * damaged, for another pack, of a version or with a section kgit does not know, or larger than [limits] let a
         * file be.
         */
        suspend fun load(storage: GitStorage, path: String, index: PackIndex, limits: GitLimits): PackBitmap? {
            try {
                val bytes = storage.readWhole("$path.bitmap", limits) ?: return null
                val count = index.count
                if (count > limits.maxObjectCount || count > Int.MAX_VALUE - 64) return null
                val n = count.toInt()
                val checksum = index.packChecksum()
                val ids = index.allIds()
                val indexAt = reverseIndex(storage, path, index, limits, checksum) ?: return null
                return parse(bytes, n, checksum, ids, indexAt)
            } catch (e: CancellationException) {
                throw e
            } catch (_: GitException) {
                return null
            } catch (_: BitmapDamaged) {
                return null
            }
        }

        /**
         * The bitmap in [bytes], for a pack of [count] objects whose checksum is [checksum], or null when it is not one
         * that can be used.
         */
        fun parse(bytes: ByteArray, count: Int, checksum: ObjectId, ids: ByteArray, indexAt: IntArray): PackBitmap? {
            try {
                if (bytes.size < HEADER + ObjectId.SIZE) return null
                if (bytes.int32(0) != SIGNATURE) return null
                val version = ((bytes[4].toInt() and 0xff) shl 8) or (bytes[5].toInt() and 0xff)
                val flags = ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
                // Pseudo-merges and anything newer change where the sections are; a bitmap with them is not read.
                if (version != 1 || flags and FULL_DAG == 0 || flags and (FULL_DAG or HASH_CACHE or LOOKUP_TABLE).inv() != 0) return null
                val entries = bytes.uint32(8)
                if (entries > count) return null
                if (ObjectId.fromBytes(bytes, 12) != checksum) return null
                val body = bytes.size - ObjectId.SIZE
                val sha1 = Sha1().apply { update(bytes, 0, body) }
                if (!sha1.digest().contentEquals(bytes.copyOfRange(body, bytes.size))) return null

                val hashesAt = body - if (flags and HASH_CACHE != 0) count.toLong() * 4 else 0L
                val tableAt = hashesAt - if (flags and LOOKUP_TABLE != 0) entries * 16 else 0L
                if (tableAt < HEADER) return null

                var at = HEADER
                val types = Array(4) {
                    val read = EwahBitmap.deserialize(bytes, at)
                    at += read.bytesRead
                    if (at > tableAt) return null
                    Bits.of(read.bitmap, count) ?: return null
                }
                // Each object is of exactly one kind.
                val all = Bits(count)
                var total = 0
                for (type in types) {
                    all.or(type)
                    total += type.cardinality
                }
                if (total != count || all.cardinality != count) return null

                val packAt = IntArray(count)
                for (position in 0 until count) packAt[indexAt[position]] = position
                val stored = ArrayList<EwahBitmap>(entries.toInt())
                val commits = HashMap<Int, EwahBitmap>()
                for (i in 0 until entries.toInt()) {
                    if (at + 6 > tableAt) return null
                    val objectIndex = bytes.uint32(at)
                    val xor = bytes[at + 4].toInt() and 0xff
                    at += 6
                    if (objectIndex >= count || xor > i || xor > MOST_XOR_OFFSET) return null
                    val read = EwahBitmap.deserialize(bytes, at)
                    at += read.bytesRead
                    if (at > tableAt) return null
                    val bitmap = if (xor == 0) read.bitmap else read.bitmap xor stored[i - xor]
                    stored += bitmap
                    val position = packAt[objectIndex.toInt()]
                    if (!types[COMMITS][position] || commits.put(position, bitmap) != null) return null
                }
                if (at.toLong() != tableAt) return null

                val hashes = if (flags and HASH_CACHE != 0) IntArray(count) { bytes.int32(hashesAt.toInt() + it * 4) } else null
                return PackBitmap(count, ids, indexAt, packAt, types, commits, hashes)
            } catch (_: EwahException) {
                return null
            } catch (_: IndexOutOfBoundsException) {
                return null
            }
        }

        /**
         * The index position of each object, in the pack's order: from git's `.rev` file where there is one that is
         * whole and for this pack, and from the pack positions otherwise. Null when the index is damaged.
         */
        private suspend fun reverseIndex(storage: GitStorage, path: String, index: PackIndex, limits: GitLimits, checksum: ObjectId): IntArray? {
            val count = index.count.toInt()
            storage.readWhole("$path.rev", limits)?.let { bytes -> readReverse(bytes, count, checksum)?.let { return it } }
            val positions = index.allPositions()
            val order = (0 until count).sortedBy { positions[it] }.toIntArray()
            for (i in 1 until count) if (positions[order[i]] == positions[order[i - 1]]) return null
            return order
        }

        /** The index positions a `.rev` file lists, or null when it is not whole, not for this pack or not a permutation. */
        fun readReverse(bytes: ByteArray, count: Int, checksum: ObjectId): IntArray? {
            if (bytes.size.toLong() != 12L + count * 4L + 2 * ObjectId.SIZE) return null
            if (bytes.int32(0) != REVERSE_SIGNATURE || bytes.int32(4) != 1 || bytes.int32(8) != 1) return null
            val tail = 12 + count * 4
            if (ObjectId.fromBytes(bytes, tail) != checksum) return null
            val sha1 = Sha1().apply { update(bytes, 0, tail + ObjectId.SIZE) }
            if (!sha1.digest().contentEquals(bytes.copyOfRange(tail + ObjectId.SIZE, bytes.size))) return null
            val seen = BooleanArray(count)
            val out = IntArray(count)
            for (i in 0 until count) {
                val value = bytes.uint32(12 + i * 4)
                if (value >= count || seen[value.toInt()]) return null
                seen[value.toInt()] = true
                out[i] = value.toInt()
            }
            return out
        }
    }
}

/** A bitmap found wrong while it was being used: it is set aside, and the objects counted without it. */
internal class BitmapDamaged(message: String) : Exception(message)

/**
 * The hash git keeps for the path an object was found at, so that objects at similar paths sort together when deltas
 * are chosen: the last characters count most, so files ending in `.kt` gather. Every byte but white space is folded in,
 * each new one in the top eight bits and the rest shifted down two, as git's bitmap format describes it.
 */
internal fun nameHash(path: String): Int {
    var hash = 0
    for (byte in path.encodeToByteArray()) {
        val c = byte.toInt() and 0xff
        if (c == ' '.code || c in 0x09..0x0d) continue
        hash = (hash ushr 2) + (c shl 24)
    }
    return hash
}
