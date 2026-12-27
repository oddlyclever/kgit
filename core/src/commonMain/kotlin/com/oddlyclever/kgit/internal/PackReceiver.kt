package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.TransferProgress
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.tooLarge
import com.oddlyclever.kgit.unsupported
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A pack that has arrived and been checked, with the index kgit wrote for it, under names of its own until it is
 * [installed][install], so that nothing reads it before then.
 */
internal class ReceivedPack(
    private val storage: WritableGitStorage,
    private val directory: String,
    private val temporary: String,
    private val limits: GitLimits,
    /** The pack's own checksum, which names it. */
    val checksum: ObjectId,
    /** How many objects it holds. */
    val count: Long,
    private val files: FileCache,
    private val index: PackIndex,
    private val reader: PackReader,
) {
    suspend fun contains(id: ObjectId): Boolean = index.find(id) >= 0

    /** The object [id] if this pack holds it, checked against its id. */
    suspend fun read(id: ObjectId): RawObject? {
        val at = index.find(id)
        return if (at < 0) null else reader.read(at)
    }

    /**
     * Puts the pack where git looks, and returns the path it is at without its `.pack` and `.idx`. The index is moved
     * last, because a pack is seen only through its index. A pack from a partial clone's remote is marked as one, as git
     * marks it, so that the objects it leaves out are known to be the remote's to give.
     *
     * A reverse index, `.rev`, is written beside it as git's `index-pack` writes one, unless the repository's
     * `pack.writeReverseIndex` is false.
     */
    suspend fun install(promisor: Boolean): String {
        val name = "$directory/pack-$checksum"
        val reverseBytes = if (wantsReverseIndex() && storage.realPath("$name.rev") == null) reverseIndex(index.allPositions(), checksum) else null
        files.close()
        if (reverseBytes != null) storage.create(reverse(temporary)).let { output ->
            try {
                output.write(reverseBytes, 0, reverseBytes.size)
            } finally {
                withContext(NonCancellable) { output.close() }
            }
        }
        if (storage.realPath("$name.idx") != null && storage.realPath("$name.pack") != null) {
            // The same pack is there already: its name is its checksum. It gains a reverse index if it had none.
            if (reverseBytes != null) storage.move(reverse(temporary), "$name.rev")
            discardFiles()
            return name
        }
        if (promisor && storage.realPath("$name.promisor") == null) storage.create("$name.promisor").close()
        storage.move(pack(temporary), "$name.pack")
        if (reverseBytes != null) storage.move(reverse(temporary), "$name.rev")
        storage.move(index(temporary), "$name.idx")
        return name
    }

    /** Whether the repository whose objects these are asks for reverse indexes: unless it says not, as git's default. */
    private suspend fun wantsReverseIndex(): Boolean {
        val config = Paths.parent(directory)?.let(Paths::parent)?.let { storage.readWhole("$it/config", limits) }
        return config?.let { Config.read(it.decodeToString()).boolean("pack.writereverseindex") } ?: true
    }

    /** Removes the pack and its index, which nothing has seen. */
    suspend fun discard() = withContext(NonCancellable) {
        files.close()
        discardFiles()
    }

    private suspend fun discardFiles() {
        storage.remove(pack(temporary))
        storage.remove(index(temporary))
        if (storage.realPath(reverse(temporary)) != null) storage.remove(reverse(temporary))
    }

    private fun pack(temporary: String) = "$directory/tmp_pack_$temporary"

    private fun index(temporary: String) = "$directory/tmp_idx_$temporary"

    private fun reverse(temporary: String) = "$directory/tmp_rev_$temporary"

    companion object {
        private fun pack(directory: String, temporary: String) = "$directory/tmp_pack_$temporary"

        private fun index(directory: String, temporary: String) = "$directory/tmp_idx_$temporary"

        /**
         * Reads a pack from [source] into the directory [directory], `objects/pack`, as it arrives, then rebuilds the
         * objects stored as deltas to learn their ids and writes the pack's index.
         *
         * Every object is checked against the id it is stored under or rebuilt to, with collision detection, and the pack
         * against its checksum. Nothing is left behind when it fails or is cancelled.
         */
        suspend fun receive(
            source: Source,
            storage: WritableGitStorage,
            directory: String,
            limits: GitLimits,
            progress: ((TransferProgress) -> Unit)?,
        ): ReceivedPack {
            storage.makeDirectory(directory)
            // Named as git names its own, which nothing takes for a pack: a pack is found by an index ending in `.idx`.
            val temporary = Random.nextLong().toULong().toString(16)
            var files: FileCache? = null
            try {
                val entries = storage.create(pack(directory, temporary)).let { output ->
                    try {
                        Receiving(Input(source), output, limits, progress).run()
                    } finally {
                        withContext(NonCancellable) { output.close() }
                    }
                }
                files = FileCache(storage, limits.cacheBytes / 2)
                entries.resolve(files.file(pack(directory, temporary)), limits, DeltaBases(limits.cacheBytes / 2), progress)
                storage.create(index(directory, temporary)).let { output ->
                    try {
                        entries.writeIndex(output)
                    } finally {
                        withContext(NonCancellable) { output.close() }
                    }
                }
                val written = PackIndex.open(files.file(index(directory, temporary)))
                val reader = PackReader(files.file(pack(directory, temporary)), limits, DeltaBases(limits.cacheBytes / 4), written::find)
                return ReceivedPack(storage, directory, temporary, limits, entries.checksum, entries.count.toLong(), files, written, reader)
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    files?.close()
                    bestEffort { storage.remove(pack(directory, temporary)) }
                    bestEffort { storage.remove(index(directory, temporary)) }
                }
                throw e
            }
        }
    }
}

/**
 * What is known of each object of a pack as it arrives: where it is, its checksum, and its id. Room is made as objects
 * arrive, never for the count a server claims.
 */
private class Entries {
    var count = 0
        private set
    var offsets = LongArray(INITIAL)
        private set
    var crcs = IntArray(INITIAL)
        private set

    /** The kind as a pack numbers it, or 0 for a delta. */
    var kinds = ByteArray(INITIAL)
        private set

    /** The base of each delta that names it by its id. */
    val baseIds = HashMap<Int, ObjectId>()
    var ids = ByteArray(INITIAL * ObjectId.SIZE)
        private set
    lateinit var checksum: ObjectId

    /** Makes room for one more, and returns its index. */
    fun add(): Int {
        if (count == offsets.size) {
            val size = offsets.size * 2
            offsets = offsets.copyOf(size)
            crcs = crcs.copyOf(size)
            kinds = kinds.copyOf(size)
            ids = ids.copyOf(size * ObjectId.SIZE)
        }
        return count++
    }

    fun id(index: Int): ObjectId = ObjectId.fromBytes(ids, index * ObjectId.SIZE)

    fun setId(index: Int, digest: ByteArray) = digest.copyInto(ids, index * ObjectId.SIZE)

    /** Rebuilds each delta to learn its id: in passes, since a delta may name a base by an id not yet learnt. */
    suspend fun resolve(file: CachedFile, limits: GitLimits, bases: DeltaBases, progress: ((TransferProgress) -> Unit)?) {
        var pending = (0 until count).filter { kinds[it].toInt() == 0 }
        if (pending.isEmpty()) return
        val total = pending.size.toLong()
        // Only a delta named by its base's id needs ids looked up, and most packs have none.
        val known: HashMap<ObjectId, Long>? = if (baseIds.isEmpty()) null else HashMap<ObjectId, Long>().also { map ->
            for (i in 0 until count) if (kinds[i].toInt() != 0) map[id(i)] = offsets[i]
        }
        val reader = PackReader(file, limits, bases) { id -> known?.get(id) ?: throw Unresolved() }
        var resolved = 0L
        while (pending.isNotEmpty()) {
            val waiting = ArrayList<Int>()
            for (i in pending) {
                val raw = try {
                    reader.read(offsets[i], remember = true)
                } catch (_: Unresolved) {
                    waiting += i
                    continue
                }
                setId(i, hash(raw.kind, raw.contents, 0, raw.contents.size))
                known?.put(id(i), offsets[i])
                resolved++
                if (progress != null && (resolved and 0xff == 0L || resolved == total)) progress(TransferProgress(count.toLong(), count.toLong(), file.size, resolved, total))
            }
            if (waiting.size == pending.size) damaged("The pack has a delta whose base it does not hold")
            pending = waiting
        }
    }

    /** Writes the index git writes, version 2, for the objects in order of id. */
    suspend fun writeIndex(output: GitOutput) {
        val order = (0 until count).sortedWith { a, b -> compare(a, b) }
        for (i in 1 until order.size) if (compare(order[i - 1], order[i]) == 0) damaged("The pack holds object ${id(order[i])} twice")
        val out = Buffered(output, Sha1())
        out.int(0xff744f63.toInt())
        out.int(2)
        var at = 0
        for (first in 0 until 256) {
            while (at < order.size && (ids[order[at] * ObjectId.SIZE].toInt() and 0xff) <= first) at++
            out.int(at)
        }
        for (i in order) out.bytes(ids, i * ObjectId.SIZE, ObjectId.SIZE)
        for (i in order) out.int(crcs[i])
        var large = 0
        for (i in order) out.int(if (offsets[i] < BEYOND) offsets[i].toInt() else (BEYOND + large++).toInt())
        for (i in order) if (offsets[i] >= BEYOND) {
            out.int((offsets[i] ushr 32).toInt())
            out.int(offsets[i].toInt())
        }
        val packChecksum = checksum.toByteArray()
        out.bytes(packChecksum, 0, packChecksum.size)
        val own = out.digest()
        out.bytes(own, 0, own.size, hashed = false)
        out.flush()
    }

    private fun compare(a: Int, b: Int): Int {
        for (k in 0 until ObjectId.SIZE) {
            val x = ids[a * ObjectId.SIZE + k].toInt() and 0xff
            val y = ids[b * ObjectId.SIZE + k].toInt() and 0xff
            if (x != y) return x - y
        }
        return 0
    }

    private companion object {
        const val BEYOND = 0x80000000L
        const val INITIAL = 1024
    }
}

/** Whether [value] is among the first [count] values, which are in order. */
private fun LongArray.holds(value: Long, count: Int): Boolean {
    var low = 0
    var high = count - 1
    while (low <= high) {
        val middle = (low + high) ushr 1
        when {
            this[middle] < value -> low = middle + 1
            this[middle] > value -> high = middle - 1
            else -> return true
        }
    }
    return false
}

/** A delta's base by an id not learnt yet. */
private class Unresolved : Exception()

/** The id of an object of [kind] whose contents are [contents] from [from] until [to], refused if it was made to collide. */
internal fun hash(kind: ObjectKind, contents: ByteArray, from: Int, to: Int): ByteArray {
    val sha1 = Sha1()
    sha1.update("${kind.text} ${to - from}\u0000".encodeToByteArray())
    sha1.update(contents, from, to)
    val digest = sha1.digest()
    if (sha1.collision) damaged("Object ${ObjectId.fromBytes(digest)} was built to have the same id as another")
    return digest
}

/** Writes in large pieces, keeping a hash of what it writes. */
private class Buffered(private val output: GitOutput, private val sha1: Sha1?) {
    private val buffer = ByteArray(64 * 1024)
    private var size = 0
    var written = 0L
        private set

    suspend fun bytes(bytes: ByteArray, from: Int, count: Int, hashed: Boolean = true) {
        if (hashed) sha1?.update(bytes, from, from + count)
        written += count
        var done = 0
        while (done < count) {
            if (size == buffer.size) flush()
            val taken = minOf(count - done, buffer.size - size)
            bytes.copyInto(buffer, size, from + done, from + done + taken)
            size += taken
            done += taken
        }
    }

    private val four = ByteArray(4)

    suspend fun int(value: Int) {
        four[0] = (value ushr 24).toByte()
        four[1] = (value ushr 16).toByte()
        four[2] = (value ushr 8).toByte()
        four[3] = value.toByte()
        bytes(four, 0, 4)
    }

    fun digest(): ByteArray = sha1!!.digest()

    suspend fun flush() {
        if (size > 0) output.write(buffer, 0, size)
        size = 0
    }
}

/** Reads a pack from the network as it arrives, writing it as it is and noting where each object is. */
private class Receiving(
    private val input: Input,
    output: GitOutput,
    private val limits: GitLimits,
    private val progress: ((TransferProgress) -> Unit)?,
) {
    private val out = Buffered(output, Sha1())
    private val crc = Crc32()
    private var position = 0L
    private val what = { "The pack the server sent" }

    suspend fun run(): Entries {
        input.need(12, what)
        val header = input.buffer.copyOfRange(input.start, input.start + 12)
        if (header.int32(0) != MAGIC) damaged("The server sent something that is not a pack")
        val version = header.uint32(4)
        if (version != 2L && version != 3L) unsupported("The server sent a pack of version $version")
        val count = header.uint32(8)
        if (count > limits.maxObjectCount) tooLarge("The server is sending $count objects, and the limit is ${limits.maxObjectCount}")
        pass(12)

        val entries = Entries()
        for (n in 0 until count) {
            val i = entries.add()
            entries.offsets[i] = position
            crc.reset()
            entry(entries, i)
            entries.crcs[i] = crc.value
            if (progress != null && (i and 0xff == 0 || i.toLong() == count - 1)) {
                progress(TransferProgress(i + 1L, count, position, 0, 0))
            }
        }
        input.need(ObjectId.SIZE, what)
        val claimed = input.buffer.copyOfRange(input.start, input.start + ObjectId.SIZE)
        val actual = out.digest()
        if (!claimed.contentEquals(actual)) damaged("The pack the server sent does not match its checksum")
        out.bytes(claimed, 0, claimed.size, hashed = false)
        input.take(ObjectId.SIZE)
        out.flush()
        entries.checksum = ObjectId.fromBytes(actual)
        return entries
    }

    private suspend fun entry(entries: Entries, index: Int) {
        val start = position
        var byte = next()
        val type = byte shr 4 and 7
        var size = (byte and 0x0f).toLong()
        var shift = 4
        while (byte and 0x80 != 0) {
            if (shift > 53) damaged("The pack the server sent has a size that cannot be")
            byte = next()
            size = size or ((byte and 0x7f).toLong() shl shift)
            shift += 7
        }
        when (type) {
            PackReader.OFFSET_DELTA -> {
                byte = next()
                var back = (byte and 0x7f).toLong()
                while (byte and 0x80 != 0) {
                    if (back > (Long.MAX_VALUE shr 8)) damaged("The pack the server sent has an offset that cannot be")
                    byte = next()
                    back = (back + 1 shl 7) or (byte and 0x7f).toLong()
                }
                val base = start - back
                // Its base must be an object before it, and where one begins.
                if (back <= 0 || base < PackReader.HEADER || !entries.offsets.holds(base, index)) {
                    damaged("The pack the server sent has a delta without a base")
                }
            }
            PackReader.REFERENCE_DELTA -> {
                input.need(ObjectId.SIZE, what)
                entries.baseIds[index] = ObjectId.fromBytes(input.buffer, input.start)
                pass(ObjectId.SIZE)
            }
            else -> if (ObjectKind.ofPackType(type) == null) damaged("The pack the server sent has an object of no known kind")
        }
        if (size > limits.maxObjectBytes) tooLarge("The server is sending an object of $size bytes, and the limit is ${limits.maxObjectBytes}")

        val inflater = Inflater(size.toInt())
        while (!inflater.finished) {
            if (input.available == 0 && !input.fill()) damaged("The pack the server sent is cut short")
            val used = inflater.feed(input.buffer, input.start, input.end) - input.start
            pass(used)
        }
        if (inflater.size.toLong() != size) damaged("The pack the server sent has an object that is not the size it says")
        val kind = ObjectKind.ofPackType(type)
        if (kind != null) {
            entries.kinds[index] = type.toByte()
            entries.setId(index, hash(kind, inflater.output, 0, inflater.size))
        }
    }

    private suspend fun next(): Int {
        input.need(1, what)
        val byte = input.buffer[input.start].toInt() and 0xff
        pass(1)
        return byte
    }

    /** Takes [count] bytes of the input into the pack. */
    private suspend fun pass(count: Int) {
        crc.update(input.buffer, input.start, input.start + count)
        out.bytes(input.buffer, input.start, count)
        input.take(count)
        position += count
    }

    private companion object {
        const val MAGIC = 0x5041434b // PACK
    }
}
