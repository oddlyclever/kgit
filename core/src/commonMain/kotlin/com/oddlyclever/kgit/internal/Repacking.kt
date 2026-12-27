package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.HousekeepingPhase
import com.oddlyclever.kgit.HousekeepingProgress
import com.oddlyclever.kgit.HousekeepingResult
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.References
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.Tag
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.unsupported
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.unwritable
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Housekeeping, as `git gc` does it; see `Housekeeping`. */
internal class Repacking(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    /** The repository's configuration as it is now. */
    private val config: suspend () -> Config,
) {
    private val objectsDirectory = "$commonDirectory/objects"

    /** Expiring reflog entries, which housekeeping does first, as `git gc` does. */
    val reflogs = ReflogExpiry(storage, gitDirectory, commonDirectory, limits, objects, references, config)

    suspend fun isNeeded(): Boolean {
        val config = config()
        val auto = config["gc.auto"]?.toIntOrNull() ?: DEFAULT_AUTO
        if (auto <= 0) return false
        // As git estimates it: the loose objects in one of the 256 folders, times 256.
        val sample = storage.list("$objectsDirectory/17").count { it.length == ObjectId.DIGITS - 2 && it.all(::isHex) }
        if (sample > (auto + 255) / 256) return true
        val packLimit = config["gc.autopacklimit"]?.toIntOrNull() ?: DEFAULT_PACK_LIMIT
        if (packLimit <= 0) return false
        val names = storage.list("$objectsDirectory/pack").toSet()
        val packs = names.count { it.endsWith(".idx") && "${it.removeSuffix(".idx")}.pack" in names && "${it.removeSuffix(".idx")}.keep" !in names }
        return packs > packLimit
    }

    suspend fun run(
        pruneOlderThan: Duration?,
        expireReflogs: Boolean,
        progress: ((HousekeepingProgress) -> Unit)?,
        reuseDeltas: Boolean = true,
        aggressive: Boolean = false,
    ): HousekeepingResult {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val config = config()
        val expiry = pruneOlderThan ?: config["gc.pruneexpire"]?.let(::expiryOf) ?: DEFAULT_EXPIRY
        val lock = GcLock(writable, commonDirectory, limits)
        lock.take()
        try {
            val expired = if (expireReflogs) reflogs.run() else 0
            return Run(writable, config, expiry, progress, reuseDeltas, aggressive).run(expired)
        } finally {
            withContext(NonCancellable) { lock.release() }
        }
    }

    private inner class Run(
        val storage: WritableGitStorage,
        val config: Config,
        val expiry: Duration,
        val progress: ((HousekeepingProgress) -> Unit)?,
        val reuseDeltas: Boolean,
        val aggressive: Boolean,
    ) {
        private val now = Clock.System.now()

        /** Whether something last changed at [modified], in nanoseconds since 1970 or 0 if not known, is old enough to go. */
        fun expired(modified: Long): Boolean = when {
            expiry == Duration.ZERO -> true
            expiry.isInfinite() || modified == 0L -> false
            else -> now - (modified / 1_000_000).let { kotlin.time.Instant.fromEpochMilliseconds(it) } > expiry
        }

        fun tell(phase: HousekeepingPhase, done: Long, total: Long) {
            progress?.invoke(HousekeepingProgress(phase, done, total))
        }

        suspend fun run(reflogEntriesExpired: Int): HousekeepingResult {
            val before = objects.local()
            val bytesBefore = bytes(before)
            val partial = config["extensions.partialclone"] != null
            val shallow = Shallow.read(storage, commonDirectory, limits)

            // What is reachable, in the order it is to be written, with the path it was reached by.
            // Every tree is read for it, even where a bitmap index could say what is reachable without: a bitmap keeps
            // only a hash of each object's path, and deltas chosen by that make a larger pack. git, too, counts without
            // bitmaps for a pack it keeps.
            val reached = reachable(roots(), shallow, partial)
            val loose = before.loose.toHashSet()
            val repackable = before.packs.filter { it.repackable }
            val kept = before.packs.filter { !it.repackable }
            suspend fun inRepackable(id: ObjectId) = id in loose || repackable.any { it.pack.index.find(id) >= 0 }
            val items = reached.values.filter { inRepackable(it.id) }

            // The new pack, checked, before anything is removed.
            // Aggressive is `git gc --aggressive`: a wider window, its own depth, and every delta found afresh.
            val window = if (aggressive) config["gc.aggressivewindow"]?.toIntOrNull() ?: AGGRESSIVE_WINDOW else config["pack.window"]?.toIntOrNull() ?: PackWriter.DEFAULT_WINDOW
            val depth = (if (aggressive) config["gc.aggressivedepth"]?.toIntOrNull() ?: AGGRESSIVE_DEPTH else config["pack.depth"]?.toIntOrNull() ?: PackWriter.DEFAULT_DEPTH).coerceAtMost(limits.maxDeltaDepth)
            val memory = config["pack.windowmemory"]?.let(::sizeOf)?.takeIf { it > 0 } ?: PackWriter.DEFAULT_WINDOW_MEMORY
            val largest = config["core.bigfilethreshold"]?.let(::sizeOf) ?: PackWriter.DEFAULT_LARGEST
            var written: PackWritten? = null
            var installed: String? = null
            var bitmapWritten = false
            var bitmapsReused = 0
            if (items.isNotEmpty()) {
                val writer = PackWriter(
                    objects, window, depth, offsetDeltas = true, windowMemory = memory, largest = largest,
                    reuseDeltas = reuseDeltas && !aggressive, limits = limits,
                )
                writer.plan(items) { done, total -> tell(HousekeepingPhase.Compressing, done, total) }
                val (pack, result, placed) = writeAndCheck(writer, items)
                written = result
                installed = pack
                // A bitmap only where everything reachable is in the one pack, as git writes one.
                if (wantsBitmap() && !partial && shallow.isEmpty() && items.size == reached.size) {
                    val reused = writeBitmapFor(pack, placed, reached, result.checksum, before.packs)
                    bitmapWritten = reused >= 0
                    bitmapsReused = reused.coerceAtLeast(0)
                }
            }

            // git's commit-graph, written before anything is removed, as `git gc` writes it.
            val commitGraphWritten = wantsCommitGraph(shallow) && writeCommitGraph()

            // Objects nothing reaches in a pack that is to go, which are recent, stay: loose, as git leaves them.
            tell(HousekeepingPhase.Pruning, 0, 0)
            var unreachableRemoved = 0
            var packsRemoved = 0
            objects.close()
            for (old in repackable) {
                if (old.path == installed) continue
                var unreachable = 0
                old.pack.index.forEach { id ->
                    if (id in reached || objects.isLoose(id)) return@forEach
                    if (expired(old.modified)) {
                        unreachable++
                    } else {
                        val raw = old.pack.read(old.pack.index.find(id))
                        objects.writeLoose(raw.kind, raw.contents)
                    }
                }
                objects.close()
                if (removePack(old.path)) {
                    packsRemoved++
                    unreachableRemoved += unreachable
                }
            }
            if (packsRemoved > 0) {
                // git's index of several packs would name some that are gone; git makes it again when it wants one.
                storage.remove("$objectsDirectory/pack/multi-pack-index")
                storage.removeAll("$objectsDirectory/pack/multi-pack-index.d")
            }

            // Loose objects: those packed now go, and those nothing reaches once they are old enough.
            val packedNow = installed?.let { path -> objects.local().packs.firstOrNull { it.path == path } }
            var looseRemoved = 0
            before.loose.forEachIndexed { i, id ->
                if (i and 0xff == 0) tell(HousekeepingPhase.Pruning, i.toLong(), before.loose.size.toLong())
                val path = "$objectsDirectory/${id.toString().take(2)}/${id.toString().substring(2)}"
                val packed = packedNow?.pack?.index?.find(id)?.let { it >= 0 } == true || kept.any { it.pack.index.find(id) >= 0 }
                val goes = when {
                    packed -> true
                    id in reached -> false
                    else -> expired(storage.stat(path)?.modified ?: return@forEachIndexed)
                }
                if (goes) {
                    storage.remove(path)
                    looseRemoved++
                    if (!packed) unreachableRemoved++
                }
            }
            if (!commitGraphWritten) removeStaleCommitGraph()
            tidy()
            val referencesPacked = packReferences()
            writeInfoPacks()
            objects.close()

            val after = objects.local()
            return HousekeepingResult(
                objectsPacked = written?.count ?: 0,
                deltas = written?.deltas ?: 0,
                packsRemoved = packsRemoved,
                looseRemoved = looseRemoved,
                unreachableRemoved = unreachableRemoved,
                referencesPacked = referencesPacked,
                reflogEntriesExpired = reflogEntriesExpired,
                bytesBefore = bytesBefore,
                bytesAfter = bytes(after),
                bitmapWritten = bitmapWritten,
                bitmapsReused = bitmapsReused,
                commitGraphWritten = commitGraphWritten,
            )
        }

        /**
         * Whether to write a commit-graph, as `git gc` decides: unless `core.commitGraph` or `gc.writeCommitGraph` is
         * false, and never where git will not use one, in a shallow repository, one with grafts, or one with replacements.
         */
        private suspend fun wantsCommitGraph(shallow: Set<ObjectId>): Boolean =
            config.boolean("core.commitgraph") != false && config.boolean("gc.writecommitgraph") != false && shallow.isEmpty() &&
                storage.kind("$commonDirectory/info/grafts") == null && references.all().none { it.name.startsWith("refs/replace/") }

        /**
         * Writes the commit-graph of every commit the references reach, as `git commit-graph write --reachable` does, in
         * place of any git left, the chain of a split one included. False, writing nothing, where a commit it would name
         * is not on this device, as in a partial clone that left it out.
         */
        private suspend fun writeCommitGraph(): Boolean {
            val commits = LinkedHashMap<ObjectId, Commit>()
            val todo = ArrayDeque<ObjectId>()
            for (reference in references.all()) {
                val target = if (objects.contains(reference.id) && objects.read(reference.id) is Tag) peeled(reference.id) ?: continue else reference.id
                if (target !in commits) todo.addLast(target)
            }
            while (todo.isNotEmpty()) {
                val id = todo.removeFirst()
                if (id in commits) continue
                if (!objects.contains(id)) return false
                val commit = objects.read(id) as? Commit ?: continue
                commits[id] = commit
                for (parent in commit.parents) if (parent !in commits) todo.addLast(parent)
            }
            val info = "$objectsDirectory/info"
            storage.makeDirectory(info)
            val lock = "$info/commit-graph.lock"
            val bytes = CommitGraph.write(commits.values)
            val output = storage.create(lock)
            try {
                output.write(bytes, 0, bytes.size)
                output.close()
                storage.move(lock, "$info/commit-graph")
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    bestEffort { output.close() }
                    bestEffort { storage.remove(lock) }
                }
                throw e
            }
            CommitGraph.removeChain(storage, objectsDirectory)
            return true
        }

        /** Removes a commit-graph that names a commit no longer here, since git would trust it. */
        private suspend fun removeStaleCommitGraph() {
            val named = CommitGraph.named(storage, objectsDirectory, limits)
            if (named != null && named.all { objects.contains(it) }) return
            if (named == null && CommitGraph.files(storage, objectsDirectory).isEmpty()) return
            for (file in CommitGraph.files(storage, objectsDirectory)) bestEffort { storage.remove(file) }
        }

        /**
         * Writes [items] as a pack and its index under names nothing reads, reads every object back and checks it
         * against its id, then puts them where git looks, the index last. Returns where it is, and what was written.
         */
        private suspend fun writeAndCheck(writer: PackWriter, items: List<PackItem>): Triple<String, PackWritten, List<Pair<ObjectId, Long>>> {
            val directory = "$objectsDirectory/pack"
            storage.makeDirectory(directory)
            val temporary = Random.nextLong().toULong().toString(16)
            val packPath = "$directory/tmp_pack_$temporary"
            val indexPath = "$directory/tmp_idx_$temporary"
            val files = FileCache(storage, limits.cacheBytes / 2)
            var reversePath: String? = null
            try {
                val placed = ArrayList<Triple<ObjectId, Long, Int>>(items.size)
                val result = storage.create(packPath).let { output ->
                    try {
                        val buffered = BufferedSink(output)
                        writer.write(
                            items,
                            buffered,
                            progress = { done, total, _ -> if (done and 0xff == 0L || done == total) tell(HousekeepingPhase.Writing, done, total) },
                            written = { item, offset, crc -> placed += Triple(item.id, offset, crc) },
                        ).also { buffered.flush() }
                    } finally {
                        withContext(NonCancellable) { output.close() }
                    }
                }
                storage.create(indexPath).let { output ->
                    try {
                        val buffered = BufferedSink(output)
                        writeIndex(placed, result.checksum, buffered)
                        buffered.flush()
                    } finally {
                        withContext(NonCancellable) { output.close() }
                    }
                }
                val index = PackIndex.open(files.file(indexPath))
                val reader = PackReader(files.file(packPath), limits, DeltaBases(limits.cacheBytes / 4), index::find)
                placed.forEachIndexed { i, (id, offset, _) ->
                    if (i and 0xff == 0) tell(HousekeepingPhase.Pruning, i.toLong(), placed.size.toLong())
                    if (index.find(id) != offset) damaged("The pack just written does not hold $id where its index says")
                    val raw = reader.read(offset)
                    if (ObjectId.fromBytes(hash(raw.kind, raw.contents, 0, raw.contents.size)) != id) damaged("The pack just written holds $id wrongly")
                }
                files.close()
                if (wantsReverseIndex()) {
                    val bytes = reverseIndex(placed.map { it.first to it.second }, result.checksum)
                    reversePath = "$directory/tmp_rev_$temporary"
                    storage.create(reversePath).let { output ->
                        try {
                            output.write(bytes, 0, bytes.size)
                        } finally {
                            withContext(NonCancellable) { output.close() }
                        }
                    }
                }
                val name = "$directory/pack-${result.checksum}"
                if (storage.realPath("$name.idx") != null && storage.realPath("$name.pack") != null) {
                    // The same pack is there already: its name is its checksum.
                    storage.remove(packPath)
                    storage.remove(indexPath)
                    reversePath?.let { if (storage.realPath("$name.rev") == null) storage.move(it, "$name.rev") else storage.remove(it) }
                } else {
                    storage.move(packPath, "$name.pack")
                    // The reverse index before the index, which is what makes the pack seen, as git orders them.
                    reversePath?.let { storage.move(it, "$name.rev") }
                    storage.move(indexPath, "$name.idx")
                }
                return Triple(name, result, placed.map { it.first to it.second })
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    files.close()
                    bestEffort { storage.remove(packPath) }
                    bestEffort { storage.remove(indexPath) }
                    reversePath?.let { bestEffort { storage.remove(it) } }
                }
                throw e
            }
        }

        /** Whether to write a reverse index beside the pack, as git's `pack.writeReverseIndex` says: unless set, yes. */
        private fun wantsReverseIndex(): Boolean = config.boolean("pack.writereverseindex") ?: true

        /** Whether to write a bitmap index, as git's `repack.writeBitmaps` says: unless set, in a bare repository. */
        private fun wantsBitmap(): Boolean = config.boolean("repack.writebitmaps") ?: (config.boolean("core.bare") == true)

        /**
         * Writes the bitmap index of the pack just written at [pack], for the objects [reached], built where it can be
         * from the bitmaps of [old], the packs there were before, and returns how many of those were used, or -1 when
         * none was written. A bitmap is never needed, so one that cannot be written is left out rather than failing
         * housekeeping.
         */
        private suspend fun writeBitmapFor(pack: String, placed: List<Pair<ObjectId, Long>>, reached: Map<ObjectId, PackItem>, checksum: ObjectId, old: List<ObjectDatabase.LocalPack>): Int {
            val temporary = "$objectsDirectory/pack/tmp_bitmap_${Random.nextLong().toULong().toString(16)}"
            try {
                val tips = ArrayList<ObjectId>()
                for (reference in references.all()) {
                    var id = reference.id
                    var depth = 0
                    while (depth++ <= limits.maxTagDepth) {
                        when (val found = if (objects.contains(id)) objects.read(id) else break) {
                            is Commit -> {
                                tips += id
                                break
                            }
                            is Tag -> id = found.target
                            else -> break
                        }
                    }
                }
                // An old bitmap that cannot be read, or is for another pack, is passed over.
                val previous = old.mapNotNull { PackBitmap.load(storage, it.path, it.pack.index, limits) }
                val written = writeBitmap(objects, placed, reached, tips, checksum, previous) ?: return -1
                val bytes = written.bytes
                storage.create(temporary).let { output ->
                    try {
                        output.write(bytes, 0, bytes.size)
                    } finally {
                        withContext(NonCancellable) { output.close() }
                    }
                }
                storage.move(temporary, "$pack.bitmap")
                return written.reused
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                withContext(NonCancellable) { bestEffort { storage.remove(temporary) } }
                throw e
            } catch (_: GitException) {
                bestEffort { storage.remove(temporary) }
                return -1
            }
        }

        /** Removes the pack at [path] and what goes with it, the index first; false when the system would not. */
        private suspend fun removePack(path: String): Boolean {
            try {
                storage.remove("$path.idx")
            } catch (_: Exception) {
                return false
            }
            for (ending in listOf(".pack", ".rev", ".bitmap")) bestEffort { storage.remove("$path$ending") }
            return true
        }

        /** Removes the loose objects' empty folders, and what git or kgit left half-written long enough ago. */
        private suspend fun tidy() {
            for (fan in 0 until 256) {
                val folder = "$objectsDirectory/${fan.toString(16).padStart(2, '0')}"
                val names = storage.list(folder)
                for (name in names) if (name.startsWith("tmp_obj_")) {
                    if (expired(storage.stat("$folder/$name")?.modified ?: 0)) bestEffort { storage.remove("$folder/$name") }
                }
                if (storage.kind(folder) == StorageKind.Directory && storage.list(folder).isEmpty()) bestEffort { storage.remove(folder) }
            }
            val pack = "$objectsDirectory/pack"
            for (name in storage.list(pack)) if (name.startsWith("tmp_") || name.startsWith(".tmp-")) {
                if (expired(storage.stat("$pack/$name")?.modified ?: 0)) bestEffort { storage.remove("$pack/$name") }
            }
        }

        /** Rewrites `objects/info/packs`, which git keeps for servers that serve files as they are, where there is one. */
        private suspend fun writeInfoPacks() {
            val path = "$objectsDirectory/info/packs"
            if (storage.kind(path) != StorageKind.File) return
            val names = storage.list("$objectsDirectory/pack").filter { it.endsWith(".pack") && "${it.removeSuffix(".pack")}.idx" in storage.list("$objectsDirectory/pack") }
            storage.replace(path, (names.sorted().joinToString("") { "P $it\n" } + "\n").encodeToByteArray())
        }

        /**
         * Moves the references kept one to a file into `packed-refs`, under its lock, and then removes each file that
         * still says what was packed, under its own; one that changed meanwhile stays, and says more than the packed one.
         */
        private suspend fun packReferences(): Int {
            val packedPath = "$commonDirectory/packed-refs"
            val lock = "$packedPath.lock"
            val output = storage.create(lock)
            val loose = LinkedHashMap<String, ObjectId>()
            try {
                val packed = readPacked(packedPath)
                listLoose("refs", loose)
                val all = HashMap<String, Pair<ObjectId, ObjectId?>>()
                for ((name, id) in packed + loose) {
                    if (!objects.contains(id)) {
                        // A reference to an object that is not here stays as it is.
                        loose.remove(name)
                        if (name in packed) all[name] = id to null
                        continue
                    }
                    all[name] = id to peeled(id)
                }
                output.write(packedText(all))
                output.close()
                storage.move(lock, packedPath)
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    bestEffort { output.close() }
                    bestEffort { storage.remove(lock) }
                }
                throw e
            }
            var count = 0
            for ((name, id) in loose) {
                val path = "$commonDirectory/$name"
                val own = try {
                    storage.create("$path.lock")
                } catch (_: Exception) {
                    continue
                }
                try {
                    own.close()
                    val now = storage.readStart(path, MOST_REFERENCE)?.trim()
                    if (now == id.toString()) {
                        storage.remove(path)
                        count++
                    }
                } finally {
                    withContext(NonCancellable) { bestEffort { storage.remove("$path.lock") } }
                }
                // The folders it leaves empty go, but not `refs/heads` and the like themselves, as git leaves them.
                var parent = Paths.parent(path)
                while (parent != null && parent.count { it == '/' } > "$commonDirectory/refs/x".count { it == '/' } && storage.list(parent).isEmpty()) {
                    bestEffort { storage.remove(parent!!) }
                    parent = Paths.parent(parent)
                }
            }
            return count
        }

        private suspend fun peeled(id: ObjectId): ObjectId? {
            var at = id
            var tag = objects.read(at) as? Tag ?: return null
            var depth = 0
            while (true) {
                at = tag.target
                if (depth++ == limits.maxTagDepth || !objects.contains(at)) return null
                tag = objects.read(at) as? Tag ?: return at
            }
        }

        private suspend fun readPacked(path: String): Map<String, ObjectId> {
            val text = storage.readWhole(path, limits)?.decodeToString() ?: return emptyMap()
            return buildMap {
                for (line in text.lineSequence()) {
                    if (line.isEmpty() || line[0] == '#' || line[0] == '^' || line.length <= ObjectId.DIGITS) continue
                    val id = ObjectId.parseOrNull(line.take(ObjectId.DIGITS)) ?: continue
                    put(line.substring(ObjectId.DIGITS + 1), id)
                }
            }
        }

        /** The references kept one to a file below [directory], shared by every checkout, that name an object directly. */
        private suspend fun listLoose(directory: String, into: MutableMap<String, ObjectId>, depth: Int = 0) {
            if (depth > MOST_DIRECTORIES) return
            for (entry in storage.list("$commonDirectory/$directory")) {
                if (entry.endsWith(".lock")) continue
                val name = "$directory/$entry"
                if (!RefNames.isWellFormed(name)) continue
                when (storage.kind("$commonDirectory/$name")) {
                    StorageKind.Directory -> listLoose(name, into, depth + 1)
                    StorageKind.File -> if (!RefNames.isPerWorktree(name)) {
                        val text = storage.readStart("$commonDirectory/$name", MOST_REFERENCE)?.trim() ?: continue
                        ObjectId.parseOrNull(text)?.let { into[name] = it }
                    }
                    else -> {}
                }
            }
        }

        /**
         * Everything that names an object and keeps it: the references, `HEAD` and git's other such names, the reflogs,
         * and the indexes, of this checkout and of every other of the same repository.
         */
        private suspend fun roots(): List<ObjectId> {
            val roots = ArrayList<ObjectId>()
            for (reference in references.all()) roots += reference.id
            val directories = buildList {
                add(gitDirectory)
                if (commonDirectory != gitDirectory) add(commonDirectory)
                for (name in storage.list("$commonDirectory/worktrees")) add("$commonDirectory/worktrees/$name")
            }.distinct()
            for (directory in directories) {
                for (name in NAMES) {
                    val text = storage.readWhole("$directory/$name", limits)?.decodeToString() ?: continue
                    for (line in text.lineSequence()) {
                        if (line.startsWith("ref:")) {
                            references.find(line.removePrefix("ref:").trim())?.let { roots += it.id }
                        } else {
                            ObjectId.parseOrNull(line.take(ObjectId.DIGITS))?.let { roots += it }
                        }
                    }
                }
                // What a stopped cherry-pick, revert or rebase still has to do, which nothing else may name.
                for (name in STATE_IDS) {
                    val text = storage.readWhole("$directory/$name", limits)?.decodeToString() ?: continue
                    for (word in text.split(' ', '\t', '\n', '\r')) ObjectId.parseOrNull(word)?.let { roots += it }
                }
                for (name in STATE_TODOS) {
                    val text = storage.readWhole("$directory/$name", limits)?.decodeToString() ?: continue
                    roots += todoIds(text)
                }
                // Another checkout's own references, such as its bisection.
                if (directory != gitDirectory && directory != commonDirectory) {
                    val own = LinkedHashMap<String, ObjectId>()
                    listLooseIn(directory, "refs", own)
                    roots += own.values
                }
                readLogs("$directory/logs", roots)
                // A split index whole, with its shared index's entries; a sparse index's directories are trees, kept whole.
                val file = IndexFile.readWhole(storage, "$directory/index", directory, limits)
                if (file != null) {
                    for (entry in file.entries) if (entry.mode != SUBMODULE) roots += entry.id
                    roots += file.extensionObjects
                }
            }
            return roots
        }

        /**
         * The commits a todo list names, as git writes one for a cherry-pick, a revert or a rebase: the first word after
         * a command that takes a commit, past its flags, whole or shortened as the list has it.
         */
        private suspend fun todoIds(text: String): List<ObjectId> {
            val found = ArrayList<ObjectId>()
            for (line in text.lineSequence()) {
                val words = line.trim().split(' ', '\t').filter(String::isNotEmpty)
                if (words.isEmpty() || words[0].lowercase() !in TODO_COMMANDS) continue
                val word = words.drop(1).firstOrNull { !it.startsWith("-") } ?: continue
                if (word.length !in MIN_SHORT_ID..ObjectId.DIGITS || !word.lowercase().all(::isHex)) continue
                val id = ObjectId.parseOrNull(word) ?: try {
                    objects.find(word)
                } catch (e: GitException) {
                    null
                }
                id?.let { found += it }
            }
            return found
        }

        private suspend fun listLooseIn(root: String, directory: String, into: MutableMap<String, ObjectId>, depth: Int = 0) {
            if (depth > MOST_DIRECTORIES) return
            for (entry in storage.list("$root/$directory")) {
                val name = "$directory/$entry"
                when (storage.kind("$root/$name")) {
                    StorageKind.Directory -> listLooseIn(root, name, into, depth + 1)
                    StorageKind.File -> storage.readStart("$root/$name", MOST_REFERENCE)?.trim()?.let(ObjectId::parseOrNull)?.let { into[name] = it }
                    else -> {}
                }
            }
        }

        private suspend fun readLogs(path: String, into: MutableList<ObjectId>, depth: Int = 0) {
            when (storage.kind(path)) {
                StorageKind.Directory -> if (depth <= MOST_DIRECTORIES) for (name in storage.list(path)) readLogs("$path/$name", into, depth + 1)
                StorageKind.File -> {
                    val text = storage.readWhole(path, limits)?.decodeToString() ?: return
                    for (line in text.lineSequence()) {
                        if (line.length < 2 * ObjectId.DIGITS + 1) continue
                        ObjectId.parseOrNull(line.take(ObjectId.DIGITS))?.let { into += it }
                        ObjectId.parseOrNull(line.substring(ObjectId.DIGITS + 1, 2 * ObjectId.DIGITS + 1))?.let { into += it }
                    }
                }
                else -> {}
            }
        }

        /**
         * The objects [roots] reach, each with the path it was first reached by: commits in the order found, then tags,
         * then trees and files as the commits hold them. History stops at [shallow]. An object a root names that is not
         * here is passed over, as one a reflog or an index still names after it went; one a commit or a tree names may be
         * missing only in a partial clone, and is otherwise damage.
         */
        private suspend fun reachable(roots: List<ObjectId>, shallow: Set<ObjectId>, partial: Boolean): LinkedHashMap<ObjectId, PackItem> {
            val commits = LinkedHashMap<ObjectId, PackItem>()
            val tags = LinkedHashMap<ObjectId, PackItem>()
            val trees = ArrayList<Pair<ObjectId, String>>()
            val loose = ArrayList<Pair<ObjectId, ObjectKind>>()
            val seen = HashSet<ObjectId>()
            val waiting = ArrayDeque<Pair<ObjectId, Boolean>>()
            for (root in roots.distinct().reversed()) waiting.addLast(root to true)
            var counted = 0L
            while (waiting.isNotEmpty()) {
                val (id, root) = waiting.removeLast()
                if (!seen.add(id)) continue
                if (!objects.contains(id)) {
                    if (root || partial) continue
                    damaged("Object $id is reachable and not in the repository")
                }
                if (++counted and 0xff == 0L) tell(HousekeepingPhase.Counting, counted, 0)
                when (val found = objects.read(id)) {
                    is Commit -> {
                        commits[id] = PackItem(id, ObjectKind.Commit, "")
                        trees += found.tree to ""
                        if (id !in shallow) for (parent in found.parents.reversed()) waiting.addLast(parent to false)
                    }
                    is Tag -> {
                        tags[id] = PackItem(id, ObjectKind.Tag, "")
                        waiting.addLast(found.target to false)
                    }
                    is Tree -> trees += id to ""
                    else -> loose += id to ObjectKind.Blob
                }
            }
            val out = LinkedHashMap<ObjectId, PackItem>()
            out.putAll(commits)
            out.putAll(tags)
            suspend fun walk(tree: ObjectId, path: String) {
                if (tree in out) return
                if (!objects.contains(tree)) {
                    if (partial) return
                    damaged("Tree $tree is reachable and not in the repository")
                }
                out[tree] = PackItem(tree, ObjectKind.Tree, path)
                if (++counted and 0xff == 0L) tell(HousekeepingPhase.Counting, counted, 0)
                for (entry in (objects.read(tree) as? Tree ?: damaged("$tree is reachable as a tree and is not one")).entries) {
                    val at = if (path.isEmpty()) entry.name else "$path/${entry.name}"
                    when (entry.mode) {
                        FileMode.Directory -> walk(entry.id, at)
                        FileMode.Submodule -> {}
                        else -> if (entry.id !in out) {
                            if (!objects.contains(entry.id)) {
                                if (!partial) damaged("File ${entry.id} is reachable and not in the repository")
                            } else {
                                out[entry.id] = PackItem(entry.id, ObjectKind.Blob, at)
                            }
                        }
                    }
                }
            }
            for ((tree, path) in trees) walk(tree, path)
            for ((id, kind) in loose) if (id !in out) out[id] = PackItem(id, kind, "")
            tell(HousekeepingPhase.Counting, out.size.toLong(), out.size.toLong())
            return out
        }

        private suspend fun bytes(local: ObjectDatabase.LocalObjects): Long {
            var total = 0L
            for (pack in local.packs) {
                total += storage.stat("${pack.path}.pack")?.size ?: 0
                total += storage.stat("${pack.path}.idx")?.size ?: 0
            }
            for (id in local.loose) {
                val name = id.toString()
                total += storage.stat("${local.directory}/${name.take(2)}/${name.substring(2)}")?.size ?: 0
            }
            return total
        }
    }

    companion object {
        private const val DEFAULT_AUTO = 6700
        private const val DEFAULT_PACK_LIMIT = 50

        /** `gc.aggressiveWindow` and `gc.aggressiveDepth` where they are not set, as git documents them. */
        private const val AGGRESSIVE_WINDOW = 250
        private const val AGGRESSIVE_DEPTH = 50
        private val DEFAULT_EXPIRY = 14.days
        private const val MOST_REFERENCE = 1024
        private const val MOST_DIRECTORIES = 64

        /** An index entry's mode for a submodule, whose commit is another repository's. */
        private const val SUBMODULE = 0b1110_000_000_000_000

        /** git's names for commits beside the references, which keep what they name. */
        private val NAMES = listOf("HEAD", "ORIG_HEAD", "MERGE_HEAD", "FETCH_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "BISECT_HEAD", "AUTO_MERGE", "REBASE_HEAD")

        private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f'

        /**
         * Files of a stopped cherry-pick, revert or rebase that hold whole ids: the sequencer's, `rebase-merge`'s and
         * `rebase-apply`'s, as git documents and writes them, the rewritten lists' pairs included.
         */
        private val STATE_IDS = listOf(
            "sequencer/head", "sequencer/abort-safety",
            "rebase-merge/orig-head", "rebase-merge/onto", "rebase-merge/stopped-sha", "rebase-merge/amend",
            "rebase-merge/squash-onto", "rebase-merge/rewritten-list", "rebase-merge/rewritten-pending",
            "rebase-apply/orig-head", "rebase-apply/onto", "rebase-apply/abort-safety", "rebase-apply/original-commit",
        )

        /** Todo lists, whose lines name commits after a command, shortened in the sequencer's and whole in a rebase's. */
        private val STATE_TODOS = listOf("sequencer/todo", "rebase-merge/git-rebase-todo", "rebase-merge/git-rebase-todo.backup", "rebase-merge/done")

        /** The todo commands that name a commit, long and short. */
        private val TODO_COMMANDS = setOf("pick", "p", "revert", "reword", "r", "edit", "e", "squash", "s", "fixup", "f", "drop", "d", "merge", "m")

        /** The shortest id a todo list shortens to. */
        private const val MIN_SHORT_ID = 4

        /**
         * How long `gc.pruneExpire` says: `now`, `never`, or a number of units ago, as `2.weeks.ago` or `3 days ago`; a
         * minus sign before the number is passed over, as git passes over it. Anything else is taken as never, which
         * removes nothing that might be wanted.
         */
        fun expiryOf(text: String): Duration {
            val value = text.trim().lowercase()
            if (value == "now") return Duration.ZERO
            if (value == "never" || value == "false") return Duration.INFINITE
            val parts = value.split('.', ' ').filter(String::isNotEmpty)
            if (parts.size != 3 || parts[2] != "ago") return Duration.INFINITE
            // git's date reading passes over a minus sign: `-1.days.ago` is a day ago, never a moment to come.
            val count = parts[0].removePrefix("-").toLongOrNull() ?: return Duration.INFINITE
            val unit = when (parts[1].removeSuffix("s")) {
                "second" -> 1.seconds
                "minute" -> 1.minutes
                "hour" -> 1.hours
                "day" -> 1.days
                "week" -> 7.days
                "month" -> 30.days
                "year" -> 365.days
                else -> return Duration.INFINITE
            }
            return unit * count.toDouble()
        }

        /** A size as git's configuration writes one: a number, with `k`, `m` or `g` after it for 1024 times as many. */
        fun sizeOf(text: String): Long? {
            val value = text.trim().lowercase()
            val unit = when (value.lastOrNull()) {
                'k' -> 1024L
                'm' -> 1024L * 1024
                'g' -> 1024L * 1024 * 1024
                else -> 1L
            }
            return (if (unit == 1L) value else value.dropLast(1)).toLongOrNull()?.times(unit)
        }
    }
}

/**
 * git's lock on housekeeping: `gc.pid`, which says that a `gc` is running, made under its own lock as git makes it. One
 * there that is less than 12 hours old is taken to be another's, as git takes one from another machine.
 */
internal class GcLock(private val storage: WritableGitStorage, directory: String, private val limits: GitLimits) {
    private val path = "$directory/gc.pid"
    private var held = false

    suspend fun take() {
        // The lock first, then what it guards, as git takes it: looking at gc.pid before holding gc.pid.lock lets two
        // runs both see none and both go on.
        val lock = "$path.lock"
        val output = try {
            storage.create(lock)
        } catch (e: GitException) {
            if (storage.stat(lock) != null) unwritable(path, "git's gc, or kgit's housekeeping, is running in this repository")
            throw e
        }
        try {
            val stat = storage.stat(path)
            if (stat != null) {
                val age = Clock.System.now() - kotlin.time.Instant.fromEpochMilliseconds(stat.modified / 1_000_000)
                // Storage that cannot say when a file changed has no git running beside it: one left there is from a run
                // that did not finish.
                if (stat.modified != 0L && age < 12.hours) unwritable(path, "git's gc, or kgit's housekeeping, is running in this repository")
            }
            output.write("0 kgit\n".encodeToByteArray())
            output.close()
            storage.move(lock, path)
            held = true
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                bestEffort { output.close() }
                bestEffort { storage.remove(lock) }
            }
            throw e
        }
    }

    suspend fun release() {
        if (held) bestEffort { storage.remove(path) }
        held = false
    }
}

/** Writes in pieces of 64 KiB to [output], as a [ByteSink]. */
internal class BufferedSink(private val output: com.oddlyclever.kgit.GitOutput) : ByteSink {
    private val buffer = ByteArray(64 * 1024)
    private var size = 0

    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
        var at = from
        while (at < to) {
            if (size == buffer.size) flush()
            val take = minOf(buffer.size - size, to - at)
            bytes.copyInto(buffer, size, at, at + take)
            size += take
            at += take
        }
    }

    suspend fun flush() {
        if (size > 0) output.write(buffer, 0, size)
        size = 0
    }
}

/** Writes the index git writes for a pack, version 2: each object's id, checksum and place, in order of id. */
internal suspend fun writeIndex(placed: List<Triple<ObjectId, Long, Int>>, packChecksum: ObjectId, sink: ByteSink) {
    val sorted = placed.sortedBy { it.first }
    for (i in 1 until sorted.size) if (sorted[i - 1].first == sorted[i].first) damaged("A pack holds object ${sorted[i].first} twice")
    val sha1 = Sha1()
    suspend fun out(bytes: ByteArray) {
        sha1.update(bytes)
        sink.write(bytes, 0, bytes.size)
    }
    out(bigEndian(0xff744f63.toInt()) + bigEndian(2))
    var at = 0
    for (first in 0 until 256) {
        while (at < sorted.size && (sorted[at].first.toByteArray()[0].toInt() and 0xff) <= first) at++
        out(bigEndian(at))
    }
    for ((id, _, _) in sorted) out(id.toByteArray())
    for ((_, _, crc) in sorted) out(bigEndian(crc))
    var large = 0
    for ((_, offset, _) in sorted) out(bigEndian(if (offset < BEYOND) offset.toInt() else (BEYOND + large++).toInt()))
    for ((_, offset, _) in sorted) if (offset >= BEYOND) out(bigEndian((offset ushr 32).toInt()) + bigEndian(offset.toInt()))
    out(packChecksum.toByteArray())
    val own = sha1.digest()
    sink.write(own, 0, own.size)
}

private const val BEYOND = 0x80000000L
