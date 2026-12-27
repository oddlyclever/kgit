package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ewah.EwahBitmap
import com.oddlyclever.kgit.ewah.EwahException
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.tooLarge
import com.oddlyclever.kgit.unsupported

/**
 * One entry of git's index as it is stored: a path at a stage, what is staged there, and what the file's system said of
 * it when it was last looked at. The numbers are kept as git keeps them, in 32 bits.
 */
internal class RawEntry(
    val path: ByteArray,
    val mode: Int,
    val id: ObjectId,
    /** 0 when merged; 1, 2 and 3 for the common ancestor, ours and theirs of a conflict. */
    val stage: Int,
    val ctimeSeconds: Int = 0,
    val ctimeNanos: Int = 0,
    val mtimeSeconds: Int = 0,
    val mtimeNanos: Int = 0,
    val device: Int = 0,
    val inode: Int = 0,
    val user: Int = 0,
    val group: Int = 0,
    val size: Int = 0,
    /** git's "assume unchanged": the file is never compared. */
    val assumeValid: Boolean = false,
    val skipWorktree: Boolean = false,
    val intentToAdd: Boolean = false,
) {
    val pathText: String by lazy { path.decodeToString() }

    val fileMode: FileMode get() = when (mode ushr 12) {
        0b1010 -> FileMode.SymbolicLink
        0b1110 -> FileMode.Submodule
        else -> if (mode and 0b001_000_000 != 0) FileMode.Executable else FileMode.File
    }

    val extended: Boolean get() = skipWorktree || intentToAdd

    /**
     * Whether this stands for a whole directory outside the sparse checkout, as a sparse index keeps one: its path ends
     * in `/`, its id is the directory's tree, and it is always skip-worktree.
     */
    val isSparseDirectory: Boolean get() = mode ushr 12 == 0b0100

    fun copy(
        id: ObjectId = this.id,
        mode: Int = this.mode,
        stage: Int = this.stage,
        stat: RawEntry? = this,
        intentToAdd: Boolean = this.intentToAdd,
        skipWorktree: Boolean = this.skipWorktree,
        path: ByteArray = this.path,
    ) = RawEntry(
        path, mode, id, stage,
        stat?.ctimeSeconds ?: 0, stat?.ctimeNanos ?: 0, stat?.mtimeSeconds ?: 0, stat?.mtimeNanos ?: 0,
        stat?.device ?: 0, stat?.inode ?: 0, stat?.user ?: 0, stat?.group ?: 0, stat?.size ?: 0,
        assumeValid, skipWorktree, intentToAdd,
    )

    /** Whether everything git records of this entry is the same as of [other], what it has seen of the file included. */
    fun sameAs(other: RawEntry): Boolean =
        path.contentEquals(other.path) && mode == other.mode && id == other.id && stage == other.stage &&
            ctimeSeconds == other.ctimeSeconds && ctimeNanos == other.ctimeNanos && mtimeSeconds == other.mtimeSeconds &&
            mtimeNanos == other.mtimeNanos && device == other.device && inode == other.inode && user == other.user &&
            group == other.group && size == other.size && assumeValid == other.assumeValid &&
            skipWorktree == other.skipWorktree && intentToAdd == other.intentToAdd

    companion object {
        /** Git's order: by the bytes of the path, then by stage. */
        val order: Comparator<RawEntry> = Comparator { a, b -> compareBytes(a.path, b.path).let { if (it != 0) it else a.stage - b.stage } }

        fun compareBytes(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
                if (d != 0) return d
            }
            return a.size - b.size
        }

        fun modeOf(mode: FileMode): Int = when (mode) {
            FileMode.File -> 0b1000_000_110_100_100
            FileMode.Executable -> 0b1000_000_111_101_101
            FileMode.SymbolicLink -> 0b1010_000_000_000_000
            FileMode.Submodule -> 0b1110_000_000_000_000
            FileMode.Directory -> 0b0100_000_000_000_000
        }
    }
}

/**
 * A split index's `link` extension: the shared index it is written on top of, and which of that index's entries this
 * one deletes and which it replaces, by their positions there.
 */
internal class SplitLink(val shared: ObjectId, val deleted: Set<Int>, val replaced: List<Int>) {
    /** Whether it names no shared index at all, as git writes all zeros for one that needs none. */
    val standsAlone: Boolean get() = shared == NONE

    companion object {
        val NONE: ObjectId = ObjectId.fromBytes(ByteArray(ObjectId.SIZE), 0)
    }
}

/**
 * git's index file: `DIRC`, a version, the entries, extensions, and a SHA-1 of all of it.
 *
 * As read from a file, [entries] are what that file holds: for a split index, the entries replacing those of the shared
 * index, which may have no path, then those it adds, with [link] saying how; for a sparse index, directories outside the
 * sparse checkout as single entries. `Index` reads the whole of it, with [readWhole].
 */
internal class IndexFile(
    val version: Int,
    val entries: List<RawEntry>,
    /**
     * The objects git's extensions name, which must stay as long as the index does: the trees it has already written
     * for folders (`TREE`), and the sides of conflicts it resolved (`REUC`). kgit reads them only to keep them.
     */
    val extensionObjects: List<ObjectId> = emptyList(),
    /** The `link` extension of a split index, as read; null for a whole one. */
    val link: SplitLink? = null,
    /** Whether the `sdir` extension marks it a sparse index, whose directory entries stand for whole directories. */
    val sparse: Boolean = false,
) {

    /**
     * The file as git would write it, with no extensions but [sparse]'s `sdir` and [link]'s `link`: git does without the
     * others, and writes them again itself.
     */
    fun write(): ByteArray {
        val wanted = if (version == 2 && entries.any { it.extended }) 3 else version
        val out = Output(64 + entries.size * 80)
        out.bytes("DIRC".encodeToByteArray())
        out.int(wanted)
        out.int(entries.size)
        var previous = ByteArray(0)
        for (entry in entries) {
            val start = out.size
            for (value in intArrayOf(
                entry.ctimeSeconds, entry.ctimeNanos, entry.mtimeSeconds, entry.mtimeNanos,
                entry.device, entry.inode, entry.mode, entry.user, entry.group, entry.size,
            )) out.int(value)
            out.bytes(entry.id.toByteArray())
            val extended = wanted >= 3 && entry.extended
            var flags = minOf(entry.path.size, 0xfff) or (entry.stage shl 12)
            if (entry.assumeValid) flags = flags or 0x8000
            if (extended) flags = flags or 0x4000
            out.short(flags)
            if (extended) out.short((if (entry.skipWorktree) 0x4000 else 0) or (if (entry.intentToAdd) 0x2000 else 0))
            if (wanted == 4) {
                var common = 0
                while (common < previous.size && common < entry.path.size && previous[common] == entry.path[common]) common++
                out.varint(previous.size - common)
                out.bytes(entry.path, common)
                out.byte(0)
                previous = entry.path
            } else {
                out.bytes(entry.path)
                // NULs to the next multiple of eight, at least one.
                val length = out.size - start
                repeat(8 - length % 8) { out.byte(0) }
            }
        }
        if (link != null) {
            val delete = EwahBitmap().apply { link.deleted.sorted().forEach { set(it) } }.serialize()
            val replace = EwahBitmap().apply { link.replaced.forEach { set(it) } }.serialize()
            out.bytes("link".encodeToByteArray())
            out.int(ObjectId.SIZE + delete.size + replace.size)
            out.bytes(link.shared.toByteArray())
            out.bytes(delete)
            out.bytes(replace)
        }
        if (sparse) {
            out.bytes("sdir".encodeToByteArray())
            out.int(0)
        }
        val sha1 = Sha1()
        val body = out.result()
        sha1.update(body)
        return body + sha1.digest()
    }

    /** The SHA-1 git ends the file with, which names a shared index: what [write] ends with. */
    fun checksum(written: ByteArray): ObjectId = ObjectId.fromBytes(written, written.size - ObjectId.SIZE)

    companion object {
        /** Where git keeps the shared index named [id], beside the index of [gitDirectory]. */
        fun sharedPath(gitDirectory: String, id: ObjectId) = "$gitDirectory/sharedindex.$id"

        /**
         * The index at [path] whole: a split one put together with its shared index from [gitDirectory], as git reads
         * it. A sparse one's directory entries are left as they are, for `Index` to expand.
         */
        suspend fun readWhole(storage: GitStorage, path: String, gitDirectory: String, limits: GitLimits): IndexFile? {
            val bytes = storage.readWhole(path, limits) ?: return null
            val file = read(bytes, limits)
            val link = file.link ?: return file
            if (link.standsAlone) return IndexFile(file.version, file.entries, file.extensionObjects, null, file.sparse)
            val sharedBytes = storage.readWhole(sharedPath(gitDirectory, link.shared), limits)
                ?: damaged("The index is split, and its shared index, sharedindex.${link.shared}, is not there")
            val shared = read(sharedBytes, limits)
            if (shared.link != null) damaged("The shared index sharedindex.${link.shared} is itself split")
            if (ObjectId.fromBytes(sharedBytes, sharedBytes.size - ObjectId.SIZE) != link.shared) damaged("The shared index sharedindex.${link.shared} is not the one its name says")
            return IndexFile(file.version, merge(shared.entries, file.entries, link), shared.extensionObjects + file.extensionObjects, null, file.sparse)
        }

        /**
         * The entries of a split index: [shared]'s, each one [link] replaces taken from the start of [own] in turn, keeping
         * its path where it has none, those it deletes left out, and the rest of [own] added, all in git's order.
         */
        private fun merge(shared: List<RawEntry>, own: List<RawEntry>, link: SplitLink): List<RawEntry> {
            if (link.replaced.size > own.size) damaged("The index replaces more entries of its shared index than it holds")
            if (link.deleted.any { it >= shared.size } || link.replaced.any { it >= shared.size }) damaged("The index names entries its shared index does not have")
            val result = shared.toMutableList<RawEntry?>()
            link.replaced.forEachIndexed { i, position ->
                val replacement = own[i]
                val base = shared[position]
                if (replacement.path.isNotEmpty() && !replacement.path.contentEquals(base.path)) damaged("The index replaces ${base.pathText} with an entry for another path")
                result[position] = replacement.copy(path = base.path)
            }
            for (position in link.deleted) result[position] = null
            val merged = result.filterNotNull() + own.drop(link.replaced.size)
            val sorted = merged.sortedWith(RawEntry.order)
            for (i in 1 until sorted.size) if (RawEntry.order.compare(sorted[i - 1], sorted[i]) == 0) damaged("The index has ${sorted[i].pathText} twice")
            return sorted
        }

        /** The index in [bytes], checked against its SHA-1, with any extension git requires refused unless kgit knows it. */
        fun read(bytes: ByteArray, limits: GitLimits): IndexFile {
            if (bytes.size < 12 + ObjectId.SIZE) damaged("The index is cut short")
            val sha1 = Sha1()
            sha1.update(bytes, 0, bytes.size - ObjectId.SIZE)
            if (!sha1.digest().contentEquals(bytes.copyOfRange(bytes.size - ObjectId.SIZE, bytes.size))) damaged("The index is damaged: its checksum does not match")
            if (bytes.decodeToString(0, 4) != "DIRC") damaged("The index is not one git wrote")
            val version = int(bytes, 4)
            if (version !in 2..4) unsupported("The index is version $version, which kgit does not read")
            val count = int(bytes, 8)
            if (count < 0 || count > limits.maxObjectCount) tooLarge("The index has more than ${limits.maxObjectCount} entries")
            val end = bytes.size - ObjectId.SIZE
            var at = 12
            var previous = ByteArray(0)
            val entries = ArrayList<RawEntry>(count)
            repeat(count) {
                val start = at
                if (at + 62 > end) damaged("The index is cut short")
                val numbers = IntArray(10) { int(bytes, at + 4 * it) }
                at += 40
                val id = ObjectId.fromBytes(bytes, at)
                at += ObjectId.SIZE
                val flags = short(bytes, at)
                at += 2
                var extendedFlags = 0
                if (flags and 0x4000 != 0) {
                    if (version < 3) damaged("The index has an entry with flags its version does not have")
                    if (at + 2 > end) damaged("The index is cut short")
                    extendedFlags = short(bytes, at)
                    at += 2
                }
                val path: ByteArray
                if (version == 4) {
                    var strip = 0L
                    var c = bytes[at++].toInt() and 0xff
                    strip = (c and 0x7f).toLong()
                    while (c and 0x80 != 0) {
                        if (at >= end) damaged("The index is cut short")
                        c = bytes[at++].toInt() and 0xff
                        strip = ((strip + 1) shl 7) + (c and 0x7f)
                    }
                    if (strip > previous.size) damaged("The index has a path that strips more than the one before it had")
                    val nul = indexOfNul(bytes, at, end)
                    path = previous.copyOf(previous.size - strip.toInt()) + bytes.copyOfRange(at, nul)
                    at = nul + 1
                } else {
                    val nul = indexOfNul(bytes, at, end)
                    path = bytes.copyOfRange(at, nul)
                    at = start + ((nul - start) / 8 + 1) * 8
                    if (at > end) damaged("The index is cut short")
                }
                // A sparse directory's path ends in `/`; a split index's replacements may have none.
                val checked = if ((numbers[6] ushr 12) == 0b0100 && path.lastOrNull() == '/'.code.toByte()) path.copyOf(path.size - 1) else path
                if (checked.isNotEmpty()) TreeNames.objectionToPath(checked)?.let { damaged("The index has an entry at $it") }
                previous = path
                entries += RawEntry(
                    path = path,
                    mode = numbers[6],
                    id = id,
                    stage = flags ushr 12 and 3,
                    ctimeSeconds = numbers[0], ctimeNanos = numbers[1], mtimeSeconds = numbers[2], mtimeNanos = numbers[3],
                    device = numbers[4], inode = numbers[5], user = numbers[7], group = numbers[8], size = numbers[9],
                    assumeValid = flags and 0x8000 != 0,
                    skipWorktree = extendedFlags and 0x4000 != 0,
                    intentToAdd = extendedFlags and 0x2000 != 0,
                )
            }
            // Extensions: those whose name begins with a capital git can do without; the rest it must understand.
            val named = ArrayList<ObjectId>()
            var link: SplitLink? = null
            var sparse = false
            while (at + 8 <= end) {
                val name = bytes.decodeToString(at, at + 4)
                val size = int(bytes, at + 4)
                if (size < 0 || at + 8 + size > end) damaged("The index has an extension that is cut short")
                if (name[0] !in 'A'..'Z') when (name) {
                    "link" -> link = splitLink(bytes, at + 8, at + 8 + size)
                    "sdir" -> sparse = true
                    else -> unsupported("The index has an extension kgit does not know, \"$name\"")
                }
                when (name) {
                    "TREE" -> cachedTrees(bytes, at + 8, at + 8 + size, named)
                    "REUC" -> resolvedSides(bytes, at + 8, at + 8 + size, named)
                }
                at += 8 + size
            }
            if (at != end) damaged("The index has bytes after its last extension")
            // A split index starts with the entries replacing the shared index's, in the order of their positions there.
            val replacing = link?.replaced?.size ?: 0
            if (replacing > entries.size) damaged("The index replaces more entries of its shared index than it holds")
            val ordered = entries.subList(replacing, entries.size)
            if (ordered.any { it.path.isEmpty() }) damaged("The index has an entry with no path")
            for (i in 1 until ordered.size) if (RawEntry.order.compare(ordered[i - 1], ordered[i]) >= 0) damaged("The index is not in git's order")
            for (entry in entries) if (entry.isSparseDirectory && (!sparse || !entry.skipWorktree || entry.stage != 0 || entry.path.lastOrNull() != '/'.code.toByte())) {
                damaged("The index has a directory entry, ${entry.pathText}, that is not a sparse one")
            }
            return IndexFile(version, entries, named, link, sparse)
        }

        /** The `link` extension: the shared index's id, then a bitmap of the entries deleted and one of those replaced. */
        private fun splitLink(bytes: ByteArray, from: Int, to: Int): SplitLink {
            if (to - from < ObjectId.SIZE) damaged("The index's link extension is cut short")
            val shared = ObjectId.fromBytes(bytes, from)
            if (to - from == ObjectId.SIZE) return SplitLink(shared, emptySet(), emptyList())
            try {
                val deleted = EwahBitmap.deserialize(bytes.copyOfRange(from + ObjectId.SIZE, to), 0)
                val replaced = EwahBitmap.deserialize(bytes.copyOfRange(from + ObjectId.SIZE + deleted.bytesRead, to), 0)
                if (from + ObjectId.SIZE + deleted.bytesRead + replaced.bytesRead != to) damaged("The index's link extension has bytes after its bitmaps")
                return SplitLink(shared, deleted.bitmap.toList().toSet(), replaced.bitmap.toList())
            } catch (e: EwahException) {
                damaged("The index's link extension is damaged: ${e.message}")
            }
        }

        /** The ids of `TREE`: for each folder, its path, a count of entries, a count of folders, and its tree when known. */
        private fun cachedTrees(bytes: ByteArray, from: Int, to: Int, into: MutableList<ObjectId>) {
            var at = from
            while (at < to) {
                at = indexOfNul(bytes, at, to) + 1
                val line = indexOf(bytes, '\n'.code.toByte(), at, to)
                val entries = bytes.decodeToString(at, line).substringBefore(' ').toIntOrNull() ?: damaged("The index's TREE extension is damaged")
                at = line + 1
                if (entries >= 0) {
                    if (at + ObjectId.SIZE > to) damaged("The index's TREE extension is cut short")
                    into += ObjectId.fromBytes(bytes, at)
                    at += ObjectId.SIZE
                }
            }
        }

        /** The ids of `REUC`: for each path, three modes in octal, and an id for each that is not 0. */
        private fun resolvedSides(bytes: ByteArray, from: Int, to: Int, into: MutableList<ObjectId>) {
            var at = from
            while (at < to) {
                at = indexOfNul(bytes, at, to) + 1
                val modes = IntArray(3) {
                    val end = indexOfNul(bytes, at, to)
                    val mode = bytes.decodeToString(at, end).toIntOrNull(8) ?: damaged("The index's REUC extension is damaged")
                    at = end + 1
                    mode
                }
                for (mode in modes) if (mode != 0) {
                    if (at + ObjectId.SIZE > to) damaged("The index's REUC extension is cut short")
                    into += ObjectId.fromBytes(bytes, at)
                    at += ObjectId.SIZE
                }
            }
        }

        private fun indexOf(bytes: ByteArray, byte: Byte, from: Int, end: Int): Int {
            for (i in from until end) if (bytes[i] == byte) return i
            damaged("The index is cut short")
        }

        private fun indexOfNul(bytes: ByteArray, from: Int, end: Int): Int {
            for (i in from until end) if (bytes[i] == 0.toByte()) return i
            damaged("The index is cut short")
        }

        private fun int(bytes: ByteArray, at: Int): Int =
            (bytes[at].toInt() and 0xff shl 24) or (bytes[at + 1].toInt() and 0xff shl 16) or (bytes[at + 2].toInt() and 0xff shl 8) or (bytes[at + 3].toInt() and 0xff)

        private fun short(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xff shl 8) or (bytes[at + 1].toInt() and 0xff)
    }

    private class Output(capacity: Int) {
        private var buffer = ByteArray(capacity)
        var size = 0
            private set

        fun byte(value: Int) {
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size++] = value.toByte()
        }

        fun bytes(bytes: ByteArray, from: Int = 0) {
            for (i in from until bytes.size) byte(bytes[i].toInt())
        }

        fun int(value: Int) {
            byte(value ushr 24)
            byte(value ushr 16)
            byte(value ushr 8)
            byte(value)
        }

        fun short(value: Int) {
            byte(value ushr 8)
            byte(value)
        }

        /** git's variable-length number, as version 4 strips a path's start: seven bits a byte, most significant first. */
        fun varint(value: Int) {
            val digits = ByteArray(16)
            var at = digits.size - 1
            var rest = value.toLong()
            digits[at] = (rest and 0x7f).toByte()
            while (true) {
                rest = rest ushr 7
                if (rest == 0L) break
                rest--
                digits[--at] = (0x80 or (rest and 0x7f).toInt()).toByte()
            }
            for (i in at until digits.size) byte(digits[i].toInt())
        }

        fun result(): ByteArray = buffer.copyOf(size)
    }
}
