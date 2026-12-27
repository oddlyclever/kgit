package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.DeltaBases
import com.oddlyclever.kgit.internal.Deflater
import com.oddlyclever.kgit.internal.bestEffort
import com.oddlyclever.kgit.internal.FileCache
import com.oddlyclever.kgit.internal.LooseObjects
import com.oddlyclever.kgit.internal.Pack
import com.oddlyclever.kgit.internal.PackBitmap
import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.RawObject
import com.oddlyclever.kgit.internal.StoredObject
import com.oddlyclever.kgit.internal.Sha1
import com.oddlyclever.kgit.internal.readWhole
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * A repository's objects, by id. See [Repository.objects].
 *
 * Loose or packed, whole or as deltas, in the repository itself or in one it borrows from: none of it shows here. Every
 * object is checked against its id as it is read, and one built to share its id with another is refused, so what is
 * returned is what the id names.
 */
class ObjectDatabase internal constructor(
    private val storage: GitStorage,
    private val directory: String,
    private val limits: GitLimits,
    /** Fetches objects that are not here, for a partial clone, in one request, and says whether it did. */
    private val fetchMissing: (suspend (List<ObjectId>) -> Boolean)? = null,
) {
    private class Store(val directory: String, val loose: LooseObjects, @Volatile var packs: Map<String, Pack>)

    private val files = FileCache(storage, limits.cacheBytes / 2)
    private val bases = DeltaBases(limits.cacheBytes / 2)
    private val lock = Mutex()
    private var known: List<Store>? = null

    // Where the last object was found, which is where the next one most likely is.
    @Volatile
    private var recent: Pack? = null

    /**
     * Whether there is an object [id] here. Whether it is undamaged shows only when it is read.
     *
     * In a partial clone, an object the server keeps until it is wanted is not here, and this never fetches it.
     */
    suspend fun contains(id: ObjectId): Boolean = withContext(Dispatchers.Default) {
        locate(id) != null || stores().any { it.loose.contains(id) } || refreshed() && locate(id) != null
    }

    /**
     * The object [id].
     *
     * In a partial clone, one that is not here yet is fetched from the server the repository was cloned from, and kept.
     *
     * @throws GitException [GitFailure.NotFound], [GitFailure.Damaged] or [GitFailure.TooLarge]; in a partial clone, also
     *   [GitFailure.Network] when the object has to be fetched and cannot be, and the failures of [Repository.fetch].
     */
    suspend fun read(id: ObjectId): GitObject = withContext(Dispatchers.Default) {
        val replacement = if (currentCoroutineContext()[StoredObjectsKey] == null) replacementOf(id) else null
        readAs(id, replacement ?: id)
    }

    /** The object [id] as it is stored, never its replacement: for packing, pushing and checking, as git reads them. */
    internal suspend fun readStored(id: ObjectId): GitObject = withContext(Dispatchers.Default) { readAs(id, id) }

    /**
     * The replacements `git replace` made, each object's id to its replacement's, set by the repository; none where the
     * repository was opened not to honour them.
     */
    internal var replacements: (suspend () -> Map<ObjectId, ObjectId>)? = null

    /** What [id] is replaced by, following a replacement of a replacement as git does, up to its limit of five. */
    private suspend fun replacementOf(id: ObjectId): ObjectId? {
        val all = replacements?.invoke()?.takeIf { it.isNotEmpty() } ?: return null
        var at = all[id] ?: return null
        repeat(MOST_REPLACED - 1) { at = all[at] ?: return at }
        damaged("$id is replaced by a replacement more than $MOST_REPLACED times over")
    }

    /** [from]'s contents, read as the object [id], which is [from] itself unless it is [id]'s replacement. */
    private suspend fun readAs(id: ObjectId, from: ObjectId): GitObject {
        val raw = raw(from) ?: if (from == emptyTree) RawObject(ObjectKind.Tree, ByteArray(0)) else fetched(from) ?: notFound("There is no object $from")
        return when (raw.kind) {
            ObjectKind.Commit -> Commit.read(id, raw.contents)
            ObjectKind.Tree -> Tree.read(id, raw.contents)
            ObjectKind.Blob -> Blob(id, raw.contents)
            ObjectKind.Tag -> Tag.read(id, raw.contents)
        }
    }

    /**
     * The commit [id] names, following tags to it.
     *
     * @throws GitException as [read] does, and [GitFailure.NotFound] when what it names is not a commit.
     */
    suspend fun commit(id: ObjectId): Commit = peel(id) as? Commit ?: notFound("$id does not name a commit")

    /**
     * The tree [id] names: a tree itself, or the files of a commit, following tags to either.
     *
     * @throws GitException as [read] does, and [GitFailure.NotFound] when what it names has no tree.
     */
    suspend fun tree(id: ObjectId): Tree = when (val found = peel(id)) {
        is Tree -> found
        is Commit -> read(found.tree) as? Tree ?: damaged("Commit ${found.id} has something that is not a tree as its tree")
        else -> notFound("$id does not name a tree")
    }

    /**
     * The one object whose id begins with [prefix], as people write ids.
     *
     * @param prefix 4 hexadecimal digits at least, as git asks.
     * @throws GitException [GitFailure.NotFound] when there is none, and [GitFailure.Ambiguous] when there are more.
     */
    suspend fun find(prefix: String): ObjectId {
        val digits = prefix.lowercase()
        if (digits.length !in 4..ObjectId.DIGITS || !digits.all(Char::isHexDigit)) notFound("\"${prefix.take(64)}\" is not the beginning of an object id")
        val found = withContext(Dispatchers.Default) { begunWith(digits).ifEmpty { if (refreshed()) begunWith(digits) else emptySet() } }
        if (found.size > 1) throw GitException(GitFailure.Ambiguous, "More than one object begins with $digits")
        return found.firstOrNull() ?: notFound("No object begins with $digits")
    }

    /**
     * How one of the repository's packs stores [id], for copying it into a new pack as it is; null when it is loose, not
     * here, or stored in a way that cannot be read, in which case it is read as any other is.
     */
    internal suspend fun stored(id: ObjectId): StoredObject? = withContext(Dispatchers.Default) {
        try {
            locate(id)?.let { (pack, position) -> pack.stored(position) }
        } catch (e: GitException) {
            null
        }
    }

    /**
     * The object [id] as it is stored, its kind and contents, unparsed: for writing it into a pack. In a partial clone, one
     * that is not here is fetched, as [read] fetches it.
     */
    internal suspend fun readRaw(id: ObjectId): RawObject = withContext(Dispatchers.Default) {
        raw(id) ?: if (id == emptyTree) RawObject(ObjectKind.Tree, ByteArray(0)) else fetched(id) ?: notFound("There is no object $id")
    }

    internal suspend fun peel(id: ObjectId): GitObject {
        var found = read(id)
        var depth = 0
        while (found is Tag) {
            if (depth++ == limits.maxTagDepth) tooLarge("Tag $id names a tag more than ${limits.maxTagDepth} times over")
            found = read(found.target)
        }
        return found
    }

    /**
     * Stores [contents] as an object of [kind], loose, as git stores what it adds, and returns its id. Nothing is written
     * when it is here already.
     */
    internal suspend fun insert(kind: ObjectKind, contents: ByteArray): ObjectId = withContext(Dispatchers.Default) {
        val id = idOf(kind, contents)
        if (contains(id)) return@withContext id
        writeLoose(kind, contents)
    }

    /**
     * Stores [contents] as a loose object of [kind] in the repository's own directory, whether or not a pack holds it
     * too, and returns its id: for an object taken out of a pack that is to go.
     */
    internal suspend fun writeLoose(kind: ObjectKind, contents: ByteArray): ObjectId = withContext(Dispatchers.Default) {
        val header = "${kind.text} ${contents.size}\u0000".encodeToByteArray()
        val id = idOf(kind, contents)
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val name = id.toString()
        val folder = "$directory/${name.take(2)}"
        writable.makeDirectory(folder)
        val temporary = "$folder/tmp_obj_${Random.nextLong().toULong().toString(16)}"
        val output = writable.create(temporary)
        try {
            output.write(Deflater.zlib(header + contents))
            output.close()
            writable.move(temporary, "$folder/${name.substring(2)}")
        } catch (e: Throwable) {
            withContext(NonCancellable) { bestEffort { output.close() }; bestEffort { writable.remove(temporary) } }
            throw e
        }
        id
    }

    /** The id [contents] would have as an object of [kind], stored or not. */
    internal fun idOf(kind: ObjectKind, contents: ByteArray): ObjectId {
        val sha1 = Sha1()
        sha1.update("${kind.text} ${contents.size}\u0000".encodeToByteArray())
        sha1.update(contents)
        return ObjectId.fromBytes(sha1.digest())
    }

    /** In a partial clone, fetches those of [ids] that are not here, in one request, ahead of reading them. */
    internal suspend fun prefetch(ids: Collection<ObjectId>) {
        val hook = fetchMissing ?: return
        val missing = ids.filter { !contains(it) }.distinct()
        if (missing.isEmpty()) return
        if (hook(missing)) refreshed()
    }

    /** How many objects the packs hold, and those stored one to a file are not counted. */
    /**
     * [id] shortened as git shortens it where it shows one, by [setting], `core.abbrev`: unset or `auto`, a length from
     * how many objects the repository's packs hold, half their bits in hex digits and at least 7, as git estimates it;
     * a number, that many digits, 4 to 40; `no`, `false`, `off` or empty, the whole id. Then longer while another
     * object's id begins the same way. A missing [id] is that many zeros.
     */
    internal suspend fun abbreviate(id: ObjectId?, setting: String?): String {
        val chosen = setting?.trim()?.lowercase()
        if (chosen != null && chosen in FULL_ABBREVIATION) return id?.toString() ?: "0".repeat(ObjectId.DIGITS)
        var length = chosen?.toIntOrNull()?.coerceIn(MIN_ABBREVIATION, ObjectId.DIGITS) ?: automaticAbbreviation()
        if (id == null) return "0".repeat(length)
        val text = id.toString()
        while (length < ObjectId.DIGITS) {
            val unique = try {
                find(text.take(length))
                true
            } catch (e: GitException) {
                e.failure != GitFailure.Ambiguous
            }
            if (unique) break
            length++
        }
        return text.take(length)
    }

    private suspend fun automaticAbbreviation(): Int {
        var bits = 0
        var left = count()
        while (left > 1) {
            left = left shr 1
            bits++
        }
        return maxOf(DEFAULT_ABBREVIATION, (bits + 2) / 2)
    }

    internal suspend fun count(): Long {
        refreshed()
        return stores().sumOf { store -> store.packs.values.sumOf { it.index.count } }
    }

    /**
     * What the repository's own directory holds now, not counting those it borrows from: each object stored one to a
     * file, and each pack with what marks it.
     */
    internal suspend fun local(): LocalObjects {
        refreshed()
        val store = stores().first()
        val loose = ArrayList<ObjectId>()
        for (fan in 0 until 256) {
            val prefix = fan.toString(16).padStart(2, '0')
            for (name in storage.list("${store.directory}/$prefix")) {
                if (name.length == ObjectId.DIGITS - 2 && name.all { it in '0'..'9' || it in 'a'..'f' }) loose += ObjectId.parse(prefix + name)
            }
        }
        val names = storage.list("${store.directory}/pack").toSet()
        val packs = store.packs.map { (name, pack) ->
            LocalPack(
                path = "${store.directory}/pack/$name",
                pack = pack,
                keep = "$name.keep" in names,
                promisor = "$name.promisor" in names,
                cruft = "$name.mtimes" in names,
                modified = storage.stat("${store.directory}/pack/$name.pack")?.modified ?: 0,
            )
        }
        return LocalObjects(store.directory, loose, packs)
    }

    /**
     * A bitmap index of one of the repository's own packs, with the pack it is for, or null when none has one that can
     * be used. git keeps at most one.
     */
    internal suspend fun bitmap(): Pair<Pack, PackBitmap>? {
        refreshed()
        val store = stores().first()
        for ((name, pack) in store.packs) {
            pack.bitmap(storage, "${store.directory}/pack/$name", limits)?.let { return pack to it }
        }
        return null
    }

    /** Whether [id] is stored one to a file in the repository's own directory. */
    internal suspend fun isLoose(id: ObjectId): Boolean = stores().first().loose.contains(id)

    internal suspend fun close() {
        files.close()
        bases.clear()
        known?.forEach { store -> store.packs.values.forEach { it.forgetBitmap() } }
    }

    private suspend fun raw(id: ObjectId): RawObject? {
        val raw = packed(id) ?: stores().firstNotNullOfOrNull { it.loose.read(id) }
            // git may have packed it, or replaced its pack, since the directory was last listed.
            ?: (if (refreshed()) packed(id) else null)
            ?: return null
        verify(id, raw)
        return raw
    }

    /** The object [id] fetched from the server, for a partial clone, or null when it is not one. */
    private suspend fun fetched(id: ObjectId): RawObject? {
        if (fetchMissing?.invoke(listOf(id)) != true) return null
        refreshed()
        return raw(id) ?: damaged("Object $id was fetched, and is not there")
    }

    private suspend fun packed(id: ObjectId): RawObject? = locate(id)?.let { (pack, position) -> pack.read(position) }

    private suspend fun locate(id: ObjectId): Pair<Pack, Long>? {
        // Read once: another coroutine may move it meanwhile, and the one looked in is the one to leave out below.
        val first = recent
        first?.index?.find(id)?.let { if (it >= 0) return first to it }
        for (store in stores()) for (pack in store.packs.values) {
            if (pack === first) continue
            val position = pack.index.find(id)
            if (position >= 0) {
                recent = pack
                return pack to position
            }
        }
        return null
    }

    private suspend fun begunWith(digits: String): Set<ObjectId> = buildSet {
        val low = ObjectId.parse(digits.padEnd(ObjectId.DIGITS, '0'))
        val high = ObjectId.parse(digits.padEnd(ObjectId.DIGITS, 'f'))
        for (store in stores()) {
            store.loose.find(digits, this)
            store.packs.values.forEach { addAll(it.index.between(low, high, most = 2)) }
        }
    }

    /** The repository's own objects, and then those of the repositories it borrows from, nearest first. */
    private suspend fun stores(): List<Store> = lock.withLock {
        known ?: buildList {
            val seen = mutableSetOf<String>()
            suspend fun add(path: String, depth: Int) {
                // git, too, passes over one that is gone: an object that was only there is then not found.
                val real = storage.realPath(path) ?: return
                if (!seen.add(real)) return
                add(Store(real, LooseObjects(storage, real, limits), packsIn(real, emptyMap())))
                if (depth == MOST_ALTERNATES) return
                val listed = storage.readWhole("$real/info/alternates", limits)?.decodeToString() ?: return
                listed.lines().filter { it.isNotEmpty() && !it.startsWith('#') }.forEach { add(Paths.resolve(real, it), depth + 1) }
            }
            add(directory, 0)
        }.also { known = it }
    }

    /** Lists the packs again, and says whether they are not the ones known. */
    private suspend fun refreshed(): Boolean {
        val stores = stores()
        return lock.withLock {
            var changed = false
            for (store in stores) {
                val now = packsIn(store.directory, store.packs)
                if (now.keys != store.packs.keys) {
                    store.packs = now
                    changed = true
                }
            }
            if (changed) recent = null
            changed
        }
    }

    private suspend fun packsIn(directory: String, before: Map<String, Pack>): Map<String, Pack> {
        val names = storage.list("$directory/pack").toSet()
        return names.filter { it.endsWith(".idx") }.map { it.removeSuffix(".idx") }.filter { "$it.pack" in names }
            .associateWith { before[it] ?: Pack.open("$directory/pack/$it", files, limits, bases) }
    }

    /** What [local] found: the directory, the loose objects, and the packs. */
    internal class LocalObjects(val directory: String, val loose: List<ObjectId>, val packs: List<LocalPack>)

    /**
     * A pack of the repository's own, at [path] without its `.pack` and `.idx`: kept by a `.keep` file, a partial
     * clone's from its remote, or one of git's cruft packs of objects nothing reaches, which say when each was last used.
     */
    internal class LocalPack(
        val path: String,
        val pack: Pack,
        val keep: Boolean,
        val promisor: Boolean,
        val cruft: Boolean,
        /** When the pack was written, in nanoseconds since 1970, or 0 when the storage cannot say. */
        val modified: Long,
    ) {
        /** Whether housekeeping may pack its objects again and remove it. */
        val repackable: Boolean get() = !keep && !promisor && !cruft
    }

    companion object {
        /** git knows this one whether or not it is stored: a commit of no files has it as its tree. */
        private val emptyTree = ObjectId.parse("4b825dc642cb6eb9a060e54bf8d69288fbee4904")
        private const val MOST_ALTERNATES = 5

        /** The shortest id git shows unless told otherwise. */
        private const val DEFAULT_ABBREVIATION = 7

        /** The shortest `core.abbrev` git accepts. */
        private const val MIN_ABBREVIATION = 4

        /** The `core.abbrev` values git reads as false: show the whole id. */
        private val FULL_ABBREVIATION = setOf("no", "false", "off", "")

        private fun verify(id: ObjectId, raw: RawObject) =
            verify(id, "${raw.kind.text} ${raw.contents.size}\u0000".encodeToByteArray(), raw.contents)

        /** Refuses [parts], taken together, unless [id] is their hash and they were not built to share it with others. */
        internal fun verify(id: ObjectId, vararg parts: ByteArray) {
            val sha1 = Sha1()
            parts.forEach { sha1.update(it) }
            val actual = ObjectId.fromBytes(sha1.digest())
            if (actual != id) damaged("Object $id is damaged: what is stored is $actual")
            if (sha1.collision) damaged("Object $id was built to have the same id as another")
        }
    }
}

private const val MOST_REPLACED = 5

/**
 * Marks work that reads objects as they are stored, never their replacements, as git's packing, pushing and checking
 * do: `withContext(StoredObjects) { ... }`.
 */
internal object StoredObjects : kotlin.coroutines.AbstractCoroutineContextElement(StoredObjectsKey)

internal object StoredObjectsKey : kotlin.coroutines.CoroutineContext.Key<StoredObjects>
