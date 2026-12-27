package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind

/**
 * An object to write into a pack: its id and kind, and the path it was reached by, which tells which others it is
 * likely to resemble. An [external] one is not written: the reader of the pack has it already, and it is only offered
 * as a base for deltas, as a thin pack's are.
 */
internal class PackItem(val id: ObjectId, val kind: ObjectKind, val path: String, val external: Boolean = false) {
    internal var size = 0
    internal var delta: ByteArray? = null
    internal var base: PackItem? = null
    internal var depth = 0
    internal var offset = -1L

    /** How one of the repository's packs stores it, when [PackWriter] may copy that. */
    internal var stored: StoredObject? = null

    /** Whether it is written as the delta its pack stores, copied rather than found. */
    internal var reused = false

    /** The longest chain of reused deltas that ends at it, which any delta it becomes lengthens. */
    internal var below = 0
}

/** What [PackWriter] did: how many it wrote, how many as deltas, and how many bytes. */
internal class PackWritten(val count: Int, val deltas: Int, val bytes: Long, val checksum: ObjectId)

/**
 * Writes objects as a pack in git's version 2 layout, storing each as a delta of a similar one where that is smaller,
 * as git chooses them, and reusing what the repository's packs already store, as git's `pack-objects` does.
 *
 * Where [reuseDeltas], an object one of the repository's packs stores as a delta is written as that delta, its
 * compressed bytes copied as they are, when its base is written too or, for a thin pack, is one the reader has; it is
 * not looked at again. A chain of such deltas longer than [depth] is broken at every link past a multiple of it, as git
 * breaks them, and the links broken are looked for afresh. Where [reuseObjects], an object a pack stores whole that is
 * not made a delta is copied as it is too. What is copied is checked as git checks it, against the checksum the pack's
 * index keeps of it, and anything that fails is written from the object itself instead.
 *
 * The others are put in order by kind, by the hash git makes of the path they were reached by, in which its last
 * sixteen characters count and the last most, then by the path, and largest first, so that the versions of one file, and
 * files of one kind, lie together; each is then tried as a delta of the [window] before it of the same kind, and kept as
 * the smallest of those that are less than half its size, the more so the longer the chain it would extend. No chain is
 * longer than [depth]. Where [reuseDeltas], two objects from one pack are not tried against each other when the target
 * is stored whole there, since that pack's maker tried it already, as git skips them. That is git's way of choosing, as
 * its documentation describes it; what it finds is not the same deltas git finds, and need not be.
 *
 * Objects are written in the order given, each delta after its base, as an offset into the pack where [offsetDeltas]
 * allows and otherwise by the base's id; a delta of an external object always names it by id.
 */
internal class PackWriter(
    private val objects: ObjectDatabase,
    private val window: Int = DEFAULT_WINDOW,
    private val depth: Int = DEFAULT_DEPTH,
    private val offsetDeltas: Boolean = true,
    /** The most the window may hold, contents and what it knows of them; the oldest leave first past it. */
    private val windowMemory: Long = DEFAULT_WINDOW_MEMORY,
    /** An object larger than this is written whole, neither a delta nor a base. */
    private val largest: Long = DEFAULT_LARGEST,
    private val reuseDeltas: Boolean = true,
    private val reuseObjects: Boolean = true,
    private val limits: GitLimits = GitLimits(),
) {
    /** An object in the window, its contents read when it is first tried. */
    private inner class Slot(val item: PackItem) {
        private var read: ByteArray? = null
        private var index: DeltaIndex? = null
        suspend fun contents(): ByteArray = read ?: objects.readRaw(item.id).contents.also { read = it }
        suspend fun index(): DeltaIndex = index ?: DeltaIndex(contents()).also { index = it }
        val bytes: Long get() = (read?.size?.toLong() ?: 0L) + (index?.bytes ?: 0L)
    }

    /**
     * Chooses which of [items] to write as deltas, and of what: those its packs store as deltas first, then the rest by
     * looking. [progress] is told how many have been looked at, of how many.
     */
    suspend fun plan(items: List<PackItem>, progress: ((Long, Long) -> Unit)? = null) {
        val total = items.size.toLong()
        if (reuseDeltas || reuseObjects) {
            items.forEachIndexed { i, item ->
                if (!item.external) item.stored = objects.stored(item.id)
                if (progress != null && (i and 0xff == 0)) progress(0, total)
            }
        }
        if (reuseDeltas && depth > 0) reuseStoredDeltas(items)
        // Sizes first: the order depends on them. A pack says how large what it stores whole is without reading it.
        items.forEachIndexed { i, item ->
            if (!item.reused) {
                val whole = item.stored?.takeIf { it.kind == item.kind && it.size <= limits.maxObjectBytes }
                item.size = whole?.size?.toInt() ?: objects.readRaw(item.id).contents.size
            }
            if (progress != null && (i and 0xff == 0)) progress(0, total)
        }
        if (window <= 0 || depth <= 0) return
        val hashes = IntArray(items.size) { nameHash(items[it].path) }
        val order = items.indices.sortedWith(
            compareBy<Int> { kindOrder(items[it].kind) }
                .thenBy { hashes[it].toUInt() }
                .thenBy { items[it].path }
                // The other side's copy first, so that what is new is tried against it.
                .thenBy { if (items[it].external) 0 else 1 }
                .thenByDescending { items[it].size }
                .thenBy { it },
        )
        val slots = ArrayDeque<Slot>()
        var kind: ObjectKind? = null
        var looked = 0L
        for (i in order) {
            val item = items[i]
            looked++
            if (progress != null && (looked and 0xff == 0L || looked == total)) progress(looked, total)
            // A delta copied from its pack is neither tried nor a base to try, as git leaves its reused deltas out.
            if (item.reused) continue
            if (item.kind != kind) {
                slots.clear()
                kind = item.kind
            }
            if (item.kind == ObjectKind.Tag || item.size < SMALLEST || item.size > largest) continue
            val slot = Slot(item)
            if (!item.external) choose(slot, slots)
            slots.addLast(slot)
            while (slots.size > window) slots.removeFirst()
            // A base's contents and index are counted once they have been read and made.
            while (slots.size > 1 && slots.sumOf { it.bytes } > windowMemory) slots.removeFirst()
        }
    }

    /**
     * Marks each of [items] that one of the repository's packs stores as a delta of another being written, or of an
     * external one, to be written as that delta. A chain of them is broken at every link past a multiple of [depth],
     * and where stored deltas would go round in a circle, as two packs can make them, the circle is broken too.
     */
    private fun reuseStoredDeltas(items: List<PackItem>) {
        val byId = HashMap<ObjectId, PackItem>(items.size * 2)
        for (item in items) byId[item.id] = item
        val baseOf = HashMap<PackItem, PackItem>()
        for (item in items) {
            val stored = item.stored ?: continue
            if (stored.kind != null) continue
            val base = byId[stored.baseId ?: continue] ?: continue
            if (base !== item && base.kind == item.kind) baseOf[item] = base
        }
        // The depth of each along the chain of reused deltas it ends, 0 for one written whole or found afresh.
        val depthOf = HashMap<PackItem, Int>(baseOf.size * 2)
        for (start in baseOf.keys.toList()) {
            if (start in depthOf) continue
            val path = ArrayList<PackItem>()
            val onPath = HashSet<PackItem>()
            var at: PackItem = start
            var rootDepth = 0
            while (true) {
                val known = depthOf[at]
                if (known != null) {
                    rootDepth = known
                    break
                }
                val base = baseOf[at]
                if (base == null) {
                    depthOf[at] = 0
                    break
                }
                if (!onPath.add(at)) {
                    // Round in a circle: this one is found afresh, and the chain starts again from it.
                    baseOf.remove(at)
                    depthOf[at] = 0
                    path.removeAll { it === at }
                    break
                }
                path += at
                at = base
            }
            var below = rootDepth
            for (item in path.asReversed()) {
                if (item in depthOf) {
                    below = depthOf.getValue(item)
                    continue
                }
                below++
                if (below > depth) {
                    baseOf.remove(item)
                    below = 0
                }
                depthOf[item] = below
            }
        }
        for ((item, base) in baseOf) {
            item.reused = true
            item.base = base
            item.depth = depthOf.getValue(item)
        }
        // What hangs below each object written whole bounds the delta it may become.
        for ((item, _) in baseOf) {
            var root = item
            while (root.reused) root = root.base!!
            if (item.depth > root.below) root.below = item.depth
        }
    }

    private suspend fun choose(target: Slot, slots: ArrayDeque<Slot>) {
        val item = target.item
        var best: ByteArray? = null
        var bestSlot: Slot? = null
        for (s in slots.indices.reversed()) {
            val slot = slots[s]
            // Both from one pack, the target stored whole there: that pack's maker tried this pair already.
            if (reuseDeltas && !slot.item.external && sameStoredPack(item, slot.item)) continue
            if (slot.item.depth + 1 + item.below > depth) continue
            val limit = best?.let { it.size - 1 } ?: worthIt(item.size, slot.item.depth + item.below)
            if (limit <= 0) continue
            // A delta adds at least the bytes the target has beyond its base.
            if (item.size - slot.item.size >= limit) continue
            if (slot.item.size / 32 > item.size) continue
            val delta = slot.index().encode(target.contents(), limit) ?: continue
            best = delta
            bestSlot = slot
        }
        val delta = best ?: return
        val base = bestSlot!!
        // A delta is checked to make what it should before it is kept, so the pack never holds one that does not.
        if (!Delta.apply(base.contents(), delta, Int.MAX_VALUE).contentEquals(target.contents())) return
        item.delta = delta
        item.base = base.item
        item.depth = base.item.depth + 1
    }

    private fun sameStoredPack(target: PackItem, base: PackItem): Boolean {
        val stored = target.stored ?: return false
        return stored.kind != null && base.stored?.pack === stored.pack
    }

    /** The largest delta worth keeping for an object of [size] bytes on a base [baseDepth] deltas deep. */
    private fun worthIt(size: Int, baseDepth: Int): Int {
        val half = size / 2 - 20
        if (half <= 0) return 0
        return (half.toLong() * (depth - baseDepth) / depth).toInt()
    }

    /**
     * Writes those of [items] that are not external to [sink], in their order and each delta's base before it, after
     * [plan] has chosen the deltas. [written] is told of each object as it is written, with its place in the pack and
     * the checksum git's index keeps of its bytes there.
     */
    suspend fun write(
        items: List<PackItem>,
        sink: ByteSink,
        progress: ((Long, Long, Long) -> Unit)? = null,
        written: ((PackItem, Long, Int) -> Unit)? = null,
    ): PackWritten {
        val sha1 = Sha1()
        var bytes = 0L
        suspend fun out(data: ByteArray) {
            sha1.update(data)
            sink.write(data, 0, data.size)
            bytes += data.size
        }
        val count = items.count { !it.external }
        val total = count.toLong()
        out(byteArrayOf('P'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 'K'.code.toByte(), 0, 0, 0, 2) + bigEndian(count))
        var done = 0L
        var deltas = 0
        suspend fun entry(item: PackItem) {
            if (item.offset >= 0) return
            val base = item.base
            if (base != null && !base.external) entry(base)
            val crc = Crc32()
            val offset = bytes
            val delta = item.delta
            val header: ByteArray
            val data: ByteArray
            fun deltaHeader(base: PackItem, size: Long): ByteArray = if (offsetDeltas && !base.external) {
                objectHeader(PackReader.OFFSET_DELTA, size) + backwards(offset - base.offset)
            } else {
                objectHeader(PackReader.REFERENCE_DELTA, size) + base.id.toByteArray()
            }
            val stored = item.stored
            // What a pack stores is copied only once its checksum vouches for it; otherwise it is written afresh.
            val copied = when {
                item.reused || (reuseObjects && delta == null && stored?.kind == item.kind) -> stored?.checkedData(limits)
                else -> null
            }
            if (item.reused && base != null && copied != null) {
                deltas++
                data = copied
                header = deltaHeader(base, stored!!.size)
            } else if (!item.reused && delta != null && base != null) {
                deltas++
                data = Deflater.zlib(delta)
                header = deltaHeader(base, delta.size.toLong())
            } else if (!item.reused && copied != null) {
                data = copied
                header = objectHeader(stored!!.type, stored.size)
            } else {
                val raw = objects.readRaw(item.id)
                data = Deflater.zlib(raw.contents)
                header = objectHeader(raw.kind.packType, raw.contents.size.toLong())
            }
            crc.update(header, 0, header.size)
            crc.update(data, 0, data.size)
            out(header)
            out(data)
            item.offset = offset
            written?.invoke(item, offset, crc.value)
            done++
            progress?.invoke(done, total, bytes)
        }
        for (item in items) if (!item.external) entry(item)
        val digest = sha1.digest()
        sink.write(digest, 0, digest.size)
        return PackWritten(count, deltas, bytes + digest.size, ObjectId.fromBytes(digest))
    }

    companion object {
        const val DEFAULT_WINDOW = 10
        const val DEFAULT_DEPTH = 50
        const val DEFAULT_WINDOW_MEMORY = 64L * 1024 * 1024
        const val DEFAULT_LARGEST = 512L * 1024 * 1024

        /** Objects smaller than this are not worth a delta. */
        private const val SMALLEST = 50

        private fun kindOrder(kind: ObjectKind): Int = when (kind) {
            ObjectKind.Commit -> 0
            ObjectKind.Tree -> 1
            ObjectKind.Blob -> 2
            ObjectKind.Tag -> 3
        }
    }
}

/** A pack entry's header: its type and size, seven bits a byte after the first four, each byte saying whether more follow. */
internal fun objectHeader(type: Int, size: Long): ByteArray {
    val out = ArrayList<Byte>()
    var rest = size ushr 4
    var first = (type shl 4) or (size and 0x0f).toInt()
    if (rest != 0L) first = first or 0x80
    out += first.toByte()
    while (rest != 0L) {
        var next = (rest and 0x7f).toInt()
        rest = rest ushr 7
        if (rest != 0L) next = next or 0x80
        out += next.toByte()
    }
    return out.toByteArray()
}

/** How far back an offset delta's base is, as git writes it: each byte after the first counts one more than it says. */
private fun backwards(distance: Long): ByteArray {
    val out = ArrayList<Byte>()
    var rest = distance
    out += (rest and 0x7f).toByte()
    rest = rest ushr 7
    while (rest != 0L) {
        rest--
        out += ((rest and 0x7f) or 0x80).toByte()
        rest = rest ushr 7
    }
    return out.reversed().toByteArray()
}

internal fun bigEndian(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
