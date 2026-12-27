package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Attributes
import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.RefNames
import com.oddlyclever.kgit.internal.SparseRules
import com.oddlyclever.kgit.internal.bestEffort
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.removeFromWorkTree
import com.oddlyclever.kgit.internal.replace
import com.oddlyclever.kgit.internal.writeReference
import com.oddlyclever.kgit.internal.writeSymbolic
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Puts files in the working tree: a branch, a tag or a commit checked out, or single files restored. See
 * [Repository.checkout].
 *
 * ```kotlin
 * repository.checkout.switchTo("main")                  // a branch: HEAD leads to it
 * repository.checkout.switchTo("v1.0")                  // a tag or a commit: HEAD is detached there
 * repository.checkout.restore("notes/today.md")         // the file as it is staged
 * ```
 *
 * Work that is not committed is never lost unless asked: a change in the way, or a file git does not track where one
 * has to be written, is a [GitFailure.Conflict] naming the paths, and nothing is changed. Files are written as git
 * writes them, line endings by `core.autocrlf`, `core.eol` and `.gitattributes`, executable where `core.filemode`
 * allows and the storage can, and symbolic links where `core.symlinks` allows and the storage can; a link the storage
 * cannot make is a file holding its target, as git writes it on such systems.
 */
class Checkout internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val workTree: String?,
    private val config: Config,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val index: Index,
    private val recording: Recording,
    private val resolve: suspend (String) -> ObjectId,
) {
    /** Updates the submodules after a switch, when [recurseSubmodules] or `submodule.recurse` asks; set by the repository. */
    internal var recurse: (suspend (Boolean?) -> Unit)? = null

    /**
     * Checks out [target], as `git checkout` does, and returns where `HEAD` is now.
     *
     * [target] is a branch, which `HEAD` then leads to; a remote branch, `origin/topic`, or the name of one only a single
     * remote has, `topic`, which makes a branch of that name to follow it, as `git switch` does; or a tag or a commit,
     * by name, id or anything else [Repository.resolve] reads, such as `main~2`, which leaves `HEAD` detached there.
     *
     * The files that differ between the commit checked out and [target] are written, removed or left as they are, and
     * the index follows. A change that is not committed, to a file [target] does not change, is carried across; one to
     * a file it does change is a conflict. So is a file git does not track where [target] has one, unless it is ignored
     * or already holds what [target] has, and a directory holding such files where [target] has a file.
     *
     * In a partial clone, the files that have to be written are fetched first, in one request.
     *
     * In a sparse checkout, see [Repository.sparseCheckout], a file the patterns leave out is not written: it is recorded
     * skip-worktree, and an untracked file there is no conflict, as git leaves it.
     *
     * A submodule's folder is left as it is, whatever is checked out in it: [target]'s commit for it is recorded in the
     * index, and [Submodules.update] checks that out, as git leaves it to `git submodule update`.
     *
     * The switch is recorded in `HEAD`'s reflog as git records it, `checkout: moving from main to topic`, with the
     * branch left or, from a detached `HEAD`, its whole id, and [target] as it was given; a branch made to follow a
     * remote one gets `branch: Created from refs/remotes/origin/topic` in its own. So `@{-1}` in
     * [Repository.resolve], and `git checkout -`, go back to where this switch came from.
     *
     * @param discardChanges whether to throw away changes, conflicts and untracked files in the way, as
     *   `git checkout --force` does. What is not in the way is left alone.
     * @param person who to record in the reflogs: `user.name` and `user.email` from the configuration unless given.
     *   With neither, the switch is made and nothing is recorded.
     * @param recurseSubmodules whether to update each active submodule to the commit [target] records for it, as
     *   `git checkout --recurse-submodules` does; `submodule.recurse` unless given, false unless set. A submodule with
     *   changes the update would lose stops it with [GitFailure.Conflict], after the switch itself.
     * @throws GitException [GitFailure.Conflict] naming the paths, with nothing changed; [GitFailure.NotFound] when
     *   there is no such branch, tag or commit; [GitFailure.Ambiguous] when the name could be a branch of more than one
     *   remote; [GitFailure.Unsupported] in a bare repository; [GitFailure.Refused] for a path git would not write, such
     *   as one through a symbolic link; and the failures of reading the repository and the index.
     */
    suspend fun switchTo(target: String, discardChanges: Boolean = false, person: Person? = null, recurseSubmodules: Boolean? = null): Head = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to check out into")
        index.writing.withLock {
            val (commit, branch, follow) = where(target)
            val left = references.head()
            update(tree, "Checking out $target", commit, discardChanges) { writable ->
                moveHead(writable, commit, branch, follow)
                record(left, commit, target, branch, follow, person)
            }
        }
        recurse?.invoke(recurseSubmodules)
        references.head()
    }

    /**
     * Makes the working tree and the index hold [commit] in place of what `HEAD` has, as [switchTo] does, then calls
     * [after] to move what has to move. The caller holds the index's lock. [doing] says what would lose work, in a refusal.
     */
    internal suspend fun update(tree: String, doing: String, commit: ObjectId, discardChanges: Boolean, after: suspend (WritableGitStorage) -> Unit) =
        update(tree, doing, commit, discardChanges, emptySet(), checkOnly = false, after)

    /**
     * Refuses, as [update] would, if making the working tree and the index hold [commit] would lose work, once each of
     * [atHead] is put back to what `HEAD` has, as an abort puts back what it touched; writes nothing. The caller holds
     * the index's lock.
     */
    internal suspend fun refuseLosingWork(tree: String, doing: String, commit: ObjectId, atHead: Set<String>) =
        update(tree, doing, commit, false, atHead, checkOnly = true) {}

    private suspend fun update(
        tree: String,
        doing: String,
        commit: ObjectId,
        discardChanges: Boolean,
        atHead: Set<String>,
        checkOnly: Boolean,
        after: suspend (WritableGitStorage) -> Unit,
    ) {
        val before = index.read()
        val fresh = !index.exists()
        if (!discardChanges) {
            val conflicted = before.entries.filter { it.stage != 0 && it.pathText !in atHead }.map { it.pathText }.distinct()
            if (conflicted.isNotEmpty()) conflict("These have conflicts that are not resolved: ${conflicted.joinToString(", ")}")
        }
        val from = if (fresh) emptyMap() else index.headFiles()
        val to = index.filesOf(commit)
        val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
        val rules = index.rules(tree, StatusOptions())
        val stamp = storage.stat("$gitDirectory/index")?.modified ?: 0
        // A sparse checkout leaves what its patterns do not keep out of the working tree, skip-worktree in the index.
        val sparse = index.sparseRules()
        fun outside(path: String) = sparse != null && !sparse.includes(path)

        val removals = ArrayList<String>()
        val writes = ArrayList<String>()
        val conflicts = ArrayList<String>()
        for (path in (from.keys + to.keys + entries.keys).sorted()) {
            val h = from[path]
            val t = to[path]
            val i = entries[path]
            if (discardChanges) {
                if (t == null) {
                    // What neither commit has, but is staged, stays staged, as git leaves it.
                    if (h != null) removals += path
                } else if (i == null || i.fileMode != t.first || i.id != t.second || !rules.statClean(path, i, stamp)) {
                    writes += path
                }
                continue
            }
            if (h == t) continue
            if (path in atHead) {
                // Put back to what HEAD has first, so nothing there is lost by moving on.
                if (t == null) removals += path else writes += path
                continue
            }
            val staged = i?.let { it.fileMode to it.id }
            when {
                staged == t -> {}
                staged == h && (i == null || rules.compare(path, i, stamp) == Change.Unchanged) -> {
                    if (t == null) removals += path else writes += path
                }
                staged == null && h == null -> writes += path
                else -> conflicts += path
            }
        }
        // A file not tracked where one has to be written, unless it is ignored or holds that already.
        if (!discardChanges) {
            for (path in writes) {
                if (entries[path] != null || path in atHead || outside(path)) continue
                val at = location(tree, path)
                when (storage.stat(at)?.kind) {
                    null -> {}
                    StorageKind.Directory -> if (holdsWork(tree, path, entries, rules)) conflicts += path
                    else -> if (!rules.ignoredPath(path) && !sameAs(rules, tree, path, to.getValue(path))) conflicts += path
                }
                // Or a file where a directory has to be.
                var parent = Paths.parent("/$path")?.removePrefix("/").orEmpty()
                while (parent.isNotEmpty()) {
                    val kind = storage.stat(location(tree, parent))?.kind
                    // A symbolic link there, even an ignored one, could lead the file anywhere.
                    if (kind == StorageKind.SymbolicLink && parent !in removals) conflicts += parent
                    if (kind == StorageKind.File && entries[parent] == null && parent !in removals && !rules.ignoredPath(parent)) conflicts += parent
                    parent = Paths.parent("/$parent")?.removePrefix("/").orEmpty()
                }
            }
        }
        if (conflicts.isNotEmpty()) {
            conflict("$doing would lose work that is not committed, in: ${conflicts.distinct().sorted().joinToString(", ")}")
        }
        if (checkOnly) return

        // What a sparse checkout leaves out is recorded, skip-worktree, and not written.
        val (skipped, writing) = writes.partition(::outside)
        // In a partial clone, what is to be written comes in one request, before anything changes.
        objects.prefetch(writing.mapNotNull { to[it]?.takeIf { (mode, _) -> mode != FileMode.Submodule }?.second })
        foretell(rules, tree, writing, to, removals)
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        for (path in removals) {
            if (entries[path]?.skipWorktree != true) writable.removeFromWorkTree(location(tree, path))
            entries.remove(path)
            pruneEmpty(writable, tree, path)
        }
        for (path in skipped) {
            // The file the commit left, unchanged as was checked, goes with it.
            if (entries[path]?.skipWorktree == false && storage.stat(location(tree, path)) != null) {
                writable.removeFromWorkTree(location(tree, path))
                pruneEmpty(writable, tree, path)
            }
            val (mode, id) = to.getValue(path)
            entries[path] = RawEntry(path.encodeToByteArray(), RawEntry.modeOf(mode), id, 0, skipWorktree = true)
        }
        writeAll(writable, rules, tree, writing, to, entries)
        sparsen(writable, rules, tree, entries, stamp, sparse)

        val written = IndexFile(before.version, entries.values.sortedWith(RawEntry.order))
        index.write(written)
        after(writable)
    }

    /**
     * Restores [paths] in the working tree, as `git restore` does: from the index, or with [from] given, the index and
     * the working tree both from that commit, as `git restore --staged --worktree --source` does. A directory restores
     * everything in it. Changes there are lost: that is what restoring is for.
     *
     * @throws GitException [GitFailure.NotFound] for a path that is in neither the index nor [from]; and the failures
     *   of [switchTo] but for conflicts.
     */
    suspend fun restore(vararg paths: String, from: ObjectId? = null) = restore(paths.toList(), from)

    /** Restores [paths]; see the other [restore]. */
    suspend fun restore(paths: List<String>, from: ObjectId? = null): Unit = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to restore into")
        index.writing.withLock {
            val before = index.read()
            val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
            val rules = index.rules(tree, StatusOptions())
            val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
            val source: Map<String, Pair<FileMode, ObjectId>> = if (from != null) index.filesOf(from) else entries.mapValues { it.value.fileMode to it.value.id }
            val writes = ArrayList<String>()
            val gone = ArrayList<String>()
            for (raw in paths) {
                val wanted = index.normal(raw)
                fun under(path: String) = wanted.isEmpty() || path == wanted || path.startsWith("$wanted/")
                val matched = source.keys.filter(::under)
                val stale = if (from != null) entries.keys.filter { under(it) && it !in source } else emptyList()
                if (matched.isEmpty() && stale.isEmpty()) notFound("$wanted is not ${if (from != null) "in $from" else "in the index"}")
                gone += stale
                writes += matched
            }
            objects.prefetch(writes.mapNotNull { source[it]?.takeIf { (mode, _) -> mode != FileMode.Submodule }?.second })
            foretell(rules, tree, writes.distinct(), source, gone)
            for (path in gone.distinct()) {
                writable.removeFromWorkTree(location(tree, path))
                entries.remove(path)
                pruneEmpty(writable, tree, path)
            }
            writeAll(writable, rules, tree, writes.distinct(), source, entries)
            // A conflict at a path restored is resolved by it; any other stays.
            val restored = writes.toSet()
            val conflicts = before.entries.filter { it.stage != 0 && it.pathText !in restored && it.pathText !in entries }
            index.write(IndexFile(before.version, (entries.values + conflicts).sortedWith(RawEntry.order)))
        }
    }

    /** What [target] names: the commit, the branch HEAD is to lead to if any, and the remote branch a new one follows. */
    private suspend fun where(target: String): Triple<ObjectId, String?, String?> {
        val local = "refs/heads/$target"
        if (RefNames.isWellFormed(local)) references.find(local)?.takeIf { it.name == local }?.let { return Triple(objects.commit(it.id).id, local, null) }
        // origin/topic, or topic where one remote alone has it: a branch to follow it.
        val remotes = references.all().map { it.name }.filter { it.startsWith("refs/remotes/") && !it.endsWith("/HEAD") }
        val explicit = remotes.firstOrNull { it == "refs/remotes/$target" }
        val guessed = remotes.filter { it.substringAfter("refs/remotes/").substringAfter('/') == target }
        val remote = explicit ?: when (guessed.size) {
            0 -> null
            1 -> guessed.single()
            else -> throw GitException(GitFailure.Ambiguous, "$target is a branch of more than one remote: ${guessed.joinToString(", ")}")
        }
        if (remote != null) {
            val name = remote.removePrefix("refs/remotes/").substringAfter('/')
            val existing = references.find("refs/heads/$name")?.takeIf { it.name == "refs/heads/$name" }
            if (existing == null) return Triple(objects.commit(references.find(remote)!!.id).id, "refs/heads/$name", remote)
        }
        return Triple(objects.commit(resolve(target)).id, null, null)
    }

    /** Records a switch from [left] to [commit] in the reflogs, as git does, when there is someone to record. */
    private suspend fun record(left: Head, commit: ObjectId, target: String, branch: String?, follow: String?, person: Person?) {
        val who = person ?: recording.configuredPerson() ?: return
        val updates = recording.updates()
        if (branch != null && follow != null) updates.log(branch, null, commit, who, "branch: Created from $follow")
        val (from, old) = when (left) {
            is Head.Branch -> left.shortName to left.id
            is Head.Unborn -> left.shortName to null
            is Head.Detached -> left.id.toString() to left.id
        }
        updates.log("HEAD", old, commit, who, "checkout: moving from $from to $target")
    }

    private suspend fun moveHead(writable: WritableGitStorage, commit: ObjectId, branch: String?, follow: String?) {
        if (branch != null && follow != null) {
            writable.writeReference(commonDirectory, branch, commit)
            val remote = follow.removePrefix("refs/remotes/").substringBefore('/')
            val name = branch.removePrefix("refs/heads/")
            val text = storage.readWhole("$commonDirectory/config", limits)?.decodeToString().orEmpty()
            val added = "[branch \"$name\"]\n\tremote = $remote\n\tmerge = refs/heads/${follow.removePrefix("refs/remotes/$remote/")}\n"
            writable.replace("$commonDirectory/config", (text + (if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + added).encodeToByteArray())
        }
        if (branch != null) writable.writeSymbolic(gitDirectory, "HEAD", branch)
        else writable.replace("$gitDirectory/HEAD", "$commit\n".encodeToByteArray())
    }

    /** Writes each of [paths] from [source], `.gitattributes` first so that the rest are written by them, into [entries]. */
    /**
     * Applies the sparse checkout's patterns, [sparse] or the repository's own, to the merged [entries] and the working
     * tree, as git does after it updates the index: a file the patterns keep that is skip-worktree is written, unless an
     * untracked file there differs; one they leave out goes, unless it has changes, and is marked skip-worktree. Returns
     * the paths left as they were, as git warns of them. Nothing happens where there is no sparse checkout.
     */
    internal suspend fun sparsen(
        writable: WritableGitStorage,
        rules: TreeRules,
        tree: String,
        entries: MutableMap<String, RawEntry>,
        stamp: Long? = null,
        sparse: SparseRules? = null,
    ): List<String> {
        val patterns = sparse ?: index.sparseRules() ?: return emptyList()
        val since = stamp ?: storage.stat("$gitDirectory/index")?.modified ?: 0
        val left = ArrayList<String>()
        val wanted = ArrayList<String>()
        for ((path, entry) in entries.entries.sortedBy { it.key }) {
            if (entry.stage != 0) continue
            val keep = patterns.includes(path)
            if (keep && entry.skipWorktree) {
                val there = storage.stat(location(tree, path))
                if (there == null || sameAs(rules, tree, path, entry.fileMode to entry.id)) wanted += path else left += path
            } else if (!keep && !entry.skipWorktree) {
                val at = location(tree, path)
                if (storage.stat(at) != null) {
                    if (entry.intentToAdd || rules.compare(path, entry, since) != Change.Unchanged) {
                        left += path
                        continue
                    }
                    if (entry.fileMode == FileMode.Submodule) {
                        // A submodule's folder goes only while nothing is checked out in it.
                        if (storage.list(at).isNotEmpty()) {
                            left += path
                            continue
                        }
                        writable.remove(at)
                    } else {
                        writable.removeFromWorkTree(at)
                    }
                    pruneEmpty(writable, tree, path)
                }
                entries[path] = entry.copy(skipWorktree = true, stat = null)
            }
        }
        if (wanted.isNotEmpty()) {
            val source = wanted.associateWith { entries.getValue(it).let { e -> e.fileMode to e.id } }
            objects.prefetch(source.values.filter { it.first != FileMode.Submodule }.map { it.second })
            foretell(rules, tree, wanted, source)
            writeAll(writable, rules, tree, wanted, source, entries)
        }
        return left
    }

    /**
     * Tells the filters the application gave which files under each are about to be written: [paths], from [source], once
     * [removed] are gone. To be called before anything changes, since a filter may take long, fail or be cancelled.
     */
    internal suspend fun foretell(
        rules: TreeRules,
        tree: String,
        paths: Collection<String>,
        source: Map<String, Pair<FileMode, ObjectId>>,
        removed: Collection<String> = emptyList(),
    ) {
        if (index.filters.isEmpty() || paths.isEmpty()) return
        val gone = removed.toSet()
        suspend fun contents(id: ObjectId, path: String) = (objects.read(id) as? Blob)?.bytes ?: damaged("$id, at $path, is not a file's contents")
        suspend fun coming(path: String): ByteArray? = source[path]?.takeIf { it.first.isRegular() }?.let { contents(it.second, path) }
        val attributes = Attributes(
            storage, tree, commonDirectory, limits, index.currentConfig().boolean("core.ignorecase") ?: false,
            // One about to go counts for nothing, as an empty one does.
            coming = { path -> coming(path) ?: if (path in gone) ByteArray(0) else null },
        )
        val files = LinkedHashMap<GitFilter, ArrayList<FilteredFile>>()
        for (path in paths) {
            val (_, id) = source[path]?.takeIf { it.first.isRegular() } ?: continue
            val filter = rules.givenFilter(path, attributes) ?: continue
            files.getOrPut(filter) { ArrayList() } += FilteredFile(path) { contents(id, path) }
        }
        val repository = index.filtered()
        for ((filter, under) in files) filter.beforeCheckout(repository, FilteredCheckout(under) { path -> coming(path) ?: if (path in gone) null else repository.read(path) })
    }

    private fun FileMode.isRegular() = this != FileMode.Submodule && this != FileMode.SymbolicLink && this != FileMode.Directory

    internal suspend fun writeAll(
        writable: WritableGitStorage,
        rules: TreeRules,
        tree: String,
        paths: List<String>,
        source: Map<String, Pair<FileMode, ObjectId>>,
        entries: MutableMap<String, RawEntry>,
    ) {
        val (attributes, rest) = paths.partition { it == ".gitattributes" || it.endsWith("/.gitattributes") }
        for (path in attributes) write(writable, rules, tree, path, source.getValue(path), entries)
        if (attributes.isNotEmpty()) rules.attributes = Attributes(storage, tree, commonDirectory, limits, index.currentConfig().boolean("core.ignorecase") ?: false)
        for (path in rest) write(writable, rules, tree, path, source.getValue(path), entries)
    }

    private suspend fun write(
        writable: WritableGitStorage,
        rules: TreeRules,
        tree: String,
        path: String,
        file: Pair<FileMode, ObjectId>,
        entries: MutableMap<String, RawEntry>,
    ) {
        val (mode, id) = file
        val at = location(tree, path)
        Paths.parent(at)?.let { directory ->
            // A file or a symbolic link where a directory has to be goes, the link and never what it leads to: the
            // file is never written through one. What may be lost there was checked before.
            var up = directory
            val made = ArrayList<String>()
            while (up.length > tree.length && storage.stat(up)?.kind != StorageKind.Directory) {
                made += up
                up = Paths.parent(up) ?: break
            }
            for (d in made.reversed()) if (storage.stat(d) != null) writable.remove(d)
            writable.makeDirectory(directory)
        }
        val raw = RawEntry(path.encodeToByteArray(), RawEntry.modeOf(mode), id, 0)
        if (mode == FileMode.Submodule) {
            // A folder there stays as it is, a submodule checked out in it and all, as git leaves it: what is checked
            // out in a submodule is for updating it to change.
            if (storage.stat(at)?.kind != StorageKind.Directory) {
                if (storage.stat(at) != null) writable.remove(at)
                writable.makeDirectory(at)
            }
            entries[path] = raw
            return
        }
        if (storage.stat(at)?.kind == StorageKind.Directory) writable.removeFromWorkTree(at)
        val stored = (objects.read(id) as? Blob)?.bytes ?: damaged("$id, at $path, is not a file's contents")
        if (mode == FileMode.SymbolicLink && rules.symlinks) {
            if (storage.stat(at) != null) writable.remove(at)
            if (writable.makeLink(at, stored.decodeToString())) {
                val stat = storage.stat(at) ?: unwritable(at, "the link was made and is not there")
                entries[path] = stamped(raw, stat, stored.size)
                return
            }
            // The storage holds no links: recorded as git records it, so that the file written is taken for the link.
            noLinks(writable)
            rules.symlinks = false
        }
        put(writable, rules, tree, path, stored, mode)
        val stat = storage.stat(at) ?: unwritable(at, "it was written and is not there")
        entries[path] = stamped(raw, stat, stored.size)
    }

    /**
     * Writes the file at [path] in the working tree from [stored], what the repository stores for it, its line endings
     * converted and its filter's work done, in place of what is there. The directory it goes in is there.
     */
    internal suspend fun put(writable: WritableGitStorage, rules: TreeRules, tree: String, path: String, stored: ByteArray, mode: FileMode) {
        val at = location(tree, path)
        val contents = if (mode == FileMode.SymbolicLink) stored else rules.smudge(path, stored)
        val filter = if (mode == FileMode.SymbolicLink) null else rules.givenFilter(path)
        val temporary = "${Paths.parent(at)}/.kgit-${Random.nextLong().toULong().toString(16)}"
        var output = writable.create(temporary)
        try {
            if (filter == null) {
                output.write(contents)
            } else if (!rules.fill(filter, path, contents, output)) {
                // What the filter wrote before it gave up goes.
                output.close()
                writable.remove(temporary)
                output = writable.create(temporary)
                output.write(contents)
            }
            output.close()
            if (mode == FileMode.Executable && rules.fileMode) writable.setExecutable(temporary, true)
            if (storage.stat(at)?.kind == StorageKind.SymbolicLink) writable.remove(at)
            writable.move(temporary, at)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                bestEffort { output.close() }
                bestEffort { writable.remove(temporary) }
            }
            throw e
        }
    }

    /** Records `core.symlinks` false, as git does where it finds it cannot make a link. */
    private suspend fun noLinks(writable: WritableGitStorage) {
        if (index.currentConfig().boolean("core.symlinks") == false) return
        val text = storage.readWhole("$commonDirectory/config", limits)?.decodeToString().orEmpty()
        writable.replace("$commonDirectory/config", (text + (if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + "[core]\n\tsymlinks = false\n").encodeToByteArray())
    }

    /** Removes the directories [path] was in that are left empty, as git does. */
    internal suspend fun pruneEmpty(writable: WritableGitStorage, tree: String, path: String) {
        var parent = path.substringBeforeLast('/', "")
        while (parent.isNotEmpty()) {
            val at = location(tree, parent)
            if (storage.stat(at)?.kind != StorageKind.Directory || storage.list(at).isNotEmpty()) return
            writable.remove(at)
            parent = parent.substringBeforeLast('/', "")
        }
    }

    /** Whether the directory at [path] holds anything that checking out over it would lose. */
    internal suspend fun holdsWork(tree: String, path: String, entries: Map<String, RawEntry>, rules: TreeRules): Boolean {
        val untracked = ArrayList<String>()
        rules.walk(path, entries.keys.sorted(), untracked, ArrayList(), insideIgnored = false)
        if (untracked.isNotEmpty()) return true
        return entries.values.any { (it.pathText.startsWith("$path/")) && rules.compare(it.pathText, it, 0) != Change.Unchanged }
    }

    /** Whether the untracked file at [path] already holds what [file] has. */
    internal suspend fun sameAs(rules: TreeRules, tree: String, path: String, file: Pair<FileMode, ObjectId>): Boolean {
        val stat = storage.stat(location(tree, path)) ?: return false
        val probe = RawEntry(path.encodeToByteArray(), RawEntry.modeOf(file.first), file.second, 0)
        return rules.compare(path, probe, 0) == Change.Unchanged && stat.kind != StorageKind.Directory
    }
}
