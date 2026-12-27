package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Attributes
import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.Ignores
import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.LfsPointer
import com.oddlyclever.kgit.internal.LineEndings
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.SparseIndex
import com.oddlyclever.kgit.internal.SparseRules
import com.oddlyclever.kgit.internal.SplitLink
import com.oddlyclever.kgit.internal.Storing
import com.oddlyclever.kgit.internal.UnrunFilters
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The index, git's staging area: what the next commit will hold, and what was last seen of each file checked out. See
 * [Repository.index].
 *
 * ```kotlin
 * val status = repository.index.status()
 * status.files.forEach { println("${it.staged} ${it.unstaged} ${it.path}") }
 * repository.index.stage("notes/today.md")
 * ```
 *
 * kgit reads and writes git's own `index` file, versions 2, 3 and 4, under git's lock, so git and kgit agree about the
 * same folder. Paths are from the top of the working tree, with `/` between their parts.
 *
 * A split index (`core.splitIndex`) and a sparse index (`index.sparse`) are read whole, and written again as git would
 * write them: split where `core.splitIndex` says so, or where it says nothing and the index was split already; sparse
 * where `index.sparse` is set in a sparse checkout in cone mode, and the index is not split, as git does. Every entry is
 * given whole either way: a directory a sparse index keeps as one entry is given as the files in it, each skip-worktree.
 */
class Index internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val workTree: String?,
    private val config: Config,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
) {
    internal val writing = Mutex()
    private val path get() = "$gitDirectory/index"

    /** What git is told to ignore of the submodule at a path: `all`, `dirty`, `untracked` or `none`; null when nothing says. */
    internal var submoduleIgnore: (suspend (String) -> String?)? = null

    /** What the application gave to do filters' work, by name; see [GitFilter]. */
    internal var filters: Map<String, GitFilter> = emptyMap()

    /** How the filters reach servers; the repository's. */
    internal var network: GitNetwork? = null

    /** The filters whose files are stored as they are; see [Repository.skippedFilters]. */
    internal var skippedFilters: Set<String> = emptySet()

    /** Whether there is an index file at all: a clone made without checking out has none. */
    internal suspend fun exists(): Boolean = storage.stat(path) != null

    /**
     * Every entry, in git's order. A path with a conflict has an entry for each side, at stages 1 to 3, in place of one
     * at stage 0.
     *
     * @throws GitException [GitFailure.Damaged] for an index git would not read, or a split one whose shared index is
     *   gone; and [GitFailure.Unsupported] for one that holds something kgit does not know.
     */
    suspend fun entries(): List<IndexEntry> = read().entries.map { IndexEntry(it) }

    /**
     * What has changed: what is staged, what is changed in the working tree but not staged, and the files git does not
     * track, as `git status` says it, with renames not looked for.
     *
     * Each file is compared as git compares it. One whose size and times are what the index recorded is taken to be
     * unchanged without being read, unless it changed in the same moment the index was written, when it is read to be
     * sure. Otherwise its contents are read and stored as git would store them, line endings converted by
     * `core.autocrlf` and `.gitattributes`, and compared. The executable bit counts unless `core.filemode` is false, and
     * a symbolic link is a link unless `core.symlinks` is false. A file under a filter is compared as the [GitFilter]
     * given for it would store it; where none was given, a file the filter filled in shows as modified once it is read.
     *
     * A file marked skip-worktree, as a sparse checkout leaves what its patterns do not keep, is taken to be what the
     * index says, and is never reported as deleted.
     *
     * A submodule checked out is looked into, as git looks: it is changed when another commit is checked out in it, or
     * it has changes or untracked files of its own, and [FileStatus.submodule] says which, as far as its
     * `submodule.<name>.ignore` setting, or else `diff.ignoreSubmodules`, lets them count. One not checked out is not.
     *
     * @throws GitException [GitFailure.Unsupported] in a bare repository, which has no files to compare, and the failures
     *   of [entries].
     */
    suspend fun status(options: StatusOptions = StatusOptions()): Status = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no status")
        val index = read()
        val stamp = storage.stat(path)?.modified ?: 0
        val head = headFiles()
        val stage0 = HashMap<String, RawEntry>()
        val conflicted = HashSet<String>()
        for (entry in index.entries) if (entry.stage == 0) stage0[entry.pathText] = entry else conflicted += entry.pathText
        val rules = rules(tree, options, index.entries)

        val changes = HashMap<String, Pair<Change, Change>>()
        fun note(path: String, staged: Change? = null, unstaged: Change? = null) {
            val (s, u) = changes[path] ?: (Change.Unchanged to Change.Unchanged)
            changes[path] = (staged ?: s) to (unstaged ?: u)
        }
        // What is staged: the index against HEAD.
        for ((path, entry) in stage0) {
            if (entry.intentToAdd) continue
            val before = head[path]
            when {
                before == null -> note(path, staged = Change.Added)
                before.first.kind() != entry.fileMode.kind() -> note(path, staged = Change.TypeChanged)
                before.second != entry.id || before.first != entry.fileMode -> note(path, staged = Change.Modified)
            }
        }
        for (path in head.keys) if (path !in stage0 && path !in conflicted) note(path, staged = Change.Removed)
        // What is changed and not staged: the working tree against the index.
        val submodules = HashMap<String, SubmoduleChanges>()
        for ((path, entry) in stage0) {
            if (entry.skipWorktree || entry.assumeValid) continue
            if (entry.fileMode == FileMode.Submodule) {
                val change = rules.compare(path, entry, stamp)
                if (change != Change.Unchanged) {
                    note(path, unstaged = change)
                } else {
                    val inside = submoduleChanges(tree, path, entry.id)
                    if (inside != null && inside.changed) {
                        note(path, unstaged = Change.Modified)
                        submodules[path] = inside
                    }
                }
                continue
            }
            when (val change = rules.compare(path, entry, stamp)) {
                Change.Unchanged -> if (entry.intentToAdd) note(path, unstaged = Change.Added)
                else -> note(path, unstaged = if (entry.intentToAdd && change != Change.Removed) Change.Added else change)
            }
        }
        val files = changes.entries.filter { it.value.first != Change.Unchanged || it.value.second != Change.Unchanged }
            .sortedBy { it.key }.map { FileStatus(it.key, it.value.first, it.value.second, submodules[it.key]) }

        val untracked = ArrayList<String>()
        val ignored = ArrayList<String>()
        if (options.untracked || options.ignored) {
            rules.walk("", index.entries.map { it.pathText }.distinct().sorted(), untracked, ignored, false)
        }
        Status(files, conflicted.sorted(), if (options.untracked) untracked.sorted() else emptyList(), if (options.ignored) ignored.sorted() else emptyList())
    }

    /**
     * Stages [paths] as `git add --all` does: each file's contents as they are now, a file that is gone as removed, and
     * for a directory everything in it that is not ignored. A conflict at a path staged is resolved by what is there. A
     * file a sparse checkout leaves out of the working tree stays as it is staged.
     * The index is written once.
     *
     * A file that `.gitattributes` puts under a filter, `filter=lfs` for Git LFS among them, is stored as the [GitFilter]
     * given for it has it. With none given, it is refused when it is new or changed: git runs a program to turn it into
     * what is stored, and kgit, which runs none, would store the large file
     * where a pointer belongs, or the secret where its encrypted form does. Nothing is staged then, and the message names
     * every such file. One that has not changed stays as it is staged, and an LFS pointer is stored, as LFS stores it.
     * [Repository.skippedFilters] names the filters to do without.
     *
     * @throws GitException [GitFailure.Refused] for a path that is ignored, as git refuses unless forced, or that names
     *   nothing tracked or present; [GitFailure.Unsupported] in a bare repository, or for a file under a filter; and the
     *   failures of [entries].
     */
    suspend fun stage(vararg paths: String) = stage(paths.toList())

    /** Stages [paths]; see the other [stage]. */
    suspend fun stage(paths: List<String>): Unit = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to stage from")
        writing.withLock {
            val index = read()
            val entries = index.entries.associateByTo(LinkedHashMap()) { it.pathText to it.stage }
            val rules = rules(tree, StatusOptions(), index.entries)
            val chosen = LinkedHashSet<String>()
            for (raw in paths) {
                val wanted = normal(raw)
                val tracked = entries.keys.map { it.first }.filter { it.isUnder(wanted) }.toSet()
                val present = ArrayList<String>()
                val ignoredHere = ArrayList<String>()
                when (storage.stat(location(tree, wanted))?.kind) {
                    StorageKind.Directory -> if (wanted.isEmpty() || rules.repositoryAt(wanted) == null) {
                        // Every file below that git does not track and does not ignore; a repository there as itself.
                        rules.walk(wanted, entries.keys.map { it.first }.distinct().sorted(), present, ignoredHere, rules.ignoredPath(wanted))
                    } else {
                        present += wanted
                    }
                    StorageKind.File, StorageKind.SymbolicLink -> {
                        if (wanted !in tracked && rules.ignoredPath(wanted)) refused("$wanted is ignored by .gitignore; git stages it only when forced")
                        present += wanted
                    }
                    else -> if (tracked.isEmpty()) refused("$wanted is neither tracked nor in the working tree")
                }
                chosen += tracked
                present.mapTo(chosen) { it.removeSuffix("/") }
            }
            // What a filter keeps from being stored is found before anything is.
            val stamp = storage.stat(path)?.modified ?: 0
            val asRecorded = HashSet<String>()
            val unrun = UnrunFilters()
            for (path in chosen) {
                val filter = rules.filterOf(path) ?: continue
                when (rules.storing(path, filter, entries[path to 0], stamp)) {
                    Storing.Contents -> {}
                    Storing.AsRecorded -> asRecorded += path
                    Storing.Refused -> unrun.add(path, filter)
                }
            }
            unrun.check("staged")
            for (path in chosen) {
                val stat = storage.stat(location(tree, path))
                val before = entries[path to 0]
                // Not there because a sparse checkout left it out, which is no removal.
                if (stat == null && before?.skipWorktree == true) continue
                // Every stage of a conflict goes, and stage 0 takes their place.
                for (stage in 0..3) entries.remove(path to stage)
                if (stat == null || stat.kind == StorageKind.Directory && rules.repositoryAt(path) == null) continue
                entries[path to 0] = if (path in asRecorded) rules.asRecorded(stat, before!!) else rules.entryFor(path, stat, before)
            }
            write(IndexFile(index.version, entries.values.sortedWith(RawEntry.order)))
        }
    }

    /**
     * The files staged that `.gitattributes` puts under the filter called [name], such as `lfs`, in order of path. A
     * link or a submodule is never under one.
     *
     * @throws GitException [GitFailure.Unsupported] in a bare repository, and the failures of [entries].
     */
    suspend fun underFilter(name: String): List<IndexEntry> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree, and so no .gitattributes there")
        val index = read()
        val rules = rules(tree, StatusOptions(), index.entries)
        index.entries.filter { it.stage == 0 && it.fileMode.kind() == 0 && rules.isUnder(name, it.pathText) }.map { IndexEntry(it) }
    }

    /**
     * Unstages [paths], as `git restore --staged` does: each goes back in the index to what `HEAD` has, or out of it
     * where `HEAD` has none. A directory unstages everything in it. The working tree is not touched.
     *
     * @throws GitException the failures of [entries], and those of reading `HEAD`.
     */
    suspend fun unstage(vararg paths: String) = unstage(paths.toList())

    /** Unstages [paths]; see the other [unstage]. */
    suspend fun unstage(paths: List<String>): Unit = withContext(Dispatchers.Default) {
        writing.withLock {
            val index = read()
            val head = headFiles()
            val entries = index.entries.associateByTo(LinkedHashMap()) { it.pathText to it.stage }
            for (raw in paths) {
                val wanted = normal(raw)
                val affected = (entries.keys.map { it.first } + head.keys).filter { it.isUnder(wanted) }.toSet()
                for (path in affected) {
                    val before = entries[path to 0]
                    entries.keys.filter { it.first == path }.forEach { entries.remove(it) }
                    val (mode, id) = head[path] ?: continue
                    // What was seen of the file stays where the staged version is the same, so it need not be read again.
                    val keep = before?.takeIf { it.id == id && it.fileMode == mode }
                    entries[path to 0] = RawEntry(path.encodeToByteArray(), RawEntry.modeOf(mode), id, 0).copy(stat = keep)
                }
            }
            write(IndexFile(index.version, entries.values.sortedWith(RawEntry.order)))
        }
    }

    /** The index whole: a split one put together, and a sparse one's directories given as the files in them. */
    internal suspend fun read(): IndexFile {
        val file = IndexFile.readWhole(storage, path, gitDirectory, limits) ?: return IndexFile(2, emptyList())
        if (file.entries.none { it.isSparseDirectory }) return file
        return IndexFile(file.version, SparseIndex.expand(file.entries, objects), file.extensionObjects)
    }

    /**
     * Writes [index], whose entries are whole, as git would write it now: split on top of a shared index, sparse, or
     * neither, as the repository's settings say.
     */
    internal suspend fun write(index: IndexFile) {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val settings = settings()
        val before = storage.readWhole(path, limits)?.let { runCatching { IndexFile.read(it, limits) }.getOrNull() }
        val wasSplit = before?.link?.standsAlone == false
        val split = settings.boolean("core.splitindex") ?: wasSplit
        if (split) {
            SparseIndex.writeSplit(writable, path, gitDirectory, limits, settings, index, before?.link)
            return
        }
        val rules = sparseRules(settings)
        val sparse = rules != null && rules.cone && settings.boolean("index.sparse") == true
        val entries = if (sparse) SparseIndex.collapse(index.entries, rules!!, objects) else index.entries
        writable.replace(path, IndexFile(index.version, entries, sparse = entries.any { it.isSparseDirectory }).write())
        // A split index no longer used leaves its shared index for git's expiry to take, as git leaves it.
    }

    /**
     * The repository's configuration as git reads it for this checkout: its own file, then, where
     * `extensions.worktreeConfig` is set, the checkout's `config.worktree` over it, where git keeps sparse checkout's
     * settings.
     */
    internal suspend fun settings(): Config {
        val common = storage.readWhole("$commonDirectory/config", limits)?.decodeToString()
        val base = common?.let { Config.read(it) } ?: config
        if (base.boolean("extensions.worktreeconfig") != true) return base
        val own = storage.readWhole("$gitDirectory/config.worktree", limits)?.decodeToString() ?: return base
        return Config.read((common ?: "") + "\n" + own)
    }

    /**
     * The sparse checkout's rules, from `info/sparse-checkout`, where `core.sparseCheckout` is set and there is a working
     * tree; null where there is no sparse checkout. With no pattern file everything is kept, as git keeps it.
     */
    internal suspend fun sparseRules(settings: Config? = null): SparseRules? {
        if (workTree == null) return null
        val config = settings ?: settings()
        if (config.boolean("core.sparsecheckout") != true) return null
        val text = storage.readWhole(sparseFile, limits)?.decodeToString() ?: return SparseRules.everything
        return SparseRules.read(text, config.boolean("core.sparsecheckoutcone") == true, config.boolean("core.ignorecase") ?: false)
    }

    /** Where git keeps this checkout's sparse checkout patterns. */
    internal val sparseFile get() = "$gitDirectory/info/sparse-checkout"

    /** Every file of `HEAD`'s tree, by path: its mode and id. Empty when the branch has no commit yet. */
    internal suspend fun headFiles(): Map<String, Pair<FileMode, ObjectId>> {
        val head = references.head()
        val id = when (head) {
            is Head.Branch -> head.id
            is Head.Detached -> head.id
            is Head.Unborn -> return emptyMap()
        }
        return filesOf(id)
    }

    /** Every file of [commit]'s tree, by path: its mode and id. */
    internal suspend fun filesOf(commit: ObjectId): Map<String, Pair<FileMode, ObjectId>> {
        val files = HashMap<String, Pair<FileMode, ObjectId>>()
        suspend fun walk(tree: Tree, prefix: String) {
            for (entry in tree.entries) {
                if (entry.mode == FileMode.Directory) walk(objects.tree(entry.id), "$prefix${entry.name}/")
                else files["$prefix${entry.name}"] = entry.mode to entry.id
            }
        }
        walk(objects.tree(objects.commit(commit).tree), "")
        return files
    }

    /**
     * What changed in the submodule checked out at [path], whose commit the index records as [recorded], as git's status
     * looks: null when none is checked out there, or everything of it is ignored.
     */
    internal suspend fun submoduleChanges(tree: String, path: String, recorded: ObjectId): SubmoduleChanges? {
        val at = location(tree, path)
        if (storage.stat("$at/.git") == null) return null
        val ignore = submoduleIgnore?.invoke(path) ?: currentConfig()["diff.ignoresubmodules"]
        if (ignore == "all") return null
        return try {
            val inner = Repository.open(at, storage, limits, filters = filters.values.toList())
            try {
                val head = when (val h = inner.references.head()) {
                    is Head.Branch -> h.id
                    is Head.Detached -> h.id
                    is Head.Unborn -> return null
                }
                var modified = false
                var untracked = false
                if (ignore != "dirty") {
                    val status = inner.index.status(StatusOptions(untracked = ignore != "untracked"))
                    modified = status.files.isNotEmpty() || status.conflicted.isNotEmpty()
                    untracked = status.untracked.isNotEmpty()
                }
                SubmoduleChanges(head, head != recorded, modified, untracked)
            } finally {
                inner.close()
            }
        } catch (_: GitException) {
            null
        }
    }

    /** The repository's configuration as it is now: checking out can change what it says of the storage. */
    internal suspend fun currentConfig(): Config =
        storage.readWhole("$commonDirectory/config", limits)?.let { Config.read(it.decodeToString()) } ?: config

    /**
     * The rules for comparing [tree] with the index. With [entries], the index's, a `.gitattributes` missing from the
     * working tree is read from the index, as git reads one whenever it looks at a file to store it.
     */
    internal suspend fun rules(tree: String, options: StatusOptions, entries: List<RawEntry>? = null): TreeRules {
        val config = currentConfig()
        val ignoreCase = config.boolean("core.ignorecase") ?: false
        return TreeRules(
            storage, tree, limits, objects,
            Ignores(storage, tree, commonDirectory, limits, ignoreCase, Ignores.outside(storage, options.excludesFile, limits)),
            Attributes(storage, tree, commonDirectory, limits, ignoreCase, entries?.let(::stagedAttributes)),
            LineEndings(config["core.autocrlf"], config["core.eol"]),
            fileMode = config.boolean("core.filemode") ?: true,
            symlinks = config.boolean("core.symlinks") ?: true,
            skippedFilters = skippedFilters,
            filters = filters,
            filtered = filtered(),
        )
    }

    /** What a filter is given to work with in this repository, reaching servers through [network]. */
    internal fun filtered(network: GitNetwork? = this.network): FilteredRepository = FilteredRepository(
        storage, commonDirectory, workTree, network, ::settings,
        head = { storage.readWhole("$gitDirectory/HEAD", limits)?.decodeToString()?.trim()?.takeIf { it.startsWith("ref: ") }?.removePrefix("ref: ")?.trim() },
        file = ::anywhere,
    )

    /** The file at [path] in the working tree, or else staged, or else in `HEAD`. */
    private suspend fun anywhere(path: String): ByteArray? {
        val at = normal(path)
        workTree?.let { tree -> if (storage.stat(location(tree, at))?.kind == StorageKind.File) storage.readWhole(location(tree, at), limits)?.let { return it } }
        val staged = if (workTree == null) null else read().entries.firstOrNull { it.stage == 0 && it.pathText == at && !it.intentToAdd }?.let { it.fileMode to it.id }
        val (mode, id) = staged ?: headFiles()[at] ?: return null
        return if (mode.kind() == 0) (objects.read(id) as? Blob)?.bytes else null
    }

    /** Reads the `.gitattributes` staged at a path, of those among [entries]. */
    private fun stagedAttributes(entries: List<RawEntry>): suspend (String) -> ByteArray? {
        val staged = entries.filter { it.stage == 0 && !it.intentToAdd && it.fileMode.kind() == 0 }
            .filter { it.pathText == ATTRIBUTES || it.pathText.endsWith("/$ATTRIBUTES") }.associate { it.pathText to it.id }
        return { path -> staged[path]?.let { (objects.read(it) as? Blob)?.bytes } }
    }

    internal fun normal(path: String): String {
        val parts = ArrayList<String>()
        for (part in path.replace('\\', '/').split('/')) when (part) {
            "", "." -> {}
            ".." -> if (parts.isEmpty()) refused("$path leads out of the working tree") else parts.removeAt(parts.size - 1)
            ".git" -> refused("$path is inside git's own directory")
            else -> parts += part
        }
        return parts.joinToString("/")
    }

    private fun String.isUnder(directory: String): Boolean = directory.isEmpty() || this == directory || startsWith("$directory/")

    private companion object {
        const val ATTRIBUTES = ".gitattributes"
    }
}

/** Where [path], from the top of [tree], is in the storage. */
internal fun location(tree: String, path: String): String = if (path.isEmpty()) tree else "$tree/$path"

private fun FileMode.kind(): Int = when (this) {
    FileMode.File, FileMode.Executable -> 0
    FileMode.SymbolicLink -> 1
    FileMode.Submodule -> 2
    FileMode.Directory -> 3
}

/** How to compare a working tree with the index, and what to make of its files. */
internal class TreeRules(
    private val storage: GitStorage,
    private val tree: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val ignores: Ignores,
    internal var attributes: Attributes,
    private val lineEndings: LineEndings,
    internal val fileMode: Boolean,
    internal var symlinks: Boolean,
    private val skippedFilters: Set<String>,
    private val filters: Map<String, GitFilter>,
    private val filtered: FilteredRepository,
) {
    /** How the file at [path] differs from [entry], the index's record of it, which was written at [stamp]. */
    suspend fun compare(path: String, entry: RawEntry, stamp: Long): Change {
        // Skip-worktree: git takes the file to be what the index says without looking, as a sparse checkout leaves it.
        if (entry.skipWorktree) return Change.Unchanged
        val stat = storage.stat(location(tree, path)) ?: return Change.Removed
        val mode = entry.fileMode
        if (mode == FileMode.Submodule) return if (stat.kind == StorageKind.Directory) Change.Unchanged else Change.TypeChanged
        val kind = when (stat.kind) {
            StorageKind.File -> if (mode == FileMode.SymbolicLink && !symlinks) FileMode.SymbolicLink else FileMode.File
            StorageKind.SymbolicLink -> FileMode.SymbolicLink
            StorageKind.Directory -> return if (repositoryAt(path) != null) Change.TypeChanged else Change.Removed
            StorageKind.Other -> return Change.TypeChanged
        }
        if ((kind == FileMode.SymbolicLink) != (mode == FileMode.SymbolicLink)) return Change.TypeChanged
        val modeChanged = kind == FileMode.File && fileMode && stat.executable != null && stat.executable != (mode == FileMode.Executable)
        // A size other than the one recorded is a change without reading the file, as git counts it, even where the
        // line endings git would convert make up the difference. A size of 0 is one git never recorded, or cleared.
        if (entry.size != 0 && entry.size != recordedSize(stat.size)) return Change.Modified
        if (sameStat(entry, stat) && !racy(entry, stamp)) return if (modeChanged) Change.Modified else Change.Unchanged
        val id = objects.idOf(ObjectKind.Blob, contents(path, stat, entry) ?: return Change.Modified)
        return if (id != entry.id || modeChanged) Change.Modified else Change.Unchanged
    }

    /**
     * Whether the file at [path] is what [entry] recorded by its size and times alone, as git asks before it writes
     * over a file it is forced to: one that is not is written again, whatever it holds.
     */
    suspend fun statClean(path: String, entry: RawEntry, stamp: Long): Boolean {
        if (entry.skipWorktree) return true
        val stat = storage.stat(location(tree, path)) ?: return false
        return sameStat(entry, stat) && !racy(entry, stamp)
    }

    /** What the index should hold for the file at [path] as it is now, which is stored as an object if it is not one already. */
    suspend fun entryFor(path: String, stat: FileStat, before: RawEntry?): RawEntry {
        if (stat.kind == StorageKind.Directory) {
            // Another repository: the commit its HEAD names.
            val head = repositoryAt(path) ?: refused("$path is a directory")
            return RawEntry(path.encodeToByteArray(), RawEntry.modeOf(FileMode.Submodule), head, 0)
        }
        val link = stat.kind == StorageKind.SymbolicLink || (!symlinks && before?.fileMode == FileMode.SymbolicLink)
        val mode = if (link) FileMode.SymbolicLink else fileModeOf(stat, before)
        val contents = contents(path, stat, before, keep = true) ?: unreadable(location(tree, path), "it could not be read")
        val id = objects.insert(ObjectKind.Blob, contents)
        return stamped(RawEntry(path.encodeToByteArray(), RawEntry.modeOf(mode), id, 0), stat, contents.size)
    }

    /** What the index should hold for a file [Storing.AsRecorded]: the object [before] has, and the mode the file has now. */
    fun asRecorded(stat: FileStat, before: RawEntry): RawEntry = before.copy(mode = RawEntry.modeOf(fileModeOf(stat, before)))

    /** The mode of a file that is not a link: executable or not as [stat] says it, or else as [before] has it. */
    private fun fileModeOf(stat: FileStat, before: RawEntry?): FileMode = when {
        fileMode && stat.executable != null -> if (stat.executable) FileMode.Executable else FileMode.File
        else -> before?.fileMode?.takeIf { it == FileMode.Executable } ?: FileMode.File
    }

    /**
     * The filter `.gitattributes` puts [path] under, which git would run a program for, unless the application does
     * without it. `filter` set with no value, or unset, names none.
     */
    suspend fun filterOf(path: String): String? = filterName(attributes.of(path))?.takeIf { it in filters || it !in skippedFilters }

    private fun filterName(attributes: Map<String, String>): String? =
        attributes["filter"]?.takeIf { it.isNotEmpty() && it != Attributes.SET && it != Attributes.UNSET }

    /** Whether [path] is under the filter called [name], given or not. */
    suspend fun isUnder(name: String, path: String): Boolean = filterName(attributes.of(path)) == name

    /** Whether the application gave something to do the work of [filter]. */
    fun isGiven(filter: String): Boolean = filter in filters

    /**
     * How the file at [path], under [filter], may be stored, given [before], the index's record of it, which was written
     * at [stamp]. With no [GitFilter] given for it, kgit cannot tell whether the person's git has the filter set up,
     * which is in their own configuration,
     * and takes it that it has.
     */
    suspend fun storing(path: String, filter: String, before: RawEntry?, stamp: Long): Storing {
        val full = location(tree, path)
        // git filters neither a link nor a repository, and a file that is gone has nothing to filter.
        val stat = storage.stat(full)?.takeIf { it.kind == StorageKind.File } ?: return Storing.Contents
        if (!symlinks && before?.fileMode == FileMode.SymbolicLink) return Storing.Contents
        val recorded = before?.takeIf { !it.intentToAdd && (it.fileMode == FileMode.File || it.fileMode == FileMode.Executable) }
        if (recorded != null && !recorded.skipWorktree && statClean(path, recorded, stamp)) return Storing.AsRecorded
        if (isGiven(filter)) return Storing.Contents
        if (filter == LfsPointer.FILTER && stat.size < LfsPointer.MAX_BYTES) {
            if (LfsPointer.isStoredAsItIs(storage.readWhole(full, limits) ?: return Storing.Contents)) return Storing.Contents
        }
        // Touched and not changed: what would be stored is what is stored already.
        if (recorded != null && stat.size <= limits.maxObjectBytes) {
            val contents = contents(path, stat, recorded)
            if (contents != null && objects.idOf(ObjectKind.Blob, contents) == recorded.id) return Storing.Contents
        }
        return Storing.Refused
    }

    /**
     * The file at [path] as git would store it, and its mode, judged against [entry], the index's record of it: null
     * when nothing is there, or a directory is. With [keep], it is about to be stored, and a filter keeps what it needs.
     */
    suspend fun current(path: String, entry: RawEntry?, keep: Boolean = false): Pair<FileMode, ByteArray>? {
        val stat = storage.stat(location(tree, path)) ?: return null
        val link = stat.kind == StorageKind.SymbolicLink || (!symlinks && entry?.fileMode == FileMode.SymbolicLink && stat.kind == StorageKind.File)
        val mode = when {
            stat.kind == StorageKind.Directory || stat.kind == StorageKind.Other -> return null
            link -> FileMode.SymbolicLink
            else -> fileModeOf(stat, entry)
        }
        return mode to (contents(path, stat, entry, keep) ?: return null)
    }

    /** [stored] as git writes it to [path] in the working tree. */
    suspend fun smudge(path: String, stored: ByteArray): ByteArray = lineEndings.smudge(stored, attributes.of(path))

    /**
     * [stored] as the repository would store it if it were added now: written out as checkout writes it and read back
     * as adding reads it, with no regard for what is staged, as git's `renormalize` does.
     */
    suspend fun renormalize(path: String, stored: ByteArray): ByteArray {
        val attributes = attributes.of(path)
        return lineEndings.clean(lineEndings.smudge(stored, attributes), attributes) { null }
    }

    /** The [GitFilter] the application gave for the filter [path] is under, by [attributes], or null. */
    suspend fun givenFilter(path: String, attributes: Attributes = this.attributes): GitFilter? = filterName(attributes.of(path))?.let(filters::get)

    /**
     * Writes [contents], what the repository stores for [path] with its line endings as the working tree has them, into
     * [into] as [filter] has it. False when that is for kgit to write as it is, over whatever is in [into].
     */
    suspend fun fill(filter: GitFilter, path: String, contents: ByteArray, into: GitOutput): Boolean = filter.smudge(filtered, path, contents, into)

    /** The file at [path] as git would store it. With [keep], it is about to be, and a filter keeps what it needs. */
    private suspend fun contents(path: String, stat: FileStat, entry: RawEntry?, keep: Boolean = false): ByteArray? {
        val full = location(tree, path)
        if (stat.kind == StorageKind.SymbolicLink) return storage.linkTarget(full)?.encodeToByteArray()
        if (entry?.fileMode == FileMode.SymbolicLink) return storage.readWhole(full, limits)
        val attributes = attributes.of(path)
        val filter = filterName(attributes)?.let(filters::get)
        val bytes = if (filter == null) {
            storage.readWhole(full, limits) ?: return null
        } else {
            val file = storage.open(full) ?: return null
            try {
                filter.clean(filtered, path, file, keep)
            } finally {
                withContext(NonCancellable) { file.close() }
            }
        }
        return lineEndings.clean(bytes, attributes) { entry?.let { (objects.read(it.id) as? Blob)?.bytes } }
    }

    private fun sameStat(entry: RawEntry, stat: FileStat): Boolean {
        if (stat.modified == 0L) return false
        if (entry.size != recordedSize(stat.size)) return false
        if (entry.mtimeSeconds != seconds(stat.modified)) return false
        if (entry.mtimeNanos != 0 && nanos(stat.modified) != 0 && entry.mtimeNanos != nanos(stat.modified)) return false
        if (entry.ctimeSeconds != 0 && stat.changed != 0L && entry.ctimeSeconds != seconds(stat.changed)) return false
        if (entry.inode != 0 && stat.inode != 0L && entry.inode != stat.inode.toInt()) return false
        return true
    }

    /** Whether the file may have changed in the same moment the index was written, after it was looked at. */
    private fun racy(entry: RawEntry, stamp: Long): Boolean {
        if (stamp == 0L) return true
        val s = seconds(stamp)
        return s < entry.mtimeSeconds || s == entry.mtimeSeconds && (entry.mtimeNanos == 0 || nanos(stamp) <= entry.mtimeNanos)
    }

    /** Whether [path] is ignored, its directories included. */
    suspend fun ignoredPath(path: String): Boolean {
        val parts = path.split('/')
        for (i in 1 until parts.size) if (ignores.ignored(parts.take(i).joinToString("/"), directory = true)) return true
        return ignores.ignored(path, directory = false)
    }

    /** The commit `HEAD` names in the repository at [path], when there is one there; null otherwise. */
    suspend fun repositoryAt(path: String): ObjectId? {
        val at = location(tree, path)
        if (storage.stat("$at/.git") == null) return null
        return try {
            val inner = Repository.open(at, storage, limits, filters = filters.values.toList())
            try {
                when (val head = inner.references.head()) {
                    is Head.Branch -> head.id
                    is Head.Detached -> head.id
                    else -> null
                }
            } finally {
                inner.close()
            }
        } catch (_: GitException) {
            null
        }
    }

    /**
     * Collects what is below [directory] and not [tracked], a sorted list of the paths the index has: untracked files
     * into [untracked], and ignored ones into [ignored], a directory ignored as a whole once, with a `/` at its end, as
     * `git status --untracked-files=all --ignored=matching` lists them. Another repository inside is one entry, with a
     * `/`, and is not looked into.
     */
    suspend fun walk(directory: String, tracked: List<String>, untracked: MutableList<String>, ignored: MutableList<String>, insideIgnored: Boolean) {
        for (name in storage.list(location(tree, directory)).sorted()) {
            if (name == ".git") continue
            val path = if (directory.isEmpty()) name else "$directory/$name"
            val stat = storage.stat(location(tree, path)) ?: continue
            if (tracked.binarySearch(path) >= 0) continue
            if (stat.kind == StorageKind.Directory) {
                val holdsTracked = holdsTracked(tracked, path)
                val ignoredHere = insideIgnored || ignores.ignored(path, directory = true)
                if (!holdsTracked && storage.stat(location(tree, "$path/.git")) != null) {
                    (if (ignoredHere) ignored else untracked) += "$path/"
                    continue
                }
                if (ignoredHere && !holdsTracked) {
                    if (!insideIgnored && hasFiles(path)) ignored += "$path/"
                    continue
                }
                walk(path, tracked, untracked, ignored, ignoredHere)
            } else {
                if (insideIgnored || ignores.ignored(path, directory = false)) ignored += path else untracked += path
            }
        }
    }

    private fun holdsTracked(tracked: List<String>, path: String): Boolean {
        val prefix = "$path/"
        val at = tracked.binarySearch(prefix).let { if (it < 0) -it - 1 else it }
        return at < tracked.size && tracked[at].startsWith(prefix)
    }

    /** Whether there is a file anywhere below [path]: git does not list a directory that holds none. */
    private suspend fun hasFiles(path: String, depth: Int = 0): Boolean {
        if (depth > 64) return true
        for (name in storage.list(location(tree, path))) {
            val kind = storage.kind(location(tree, "$path/$name")) ?: continue
            if (kind != StorageKind.Directory || hasFiles("$path/$name", depth + 1)) return true
        }
        return false
    }
}

private fun seconds(nanos: Long): Int = nanos.floorDiv(1_000_000_000L).toInt()

private fun nanos(nanos: Long): Int = nanos.mod(1_000_000_000L).toInt()

/**
 * A file's size as the index has room for it, its last 32 bits. Zero there means the size is not known, so git records
 * a file of an exact multiple of 4 GiB as one of 2 GiB.
 */
private fun recordedSize(size: Long): Int = size.toInt().let { if (it == 0 && size != 0L) Int.MIN_VALUE else it }

/** [entry] with what [stat] says of its file, as git records it. */
internal fun stamped(entry: RawEntry, stat: FileStat, size: Int): RawEntry = RawEntry(
    entry.path, entry.mode, entry.id, entry.stage,
    ctimeSeconds = seconds(stat.changed), ctimeNanos = nanos(stat.changed),
    mtimeSeconds = seconds(stat.modified), mtimeNanos = nanos(stat.modified),
    device = stat.device.toInt(), inode = stat.inode.toInt(), user = stat.user, group = stat.group,
    size = if (stat.kind == StorageKind.File || stat.kind == StorageKind.SymbolicLink) recordedSize(stat.size) else size,
    assumeValid = false, skipWorktree = entry.skipWorktree, intentToAdd = false,
)
