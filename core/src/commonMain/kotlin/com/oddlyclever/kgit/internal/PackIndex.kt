package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.unsupported

/**
 * A pack's index: where in the pack each object is, in order of object id. Versions 1 and 2.
 *
 * Only the 256 counts at its start are kept; a lookup reads what it needs, so an index of any size costs the same.
 */
internal class PackIndex private constructor(
    private val file: CachedFile,
    private val version: Int,
    /** How many of the ids begin with a byte no greater than the index. */
    private val upTo: LongArray,
) {
    /** How many objects there are. */
    val count: Long get() = upTo[255]

    /** Where [id] is in the pack, or -1 when it is not there. */
    suspend fun find(id: ObjectId): Long {
        val first = id.toByteArray()[0].toInt() and 0xff
        val index = firstNotBelow(id, if (first == 0) 0 else upTo[first - 1], upTo[first])
        return if (index < upTo[first] && idAt(index) == id) position(index) else -1
    }

    /** Where [id] is among the index's ids, which are in order, or -1 when it is not there. */
    suspend fun indexOf(id: ObjectId): Long {
        val first = id.toByteArray()[0].toInt() and 0xff
        val index = firstNotBelow(id, if (first == 0) 0 else upTo[first - 1], upTo[first])
        return if (index < upTo[first] && idAt(index) == id) index else -1
    }

    /** Every id, in order, [ObjectId.SIZE] bytes each, one after another. */
    suspend fun allIds(): ByteArray {
        val total = count.toInt()
        val out = ByteArray(total * ObjectId.SIZE)
        var index = 0
        val piece = 4096
        while (index < total) {
            val take = minOf(piece, total - index)
            if (version == 1) {
                val bytes = file.read(COUNTS + index * 24L, take * 24)
                for (i in 0 until take) bytes.copyInto(out, (index + i) * ObjectId.SIZE, i * 24 + 4, i * 24 + 24)
            } else {
                file.read(HEADER + COUNTS + index * 20L, take * 20).copyInto(out, index * ObjectId.SIZE)
            }
            index += take
        }
        return out
    }

    /** Where each object is in the pack, in the order of the ids. */
    suspend fun allPositions(): LongArray {
        val total = count.toInt()
        if (version == 1) return LongArray(total) { position(it.toLong()) }
        val out = LongArray(total)
        val offsets = HEADER + COUNTS + count * 24
        var index = 0
        val piece = 8192
        while (index < total) {
            val take = minOf(piece, total - index)
            val bytes = file.read(offsets + index * 4L, take * 4)
            for (i in 0 until take) {
                val position = bytes.uint32(i * 4)
                out[index + i] = if (position < BEYOND) position else position(index.toLong() + i)
            }
            index += take
        }
        return out
    }

    /** The checksum of the pack the index is for, which the index keeps near its end. */
    suspend fun packChecksum(): ObjectId = ObjectId.fromBytes(file.read(file.size - CHECKSUMS, ObjectId.SIZE))

    /** Up to [most] ids that begin as [low] and end no later than [high]. */
    suspend fun between(low: ObjectId, high: ObjectId, most: Int): List<ObjectId> = buildList {
        var index = firstNotBelow(low, 0, count)
        while (index < count && size < most) {
            val id = idAt(index++)
            if (id > high) break
            add(id)
        }
    }

    /** Every id, in order, read a piece at a time. */
    suspend fun forEach(action: suspend (ObjectId) -> Unit) {
        val piece = 4096L
        var index = 0L
        while (index < count) {
            val take = minOf(piece, count - index)
            if (version == 1) {
                val bytes = file.read(COUNTS + index * 24, (take * 24).toInt())
                for (i in 0 until take.toInt()) action(ObjectId.fromBytes(bytes, i * 24 + 4))
            } else {
                val bytes = file.read(HEADER + COUNTS + index * 20, (take * 20).toInt())
                for (i in 0 until take.toInt()) action(ObjectId.fromBytes(bytes, i * 20))
            }
            index += take
        }
    }

    /** The id at [index], in the index's own order, which is by id. */
    suspend fun idAtIndex(index: Long): ObjectId = idAt(index)

    /**
     * The checksum, CRC-32, a version 2 index keeps of the bytes of the object at [index] as they are stored in the pack,
     * its header included; null in version 1, which keeps none.
     */
    suspend fun crcAt(index: Long): Int? = if (version == 1) null else file.read(HEADER + COUNTS + count * 20 + index * 4, 4).int32(0)

    private suspend fun firstNotBelow(id: ObjectId, from: Long, to: Long): Long {
        var low = from
        var high = to
        while (low < high) {
            val middle = (low + high) / 2
            if (idAt(middle) < id) low = middle + 1 else high = middle
        }
        return low
    }

    private suspend fun idAt(index: Long): ObjectId = ObjectId.fromBytes(
        file.read(if (version == 1) COUNTS + index * 24 + 4 else HEADER + COUNTS + index * 20, 20),
    )

    private suspend fun position(index: Long): Long {
        if (version == 1) return file.read(COUNTS + index * 24, 4).uint32(0)
        // After the ids and a checksum for each, 4 bytes each, and then 8 for those past 2 GiB.
        val offsets = HEADER + COUNTS + count * 24
        val position = file.read(offsets + index * 4, 4).uint32(0)
        if (position < BEYOND) return position
        val large = file.read(offsets + count * 4 + (position - BEYOND) * 8, 8)
        val value = (large.uint32(0) shl 32) or large.uint32(4)
        if (value < 0) damaged("${file.path} places an object past any file's end")
        return value
    }

    companion object {
        private const val HEADER = 8L
        private const val COUNTS = 1024L
        private const val CHECKSUMS = 40L
        private const val BEYOND = 0x80000000L
        private const val MAGIC = 0xff744f63.toInt()

        suspend fun open(file: CachedFile): PackIndex {
            val start = file.read(0, HEADER.toInt())
            val version = if (start.int32(0) == MAGIC) start.int32(4) else 1
            if (version != 1 && version != 2) unsupported("${file.path} is a pack index of version $version")

            val counts = file.read(if (version == 1) 0 else HEADER, COUNTS.toInt())
            val upTo = LongArray(256) { counts.uint32(it * 4) }
            for (i in 1 until 256) if (upTo[i] < upTo[i - 1]) damaged("${file.path} has counts that go down")

            val count = upTo[255]
            val least = if (version == 1) COUNTS + count * 24 + CHECKSUMS else HEADER + COUNTS + count * 28 + CHECKSUMS
            val fits = if (version == 1) file.size == least else file.size >= least && (file.size - least) % 8 == 0L && file.size - least <= count * 8
            if (!fits) damaged("${file.path} is not the size of an index of $count objects")
            return PackIndex(file, version, upTo)
        }
    }
}
