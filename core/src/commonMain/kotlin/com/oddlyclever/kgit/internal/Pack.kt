package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.tooLarge
import com.oddlyclever.kgit.unsupported
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An object as it is stored: its kind and its contents, not yet checked against an id. */
internal class RawObject(val kind: ObjectKind, val contents: ByteArray)

/** A pack and its index. */
internal class Pack private constructor(val reader: PackReader, val index: PackIndex) {
    /** The object at [position], rebuilt from its deltas if it is stored as any. */
    suspend fun read(position: Long): RawObject = reader.read(position)

    private val bitmapLock = Mutex()
    private var bitmapRead = false
    private var bitmap: PackBitmap? = null

    /**
     * The pack's bitmap index, read the first time it is asked for, or null when it has none that can be used. [path] is
     * where the pack is, without its `.pack`.
     */
    suspend fun bitmap(storage: GitStorage, path: String, limits: GitLimits): PackBitmap? = bitmapLock.withLock {
        if (!bitmapRead) {
            bitmap = PackBitmap.load(storage, path, index, limits)
            bitmapRead = true
        }
        bitmap
    }

    /** Sets the bitmap aside, found wrong while it was used: it is not used again while the pack is open. */
    suspend fun bitmapDamaged() = bitmapLock.withLock {
        bitmap = null
        bitmapRead = true
    }

    /** Lets go of the bitmap's memory; it is read again when next asked for. */
    suspend fun forgetBitmap() = bitmapLock.withLock {
        if (bitmap != null) {
            bitmap = null
            bitmapRead = false
        }
    }

    private val layoutLock = Mutex()
    private var layout: Layout? = null

    /** Where each object begins, in the pack's order, and its place in the index: what tells where one ends. */
    private class Layout(val positions: LongArray, val indexes: IntArray)

    private suspend fun layout(): Layout = layoutLock.withLock {
        layout ?: run {
            val positions = index.allPositions()
            val order = positions.indices.sortedBy { positions[it] }.toIntArray()
            Layout(LongArray(order.size) { positions[order[it]] }, order)
        }.also { layout = it }
    }

    /**
     * The object at [position] as it is stored: its header, its compressed bytes and, for a delta, its base's id, for
     * copying into another pack without rebuilding it.
     */
    suspend fun stored(position: Long): StoredObject {
        val entry = reader.stored(position)
        val layout = layout()
        val slot = layout.positions.indexOfSorted(position)
        if (slot < 0) damaged("${reader.path} has no object at $position")
        val end = if (slot + 1 < layout.positions.size) layout.positions[slot + 1] else reader.end
        val baseId = when {
            entry.baseId != null -> entry.baseId
            entry.type == PackReader.OFFSET_DELTA -> {
                val at = layout.positions.indexOfSorted(entry.base)
                if (at < 0) damaged("${reader.path} has a delta whose base is not where it says, at $position")
                index.idAtIndex(layout.indexes[at].toLong())
            }
            else -> null
        }
        return StoredObject(this, position, end, entry.type, entry.size, entry.data, baseId, index.crcAt(layout.indexes[slot].toLong()))
    }

    companion object {
        private const val MAGIC = 0x5041434b // PACK

        /** Opens the pack at [path], which is given without its `.pack` and `.idx`. */
        suspend fun open(path: String, files: FileCache, limits: GitLimits, bases: DeltaBases): Pack {
            val index = PackIndex.open(files.file("$path.idx"))
            val file = files.file("$path.pack")
            val header = file.read(0, PackReader.HEADER.toInt())
            if (header.int32(0) != MAGIC) damaged("${file.path} is not a pack")
            val version = header.uint32(4)
            if (version != 2L && version != 3L) unsupported("${file.path} is a pack of version $version")
            if (header.uint32(8) != index.count) damaged("${file.path} holds ${header.uint32(8)} objects and its index ${index.count}")
            return Pack(PackReader(file, limits, bases, index::find), index)
        }
    }
}

/**
 * Reads the objects of a pack, wherever they are in it: in a repository with its index, or one just received, which has
 * none yet.
 *
 * @param locate where in the pack the object with an id is, or -1, for a delta whose base is named by its id. It may
 *   throw instead, to say the base is not known yet.
 */
internal class PackReader(
    private val file: CachedFile,
    private val limits: GitLimits,
    private val bases: DeltaBases,
    private val locate: suspend (ObjectId) -> Long,
) {
    internal class Entry(val type: Int, val size: Long, val data: Long, val base: Long, val baseId: ObjectId?)

    /** Where the pack is, for messages. */
    val path: String get() = file.path

    /** The entry at [position] as it is stored, unread: its type, size, where its compressed bytes begin, and its base. */
    suspend fun stored(position: Long): Entry = entry(position)

    /** [count] of the pack's bytes from [position], as they are. */
    suspend fun bytes(position: Long, count: Int): ByteArray = file.read(position, count)

    /** Inflates the [size] bytes stored at [position], failing as damaged where they are not a whole stream of that size. */
    suspend fun inflate(position: Long, size: Int): ByteArray = file.inflate(position, size, end)

    /**
     * The object at [position], rebuilt from its deltas if it is stored as any. [remember] keeps it as a base for those
     * read next, which is right when reading a pack in order, and then it must not be changed.
     */
    suspend fun read(position: Long, remember: Boolean = false): RawObject {
        // Down to an object stored whole, remembering the deltas on the way; then back up through them.
        val deltas = ArrayList<Entry>()
        val places = ArrayList<Long>()
        var at = position
        var made: RawObject
        while (true) {
            val known = bases.get(this, at)
            if (known != null) {
                // The application may do as it likes with what it is given, so it is never given the one kept.
                made = if (deltas.isEmpty()) RawObject(known.kind, known.contents.copyOf()) else known
                break
            }
            val entry = entry(at)
            if (entry.size > limits.maxObjectBytes) tooLarge("An object is ${entry.size} bytes, and the limit is ${limits.maxObjectBytes}")
            val kind = ObjectKind.ofPackType(entry.type)
            if (kind != null) {
                made = RawObject(kind, file.inflate(entry.data, entry.size.toInt(), end))
                if (deltas.isNotEmpty()) bases.put(this, at, made)
                break
            }
            if (deltas.size == limits.maxDeltaDepth) tooLarge("An object is stored as more than ${limits.maxDeltaDepth} deltas")
            deltas += entry
            places += at
            if (entry.baseId == null) {
                at = entry.base
            } else {
                // A pack in a repository holds every base it needs; only one on its way over the network may not.
                at = locate(entry.baseId)
                if (at < 0) damaged("${file.path} has a delta whose base it does not hold")
            }
        }
        for (i in deltas.indices.reversed()) {
            val delta = file.inflate(deltas[i].data, deltas[i].size.toInt(), end)
            made = RawObject(made.kind, Delta.apply(made.contents, delta, limits.maxObjectBytes))
            if (i > 0 || remember) bases.put(this, places[i], made)
        }
        return made
    }

    /** Where the objects end and the pack's own checksum begins. */
    val end: Long get() = file.size - ObjectId.SIZE

    private suspend fun entry(position: Long): Entry {
        if (position < HEADER || position >= end) damaged("${file.path} has no object at $position")
        // The longest there is, kind and size and then a base's id; zeros past the end of the file end any number there.
        val bytes = file.read(position, minOf(LONGEST_ENTRY.toLong(), file.size - position).toInt()).copyOf(LONGEST_ENTRY)
        var at = 0
        var byte = bytes[at++].toInt() and 0xff
        val type = byte shr 4 and 7
        var size = (byte and 0x0f).toLong()
        var shift = 4
        while (byte and 0x80 != 0) {
            if (shift > 53) damaged("${file.path} has a size that cannot be, at $position")
            byte = bytes[at++].toInt() and 0xff
            size = size or ((byte and 0x7f).toLong() shl shift)
            shift += 7
        }
        var base = 0L
        var baseId: ObjectId? = null
        when (type) {
            OFFSET_DELTA -> {
                byte = bytes[at++].toInt() and 0xff
                var back = (byte and 0x7f).toLong()
                while (byte and 0x80 != 0) {
                    if (back > (Long.MAX_VALUE shr 8)) damaged("${file.path} has an offset that cannot be, at $position")
                    byte = bytes[at++].toInt() and 0xff
                    back = (back + 1 shl 7) or (byte and 0x7f).toLong()
                }
                base = position - back
                if (back == 0L || base < HEADER) damaged("${file.path} has a delta without a base, at $position")
            }
            REFERENCE_DELTA -> {
                baseId = ObjectId.fromBytes(bytes, at)
                at += ObjectId.SIZE
            }
        }
        return Entry(type, size, position + at, base, baseId)
    }

    companion object {
        const val HEADER = 12L
        private const val LONGEST_ENTRY = 32
        const val OFFSET_DELTA = 6
        const val REFERENCE_DELTA = 7
    }
}

/**
 * An object as one of the repository's packs stores it, for copying into a new pack as it is, as git's `pack-objects`
 * reuses what packs hold: [type] is git's pack type, a delta's among them, [size] the size of what its compressed
 * bytes hold, which for a delta is the delta's own, and [baseId] a delta's base.
 */
internal class StoredObject(
    val pack: Pack,
    private val position: Long,
    private val end: Long,
    val type: Int,
    val size: Long,
    private val data: Long,
    val baseId: ObjectId?,
    private val crc: Int?,
) {
    /** The kind of object it is, or null for a delta, whose kind is its base's. */
    val kind: ObjectKind? get() = ObjectKind.ofPackType(type)

    /**
     * Its compressed bytes, checked as git checks what it reuses: against the checksum the pack's index keeps of them,
     * or, where the index keeps none, by inflating them. Null when they fail, or are too large to hold, and so must not
     * be copied.
     */
    suspend fun checkedData(limits: GitLimits): ByteArray? {
        val length = end - position
        if (length <= 0 || length > Int.MAX_VALUE || size > limits.maxObjectBytes) return null
        return try {
            val whole = pack.reader.bytes(position, length.toInt())
            if (crc != null) {
                val check = Crc32().apply { update(whole) }
                if (check.value != crc) return null
            } else {
                pack.reader.inflate(data, size.toInt())
            }
            whole.copyOfRange((data - position).toInt(), whole.size)
        } catch (e: GitException) {
            null
        }
    }
}

/** Where [value] is in this array, sorted from least, or -1 when it is not there. */
private fun LongArray.indexOfSorted(value: Long): Int {
    var low = 0
    var high = size - 1
    while (low <= high) {
        val middle = (low + high) ushr 1
        val here = this[middle]
        when {
            here < value -> low = middle + 1
            here > value -> high = middle - 1
            else -> return middle
        }
    }
    return -1
}

/** Objects that others were just rebuilt from, since their neighbours are usually wanted next. */
internal class DeltaBases(private val mostBytes: Int) {
    private data class Key(val pack: PackReader, val position: Long)

    private val lock = Mutex()
    private val known = LinkedHashMap<Key, RawObject>()
    private var bytes = 0L

    suspend fun get(pack: PackReader, position: Long): RawObject? = lock.withLock {
        val key = Key(pack, position)
        known.remove(key)?.also { known[key] = it }
    }

    suspend fun put(pack: PackReader, position: Long, made: RawObject): Unit = lock.withLock {
        if (made.contents.size > mostBytes / 4) return
        val key = Key(pack, position)
        known.remove(key)?.let { bytes -= it.contents.size }
        known[key] = made
        bytes += made.contents.size
        while (bytes > mostBytes) known.remove(known.keys.first())?.let { bytes -= it.contents.size }
    }

    suspend fun clear(): Unit = lock.withLock {
        known.clear()
        bytes = 0
    }
}
