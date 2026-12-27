package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.Tree
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * The two ways git writes an index other than whole: sparse, with a directory outside a sparse checkout's cone kept as
 * one entry, and split, with most entries in a shared index beside it. Written from git's description of the index
 * format, not from its code.
 */
internal object SparseIndex {
    /** How far a split index may differ from its shared one before the shared one is written again, as git's default. */
    private const val MAX_PERCENT_CHANGE = 20

    /**
     * [entries] with each sparse directory entry given as the files of its tree, each skip-worktree, as git expands a
     * sparse index before anything that needs it whole.
     */
    suspend fun expand(entries: List<RawEntry>, objects: ObjectDatabase): List<RawEntry> {
        val out = ArrayList<RawEntry>(entries.size)
        suspend fun walk(tree: Tree, prefix: String) {
            for (item in tree.entries) {
                val path = prefix + item.name
                if (item.mode == FileMode.Directory) {
                    walk(objects.read(item.id) as? Tree ?: damaged("$path is not stored as a directory"), "$path/")
                } else {
                    out += RawEntry(path.encodeToByteArray(), RawEntry.modeOf(item.mode), item.id, 0, skipWorktree = true)
                }
            }
        }
        for (entry in entries) {
            if (!entry.isSparseDirectory) {
                out += entry
                continue
            }
            val tree = objects.read(entry.id) as? Tree ?: damaged("The sparse index's ${entry.pathText} names no directory")
            walk(tree, entry.pathText)
        }
        out.sortWith(RawEntry.order)
        return out
    }

    /**
     * [entries], whole, with each directory wholly outside [rules]' cone kept as one entry, as git converts an index to a
     * sparse one: only a directory whose every entry is merged, skip-worktree, not intended to be added and not a
     * submodule, and only when no entry anywhere is in conflict. The trees such entries name are stored where they are
     * not already.
     */
    suspend fun collapse(entries: List<RawEntry>, rules: SparseRules, objects: ObjectDatabase): List<RawEntry> {
        if (entries.any { it.stage != 0 }) return entries
        val top = Node()
        for (entry in entries) {
            val parts = entry.pathText.split('/')
            var node = top
            for (part in parts.dropLast(1)) node = node.directories.getOrPut(part) { Node() }
            node.files += parts.last() to entry
        }
        val out = ArrayList<RawEntry>(entries.size)
        suspend fun visit(node: Node, path: String) {
            node.files.mapTo(out) { it.second }
            for ((name, child) in node.directories) {
                val directory = if (path.isEmpty()) name else "$path/$name"
                val collapsible = rules.outsideCone(directory) &&
                    child.all().all { it.skipWorktree && !it.intentToAdd && it.fileMode != FileMode.Submodule }
                if (collapsible) {
                    out += RawEntry("$directory/".encodeToByteArray(), RawEntry.modeOf(FileMode.Directory), writeTree(child, objects), 0, skipWorktree = true)
                } else {
                    visit(child, directory)
                }
            }
        }
        visit(top, "")
        out.sortWith(RawEntry.order)
        return out
    }

    /** A directory of an index: its files by name, and the directories in it. */
    private class Node {
        val files = ArrayList<Pair<String, RawEntry>>()
        val directories = LinkedHashMap<String, Node>()

        fun all(): List<RawEntry> = files.map { it.second } + directories.values.flatMap { it.all() }
    }

    /** Writes the trees of [node], as git writes them where they are not stored already, and returns its own. */
    private suspend fun writeTree(node: Node, objects: ObjectDatabase): ObjectId {
        // git's order: by name, a directory's name read as if a / followed it.
        val items = ArrayList<Triple<ByteArray, String, ObjectId>>()
        for ((name, entry) in node.files) items += Triple(name.encodeToByteArray(), modeText(entry.fileMode), entry.id)
        for ((name, child) in node.directories) items += Triple(name.encodeToByteArray(), "40000", writeTree(child, objects))
        items.sortWith { a, b -> RawEntry.compareBytes(sortKey(a), sortKey(b)) }
        val out = ArrayList<Byte>()
        for ((name, mode, id) in items) {
            out.addAll(mode.encodeToByteArray().toList())
            out += ' '.code.toByte()
            out.addAll(name.toList())
            out += 0
            out.addAll(id.toByteArray().toList())
        }
        return objects.insert(ObjectKind.Tree, out.toByteArray())
    }

    private fun sortKey(item: Triple<ByteArray, String, ObjectId>): ByteArray = if (item.second == "40000") item.first + '/'.code.toByte() else item.first

    private fun modeText(mode: FileMode) = when (mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "40000"
    }

    /**
     * Writes [index] split, as git writes one: on top of the shared index [before] named where it still differs little
     * enough from it, by `splitIndex.maxPercentChange`, or else on top of a new shared index holding every entry, with
     * shared indexes older than `splitIndex.sharedIndexExpire` then removed, as git removes them.
     */
    suspend fun writeSplit(
        storage: WritableGitStorage,
        path: String,
        gitDirectory: String,
        limits: GitLimits,
        settings: Config,
        index: IndexFile,
        before: SplitLink?,
    ) {
        val entries = index.entries
        val shared = before?.takeIf { !it.standsAlone }?.let { link ->
            storage.readWhole(IndexFile.sharedPath(gitDirectory, link.shared), limits)?.let { link.shared to IndexFile.read(it, limits) }
        }
        val maxPercent = settings["splitindex.maxpercentchange"]?.toIntOrNull()?.coerceIn(0, 100) ?: MAX_PERCENT_CHANGE
        if (shared != null && maxPercent != 0) {
            val (id, file) = shared
            val positions = HashMap<Pair<String, Int>, Int>()
            file.entries.forEachIndexed { i, entry -> positions[entry.pathText to entry.stage] = i }
            val replaced = ArrayList<Pair<Int, RawEntry>>()
            val added = ArrayList<RawEntry>()
            val kept = HashSet<Int>()
            for (entry in entries) {
                val at = positions[entry.pathText to entry.stage]
                if (at == null) {
                    added += entry
                    continue
                }
                kept += at
                if (!entry.sameAs(file.entries[at])) replaced += at to entry
            }
            val deleted = file.entries.indices.filter { it !in kept }.toSet()
            if (maxPercent == 100 || added.size.toLong() * 100 <= entries.size.toLong() * maxPercent) {
                val own = replaced.sortedBy { it.first }.map { it.second.copy(path = ByteArray(0)) } + added
                val link = SplitLink(id, deleted, replaced.map { it.first }.sorted())
                storage.replace(path, IndexFile(index.version, own, link = link).write())
                return
            }
        }
        // A new shared index of every entry, then the index naming it, which replaces and adds nothing.
        val sharedFile = IndexFile(index.version, entries)
        val bytes = sharedFile.write()
        val id = sharedFile.checksum(bytes)
        val sharedPath = IndexFile.sharedPath(gitDirectory, id)
        if (storage.kind(sharedPath) != StorageKind.File) {
            val temporary = "$sharedPath.tmp"
            val output = storage.create(temporary)
            try {
                output.write(bytes, 0, bytes.size)
                output.close()
                storage.move(temporary, sharedPath)
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    bestEffort { output.close() }
                    bestEffort { storage.remove(temporary) }
                }
                throw e
            }
        }
        storage.replace(path, IndexFile(index.version, emptyList(), link = SplitLink(id, emptySet(), emptyList())).write())
        expireShared(storage, gitDirectory, settings, keep = sharedPath)
    }

    /** Removes shared indexes older than `splitIndex.sharedIndexExpire`, two weeks unless it says, but [keep]. */
    private suspend fun expireShared(storage: WritableGitStorage, gitDirectory: String, settings: Config, keep: String) {
        val setting = settings["splitindex.sharedindexexpire"]
        val age: Duration? = when (setting?.lowercase()) {
            "never", "false" -> return
            "now" -> Duration.ZERO
            null -> null
            else -> Repacking.expiryOf(setting)
        }
        if (age?.isInfinite() == true) return
        // Times are in nanoseconds since 1970.
        val oldest = Clock.System.now().toEpochMilliseconds() - (age ?: TWO_WEEKS).inWholeMilliseconds
        for (name in storage.list(gitDirectory)) {
            if (!name.startsWith("sharedindex.")) continue
            val file = "$gitDirectory/$name"
            if (file == keep) continue
            val modified = storage.stat(file)?.modified?.takeIf { it != 0L } ?: continue
            if (modified / 1_000_000 <= oldest) bestEffort { storage.remove(file) }
        }
    }

    private val TWO_WEEKS = Duration.parse("14d")
}
