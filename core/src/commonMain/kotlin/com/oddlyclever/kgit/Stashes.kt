package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.LineDiff
import com.oddlyclever.kgit.internal.Pathspec
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.RefUpdates
import com.oddlyclever.kgit.internal.Storing
import com.oddlyclever.kgit.internal.TreeFile
import com.oddlyclever.kgit.internal.TreeMerge
import com.oddlyclever.kgit.internal.UnrunFilters
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.removeFromWorkTree
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Setting changes aside and bringing them back, as `git stash` does. See [Repository.stash].
 *
 * ```kotlin
 * repository.stash.push(person = me)                       // the changes, staged and not, set aside; the tree is clean
 * repository.pull()
 * when (val back = repository.stash.pop()) {               // and brought back over what the pull brought
 *     StashApplied.Applied -> {}
 *     is StashApplied.Conflicted -> back.conflicts.forEach { println("${it.kind} ${it.path}") }
 * }
 * ```
 *
 * A stash is git's: a commit of the working tree whose parents are the commit checked out and a commit of the index,
 * and, when untracked files were stashed, a third parent holding them, kept on `refs/stash` with its reflog. git
 * applies the stashes kgit makes and kgit applies git's. The stashes are numbered as git numbers them, newest first:
 * position 0 is `stash@{0}`.
 *
 * Housekeeping keeps every stash: git's `gc.reflogExpire` and `gc.reflogExpireUnreachable` do not reach `refs/stash`'s
 * reflog, and only a `gc.<pattern>.reflogExpire` whose pattern matches `refs/stash` expires stashes, as with git.
 */
class Stashes internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val workTree: String?,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val index: Index,
    private val checkout: Checkout,
    private val merges: Merges,
    private val recording: Recording,
) {
    private val log get() = "$commonDirectory/logs/$STASH"

    /**
     * Sets aside the changes in the working tree and the index, as `git stash push` does, and puts both back to the
     * commit checked out; or, with [paths], only the changes to those, putting only those back.
     *
     * Untracked files stay where they are unless [untracked] asks for them too, as `--include-untracked` does; then they
     * are stashed and removed. Ignored files are stashed and removed only with [all], as `--all` does. With [keepIndex],
     * what is staged stays staged and in the working tree, as `--keep-index` leaves it.
     *
     * With [chosen], only those changes are stashed, as `git stash --patch` stashes the hunks answered yes: pick them from
     * [choices], made against the working tree as it is. The stash's index is what is staged, its working tree the commit
     * checked out with the chosen changes, and only those are taken back out of the working tree; the index is left as
     * it is, as `--patch` implies `--keep-index`.
     *
     * A new or changed file that `.gitattributes` puts under a filter, such as Git LFS's, is refused as [Index.stage]
     * refuses it, and nothing is stashed: give [paths] that leave it out, or see [Repository.skippedFilters].
     *
     * The stash's message is git's, `WIP on main: 1a2b3c4 Subject`, or `On main: ` and [message] when one is given.
     *
     * @param paths git's pathspecs, from the top of the working tree: files or directories, or patterns such as `*.md`,
     *   with magic such as `:(glob)`, `:(icase)` and `:(exclude)` or `:!`, as `git stash push -- <pathspec>` takes them.
     * @param chosen the changes to stash, from [choices]; null to stash every change.
     * @param person who made the stash and when, which its commits and its reflog line name: `user.name` and
     *   `user.email`, now, unless given.
     * @return the stash made, at position 0; null when there was nothing to stash, as git says "No local changes to
     *   save".
     * @throws GitException [GitFailure.Conflict] while a conflict is not resolved, or while a path is added with intent and
     *   not staged, as `git add -N` leaves it, which git refuses to stash too; [GitFailure.Refused] when there is no
     *   commit yet to stash against; [GitFailure.NotFound] when one of [paths] names nothing; [GitFailure.Unsupported] in
     *   a bare repository, or for a file under a filter; and the failures of reading the repository. Without a person given or configured,
     *   [IllegalArgumentException], before anything is written; so too [chosen] with [untracked] or [all], which git
     *   refuses together, or a choice that is not one [choices] gives now.
     */
    suspend fun push(
        message: String? = null,
        untracked: Boolean = false,
        keepIndex: Boolean = false,
        paths: List<String> = emptyList(),
        person: Person? = null,
        all: Boolean = false,
        chosen: List<StashChoice>? = null,
    ): Stash? = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to stash")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val who = person ?: recording.configuredPerson()
            ?: throw IllegalArgumentException("A stash is made of commits, which need a person: give one, or set user.name and user.email")
        require(chosen == null || !(untracked || all)) { "Chosen changes cannot be stashed with untracked or all files, as git refuses --patch with them" }
        val untracked = untracked || all
        index.writing.withLock {
            val head = references.head()
            val headId = when (head) {
                is Head.Branch -> head.id
                is Head.Detached -> head.id
                is Head.Unborn -> refused("There is no commit yet to stash changes against")
            }
            val before = index.read()
            val conflicted = before.entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
            if (conflicted.isNotEmpty()) conflict("These have conflicts that are not resolved: ${conflicted.joinToString(", ")}")
            // A path added with intent has nothing staged to record, and git refuses rather than lose it, whatever paths are given.
            val intended = before.entries.filter { it.intentToAdd }.map { it.pathText }
            if (intended.isNotEmpty()) conflict("These are added with intent and not staged, which a stash cannot hold: ${intended.joinToString(", ")}; stage them first")
            val pathspec = Pathspec(paths, index::normal)
            fun matches(path: String) = pathspec.matches(path)
            if (chosen != null) return@withLock pushChosen(tree, writable, who, message, head, headId, before, pathspec, chosen)

            val headFiles = index.filesOf(headId)
            val entries = before.entries.filter { it.stage == 0 }.associateByTo(LinkedHashMap()) { it.pathText }
            val indexFiles = entries.filterValues { !it.intentToAdd }.mapValuesTo(LinkedHashMap()) { it.value.fileMode to it.value.id }
            val rules = index.rules(tree, StatusOptions(), before.entries)
            val stamp = storage.stat("$gitDirectory/index")?.modified ?: 0

            // The working tree's tracked files: as they are where they match, as staged elsewhere. What changed is read
            // once nothing is found to be under a filter kgit does not run.
            val unrun = UnrunFilters()
            val workFiles = LinkedHashMap<String, TreeFile>()
            val changed = ArrayList<String>()
            for ((path, entry) in entries) {
                if (entry.intentToAdd) continue
                workFiles[path] = entry.fileMode to entry.id
                if (!matches(path) || rules.compare(path, entry, stamp) == Change.Unchanged) continue
                val filter = rules.filterOf(path)
                when (if (filter == null) Storing.Contents else rules.storing(path, filter, entry, stamp)) {
                    Storing.Contents -> changed += path
                    Storing.AsRecorded -> storage.stat(location(tree, path))?.let { workFiles[path] = rules.asRecorded(it, entry).fileMode to entry.id }
                    Storing.Refused -> unrun.add(path, filter!!)
                }
            }
            val untrackedPaths = ArrayList<String>()
            if (untracked) {
                val found = ArrayList<String>()
                val ignored = ArrayList<String>()
                rules.walk("", before.entries.map { it.pathText }.distinct().sorted(), found, ignored, false)
                // With all, the ignored files too, each file of a directory ignored as a whole.
                if (all) for (path in ignored) if (path.endsWith("/")) filesBelow(tree, path.removeSuffix("/"), found) else found += path
                for (path in found.sorted()) {
                    // Another repository inside this one is git's to leave alone.
                    if (path.endsWith("/") || !matches(path)) continue
                    val filter = rules.filterOf(path)
                    if (filter != null && rules.storing(path, filter, null, stamp) == Storing.Refused) unrun.add(path, filter) else untrackedPaths += path
                }
            }
            unrun.check("stashed")
            for (path in changed) {
                val current = rules.current(path, entries[path], keep = true)
                if (current == null) workFiles.remove(path) else workFiles[path] = current.first to objects.insert(ObjectKind.Blob, current.second)
            }
            val untrackedFiles = LinkedHashMap<String, TreeFile>()
            for (path in untrackedPaths) {
                val (mode, bytes) = rules.current(path, null, keep = true) ?: continue
                untrackedFiles[path] = mode to objects.insert(ObjectKind.Blob, bytes)
            }
            for (item in pathspec.included) {
                val known = (headFiles.keys + entries.keys + untrackedFiles.keys).any(item::matches)
                if (!known) notFound("${item.text} matches nothing git knows of")
            }
            val stagedChange = (headFiles.keys + indexFiles.keys).any { matches(it) && headFiles[it] != indexFiles[it] }
            val unstagedChange = (indexFiles.keys + workFiles.keys).any { matches(it) && indexFiles[it] != workFiles[it] }
            if (!stagedChange && !unstagedChange && untrackedFiles.isEmpty()) return@withLock null

            val branch = (head as? Head.Branch)?.name?.removePrefix("refs/heads/") ?: "(no branch)"
            val headCommit = objects.commit(headId)
            val on = "$branch: ${objects.abbreviate(headId, index.currentConfig()["core.abbrev"])} ${headCommit.subject}"
            val indexCommit = commit(writeTree(indexFiles), listOf(headId), who, "index on $on\n")
            // git records the untracked files whenever they are asked for, even when there are none.
            val untrackedCommit = if (!untracked) null else commit(writeTree(untrackedFiles), emptyList(), who, "untracked files on $on\n")
            val said = message?.let { "On $branch: $it" } ?: "WIP on $on"
            val stash = commit(writeTree(workFiles), listOfNotNull(headId, indexCommit, untrackedCommit), who, said)

            val updates = recording.updates()
            // git keeps the stash's reflog whatever core.logAllRefUpdates says: it is the list of stashes.
            if (storage.stat(log) == null) writable.replace(log, ByteArray(0))
            updates.update(STASH, updates.current(STASH), stash, who to said)

            // Back to the commit checked out, or to what is staged, where the stash took changes.
            val target = if (keepIndex) indexFiles else headFiles
            val touched = (headFiles.keys + entries.keys + target.keys).filter(::matches).sorted()
            val writes = ArrayList<String>()
            for (path in touched) {
                val goal = target[path]
                val entry = entries[path]
                if (goal == null) {
                    if (entry != null || path in headFiles) {
                        if (storage.stat(location(tree, path)) != null) writable.removeFromWorkTree(location(tree, path))
                        entries.remove(path)
                        checkout.pruneEmpty(writable, tree, path)
                    }
                } else if (entry == null || entry.intentToAdd || entry.fileMode != goal.first || entry.id != goal.second ||
                    rules.compare(path, entry, stamp) != Change.Unchanged
                ) {
                    writes += path
                }
            }
            for (path in untrackedFiles.keys) {
                writable.removeFromWorkTree(location(tree, path))
                checkout.pruneEmpty(writable, tree, path)
            }
            objects.prefetch(writes.mapNotNull { target[it]?.takeIf { (mode, _) -> mode != FileMode.Submodule }?.second })
            checkout.foretell(rules, tree, writes, target)
            checkout.writeAll(writable, rules, tree, writes, target, entries)
            checkout.sparsen(writable, rules, tree, entries)
            index.write(IndexFile(before.version, entries.values.sortedWith(RawEntry.order)))
            // As `git reset --hard` records it, on a branch; git writes nothing when HEAD is detached, nor for paths.
            if (pathspec.isEmpty && head is Head.Branch) updates.log("HEAD", headId, headId, who, "reset: moving to HEAD")
            Stash(0, stash, said)
        }
    }

    /**
     * The changes [push] can stash one by one, as `git stash --patch` offers them: for each file the commit checked out and
     * the working tree differ in, a change of mode, the file's deletion, or each hunk of its lines, with three lines of
     * context, in order of path. A binary file, or one added and not in the commit, is not offered, as git does not.
     *
     * @param paths git's pathspecs, as [push] takes them.
     */
    suspend fun choices(paths: List<String> = emptyList()): List<StashChoice> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to stash")
        val head = references.head()
        val headId = when (head) {
            is Head.Branch -> head.id
            is Head.Detached -> head.id
            is Head.Unborn -> return@withContext emptyList()
        }
        offered(tree, headId, index.read(), Pathspec(paths, index::normal)).flatMap { it.choices }
    }

    /** A file's changes as [choices] offers them, with what is needed to apply any of them. */
    private class Offered(val path: String, val headMode: FileMode, val workMode: FileMode?, val diff: LineDiff?, val choices: List<StashChoice>)

    private suspend fun offered(tree: String, headId: ObjectId, current: IndexFile, pathspec: Pathspec): List<Offered> {
        val headFiles = index.filesOf(headId)
        val entries = current.entries.filter { it.stage == 0 }.associateBy { it.pathText }
        val rules = index.rules(tree, StatusOptions())
        val found = ArrayList<Offered>()
        for ((path, file) in headFiles.entries.sortedBy { it.key }.map { it.key to it.value }) {
            if (!pathspec.matches(path) || file.first == FileMode.Submodule) continue
            val base = (objects.read(file.second) as? Blob)?.bytes ?: continue
            val now = rules.current(path, entries[path])
            val choices = ArrayList<StashChoice>()
            if (now == null) {
                choices += StashChoice(path, choices.size, StashChoice.Kind.Deletion, null)
                found += Offered(path, file.first, null, null, choices)
                continue
            }
            val (mode, bytes) = now
            if (mode != file.first) choices += StashChoice(path, choices.size, StashChoice.Kind.ModeChange, null)
            var diff: LineDiff? = null
            if (!bytes.contentEquals(base) && !isBinary(base) && !isBinary(bytes)) {
                diff = LineDiff(base, bytes, DiffAlgorithm.Myers)
                for (hunk in groups(diff)) choices += StashChoice(path, choices.size, StashChoice.Kind.Lines, hunk.second)
            }
            if (choices.isNotEmpty()) found += Offered(path, file.first, mode, diff, choices)
        }
        return found
    }

    /** The hunks of [diff], as git groups its changes with three lines of context: the changes each holds, and the hunk. */
    private fun groups(diff: LineDiff): List<Pair<List<LineDiff.Change>, Hunk>> {
        val changes = diff.changes()
        val out = ArrayList<Pair<List<LineDiff.Change>, Hunk>>()
        var i = 0
        while (i < changes.size) {
            var last = i
            while (last + 1 < changes.size && changes[last + 1].start1 - (changes[last].start1 + changes[last].count1) <= 2 * CONTEXT) last++
            val group = changes.subList(i, last + 1).toList()
            val first = group.first()
            val end = group.last()
            val s1 = maxOf(first.start1 - CONTEXT, 0)
            val s2 = first.start2 - (first.start1 - s1)
            val after = minOf(CONTEXT, diff.lines1.size - (end.start1 + end.count1), diff.lines2.size - (end.start2 + end.count2))
            val e1 = end.start1 + end.count1 + after
            val e2 = end.start2 + end.count2 + after
            val lines = ArrayList<DiffLine>()
            var a = s1
            var b = s2
            for (c in group) {
                while (a < c.start1) { lines += DiffLine.of(LineKind.Context, diff.lines1[a]); a++; b++ }
                repeat(c.count1) { lines += DiffLine.of(LineKind.Removed, diff.lines1[a++]) }
                repeat(c.count2) { lines += DiffLine.of(LineKind.Added, diff.lines2[b++]) }
            }
            while (a < e1) { lines += DiffLine.of(LineKind.Context, diff.lines1[a]); a++ }
            val hunk = Hunk(if (e1 == s1) s1 else s1 + 1, e1 - s1, if (e2 == s2) s2 else s2 + 1, e2 - s2, null, lines)
            out += group to hunk
            i = last + 1
        }
        return out
    }

    /** [diff]'s old side with the changes of the hunks [taken] says yes to, and the old side's lines elsewhere. */
    private fun applied(diff: LineDiff, taken: (Int) -> Boolean): ByteArray {
        val out = ArrayList<ByteArray>()
        var at = 0
        groups(diff).forEachIndexed { h, (changes, _) ->
            for (c in changes) {
                while (at < c.start1) out += diff.lines1[at++]
                if (taken(h)) {
                    for (k in 0 until c.count2) out += diff.lines2[c.start2 + k]
                } else {
                    for (k in 0 until c.count1) out += diff.lines1[c.start1 + k]
                }
                at = c.start1 + c.count1
            }
        }
        while (at < diff.lines1.size) out += diff.lines1[at++]
        val bytes = ByteArray(out.sumOf { it.size })
        var p = 0
        for (line in out) { line.copyInto(bytes, p); p += line.size }
        return bytes
    }

    /** [push] with [chosen]: the stash git's `--patch` makes of the same answers, and the working tree it leaves. */
    private suspend fun pushChosen(
        tree: String, writable: WritableGitStorage, who: Person, message: String?, head: Head, headId: ObjectId,
        before: IndexFile, pathspec: Pathspec, chosen: List<StashChoice>,
    ): Stash? {
        val offered = offered(tree, headId, before, pathspec)
        val all = offered.flatMap { it.choices }.toSet()
        for (choice in chosen) require(choice in all) { "$choice is not a change the working tree has now: take the choices again" }
        if (chosen.isEmpty()) return null
        val rules = index.rules(tree, StatusOptions(), before.entries)
        val stamp = storage.stat("$gitDirectory/index")?.modified ?: 0
        val unrun = UnrunFilters()
        for (path in chosen.filter { it.kind == StashChoice.Kind.Lines }.map { it.path }.distinct()) {
            val filter = rules.filterOf(path) ?: continue
            val entry = before.entries.firstOrNull { it.stage == 0 && it.pathText == path }
            if (rules.isGiven(filter)) {
                // What the lines stand for is kept, before the working tree loses it.
                rules.current(path, entry, keep = true)
                continue
            }
            // Even a file not changed since it was staged: its lines, as the filter wrote them, are not what is stored.
            if (rules.storing(path, filter, entry, stamp) != Storing.Contents) unrun.add(path, filter)
        }
        unrun.check("stashed")
        val headFiles = index.filesOf(headId)
        val indexFiles = before.entries.filter { it.stage == 0 && !it.intentToAdd }.associateTo(LinkedHashMap()) { it.pathText to (it.fileMode to it.id) }
        val stashFiles = LinkedHashMap(headFiles)
        val restore = LinkedHashMap<String, Pair<FileMode, ByteArray>>()
        val removed = ArrayList<String>()
        for (file in offered) {
            val mine = chosen.filter { it.path == file.path }.map { it.index }.toSet()
            if (mine.isEmpty()) continue
            val kinds = file.choices.associateBy { it.index }
            if (mine.any { kinds[it]?.kind == StashChoice.Kind.Deletion }) {
                stashFiles.remove(file.path)
                removed += file.path
                continue
            }
            val modeTaken = mine.any { kinds[it]?.kind == StashChoice.Kind.ModeChange }
            val first = file.choices.indexOfFirst { it.kind == StashChoice.Kind.Lines }
            val base = (objects.read(headFiles.getValue(file.path).second) as Blob).bytes
            val diff = file.diff
            val stashed = diff?.let { d -> applied(d) { h -> (first + h) in mine } } ?: base
            val left = diff?.let { d -> applied(d) { h -> (first + h) !in mine } } ?: base
            val stashMode = if (modeTaken) file.workMode!! else file.headMode
            stashFiles[file.path] = stashMode to objects.insert(ObjectKind.Blob, stashed)
            restore[file.path] = (if (modeTaken) file.headMode else file.workMode!!) to left
        }

        val branch = (head as? Head.Branch)?.name?.removePrefix("refs/heads/") ?: "(no branch)"
        val headCommit = objects.commit(headId)
        val on = "$branch: ${objects.abbreviate(headId, index.currentConfig()["core.abbrev"])} ${headCommit.subject}"
        val indexCommit = commit(writeTree(indexFiles), listOf(headId), who, "index on $on\n")
        val said = message?.let { "On $branch: $it" } ?: "WIP on $on"
        val stash = commit(writeTree(stashFiles), listOf(headId, indexCommit), who, said)
        val updates = recording.updates()
        if (storage.stat(log) == null) writable.replace(log, ByteArray(0))
        updates.update(STASH, updates.current(STASH), stash, who to said)

        // The chosen changes taken back out of the working tree; the index stays as it is.
        checkout.foretell(rules, tree, removed, headFiles)
        checkout.writeAll(writable, rules, tree, removed, headFiles, HashMap())
        for ((path, back) in restore) checkout.put(writable, rules, tree, path, back.second, back.first)
        return Stash(0, stash, said)
    }

    /** Every file below [directory] of the working tree, into [into]. */
    private suspend fun filesBelow(tree: String, directory: String, into: MutableList<String>, depth: Int = 0) {
        if (depth > 64) return
        for (name in storage.list(location(tree, directory))) {
            val path = "$directory/$name"
            if (storage.kind(location(tree, path)) == StorageKind.Directory) filesBelow(tree, path, into, depth + 1) else into += path
        }
    }

    private fun isBinary(bytes: ByteArray): Boolean {
        val end = minOf(bytes.size, 8000)
        for (i in 0 until end) if (bytes[i] == 0.toByte()) return true
        return false
    }

    /** The stashes, newest first, as `git stash list` gives them. */
    suspend fun list(): List<Stash> = withContext(Dispatchers.Default) { entries().reversed().mapIndexed { i, e -> Stash(i, e.new, e.message) } }

    /**
     * Brings back the stash at [position], as `git stash apply` does, and keeps it.
     *
     * The stash's changes are merged into the working tree as they are now, against the commit they were stashed on, so
     * that what changed since is kept: a file the stash changed that is changed and not staged here refuses it, as
     * git's does, and nothing is written. What merged is left changed and not staged, but files the stash added, which
     * are staged; with [restoreIndex], what was staged is staged again, as `--index` does, refused when that does not
     * apply cleanly. Untracked files the stash holds are written back.
     *
     * Changes that conflict are left as a merge leaves them, in the index and with markers labelled `Updated upstream`
     * and `Stashed changes`, and [StashApplied.Conflicted] says which; there is no merge to commit or abort, as with git.
     *
     * An untracked file the stash holds that is in the working tree already is left as it is, as git leaves it: the rest
     * of the stash is applied, and then [GitFailure.Conflict] names what was not written back.
     *
     * @param conflictStyle how conflicts are written: `merge.conflictStyle`, or else [ConflictStyle.Merge], unless given.
     * @param person who restored the index, and when, for the reflog line git writes then: `user.name` and
     *   `user.email`, now, unless given; without either, no line.
     * @throws GitException [GitFailure.NotFound] when there is no such stash; [GitFailure.Conflict] for changes in the
     *   way, a conflict not resolved, or an index that does not apply, with nothing written, and for untracked files
     *   already there, as above; [GitFailure.Unsupported] in a bare repository; and the failures of reading the
     *   repository.
     */
    suspend fun apply(
        position: Int = 0,
        restoreIndex: Boolean = false,
        conflictStyle: ConflictStyle? = null,
        person: Person? = null,
    ): StashApplied = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no working tree to apply a stash to")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val stash = list().getOrNull(position) ?: notFound("There is no stash@{$position}")
        val style = conflictStyle ?: when (index.currentConfig()["merge.conflictstyle"]?.lowercase()) {
            "diff3" -> ConflictStyle.Diff3
            "zdiff3" -> ConflictStyle.ZealousDiff3
            else -> ConflictStyle.Merge
        }
        val inTheWay = ArrayList<String>()
        val notes = index.writing.withLock {
            val before = index.read()
            if (before.entries.any { it.stage != 0 }) conflict("A stash cannot be applied while a conflict is not resolved")
            val commit = objects.commit(stash.id)
            if (commit.parents.size < 2) damaged("${stash.id} is not a stash: it has fewer than two parents")
            val base = index.filesOf(commit.parents[0])
            val staged = index.filesOf(commit.parents[1])
            val work = index.filesOf(stash.id)
            val untracked = commit.parents.getOrNull(2)?.let { index.filesOf(it) }.orEmpty()
            val ours = before.entries.filter { it.stage == 0 && !it.intentToAdd }.associate { it.pathText to (it.fileMode to it.id) }

            var restored: Map<String, TreeFile>? = null
            if (restoreIndex && staged != base) {
                val again = TreeMerge(objects, style, "Updated upstream", "Stash base", "Stashed changes").merge(base, ours, staged)
                if (again.stages.isNotEmpty() || again.unclean) conflict("What the stash had staged does not apply to the index cleanly; apply it without restoring the index")
                restored = again.clean
            }
            val outcome = TreeMerge(objects, style, "Updated upstream", "Stash base", "Stashed changes").merge(base, ours, work)
            merges.write(tree, writable, before, ours, outcome, "Applying the stash")
            val rules = index.rules(tree, StatusOptions())
            if (untracked.isNotEmpty()) {
                // Each written back where nothing is in the way, as git writes them.
                val free = untracked.keys.filter { path -> (storage.stat(location(tree, path)) == null).also { if (!it) inTheWay += path } }.sorted()
                objects.prefetch(free.map { untracked.getValue(it).second })
                checkout.foretell(rules, tree, free, untracked)
                checkout.writeAll(writable, rules, tree, free, untracked, HashMap())
            }
            if (outcome.stages.isNotEmpty() || outcome.unclean) return@withLock outcome.notes.toList()

            // What the index holds afterwards: as before, with what the stash added; or what it had staged.
            val wanted: Map<String, TreeFile> = restored ?: (ours + outcome.clean.filterKeys { it !in ours })
            val merged = index.read().entries.filter { it.stage == 0 }.associateBy { it.pathText }
            val prior = before.entries.filter { it.stage == 0 }.associateBy { it.pathText }
            val changed = outcome.clean.filter { (path, file) -> ours[path] != file }.keys + ours.keys.filter { it !in outcome.clean }
            val result = ArrayList<RawEntry>()
            for ((path, file) in wanted) {
                val m = merged[path]
                val p = prior[path]
                result += when {
                    m != null && m.fileMode == file.first && m.id == file.second -> m
                    p != null && p.fileMode == file.first && p.id == file.second && path !in changed -> p
                    // Its file changed under it: no times recorded, so it is read again before it is called unchanged.
                    else -> RawEntry(path.encodeToByteArray(), RawEntry.modeOf(file.first), file.second, 0)
                }
            }
            // An entry only intended to be added stays as it was.
            for (entry in before.entries) if (entry.stage == 0 && entry.intentToAdd && entry.pathText !in wanted) result += entry
            index.write(IndexFile(before.version, result.sortedWith(RawEntry.order)))
            // git records the index put back as `git reset` would, on a branch.
            val who = person ?: recording.configuredPerson()
            val head = references.head()
            if (restored != null && head is Head.Branch && who != null) recording.updates().log("HEAD", head.id, head.id, who, "reset: moving to HEAD")
            null
        }
        if (inTheWay.isNotEmpty()) conflict("The stash was applied, but these untracked files were in the working tree already, and were left as they are: ${inTheWay.joinToString(", ")}")
        if (notes == null) StashApplied.Applied else StashApplied.Conflicted(merges.conflicts(style), notes)
    }

    /**
     * Brings back the stash at [position] as [apply] does, and drops it when it applied cleanly, as `git stash pop`
     * does; one that conflicted, or whose untracked files could not all be written back, is kept, in case it is needed
     * again.
     *
     * @throws GitException those of [apply] and [drop].
     */
    suspend fun pop(position: Int = 0, restoreIndex: Boolean = false, conflictStyle: ConflictStyle? = null, person: Person? = null): StashApplied {
        val result = apply(position, restoreIndex, conflictStyle, person)
        if (result == StashApplied.Applied) drop(position)
        return result
    }

    /**
     * Removes the stash at [position], as `git stash drop` does: the ones after it move up, and `refs/stash` goes when
     * none is left.
     *
     * @return the stash dropped.
     * @throws GitException [GitFailure.NotFound] when there is no such stash, and the failures of writing the repository.
     */
    suspend fun drop(position: Int = 0): Stash = withContext(Dispatchers.Default) {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        index.writing.withLock {
            val all = entries()
            val at = all.size - 1 - position
            val dropped = all.getOrNull(at)?.takeIf { position >= 0 } ?: notFound("There is no stash@{$position}")
            val updates = recording.updates()
            val left = all.toMutableList().apply { removeAt(at) }
            if (left.isEmpty()) {
                updates.delete(STASH)
            } else {
                // git rewrites the entry after the one dropped to follow on from the one before it.
                if (at < left.size) left[at] = left[at].copy(old = if (at == 0) null else left[at - 1].new)
                if (storage.stat(log) != null) writable.replace(log, left.joinToString("") { it.line() }.encodeToByteArray())
                val newest = left.last().new
                val now = updates.current(STASH)
                if (now != newest) updates.update(STASH, now, newest, null)
            }
            Stash(position, dropped.new, dropped.message)
        }
    }

    /** Removes every stash, as `git stash clear` does. */
    suspend fun clear(): Unit = withContext(Dispatchers.Default) {
        index.writing.withLock {
            val updates = recording.updates()
            if (updates.current(STASH) != null || storage.stat(log) != null) updates.delete(STASH)
        }
    }

    /** The stash reflog's entries, oldest first; one for `refs/stash` alone where it has none. */
    private suspend fun entries(): List<Entry> {
        val text = storage.readWhole(log, limits)?.decodeToString()
        if (text != null) return text.lines().filter { it.isNotEmpty() }.map { Entry.parse(it) ?: damaged("The stash's reflog has a line git would not write") }
        val only = recording.updates().current(STASH) ?: return emptyList()
        return listOf(Entry(null, only, "", objects.commit(only).subject))
    }

    /** Writes the trees of [files], as git writes them, and returns the top one. */
    private suspend fun writeTree(files: Map<String, TreeFile>): ObjectId {
        class Node {
            val files = ArrayList<Pair<String, TreeFile>>()
            val directories = LinkedHashMap<String, Node>()
        }
        val top = Node()
        for ((path, file) in files) {
            val parts = path.split('/')
            var node = top
            for (part in parts.dropLast(1)) node = node.directories.getOrPut(part) { Node() }
            node.files += parts.last() to file
        }
        suspend fun write(node: Node): ObjectId {
            // git's order: by name, a directory's name read as if a / followed it.
            val items = ArrayList<Triple<ByteArray, String, ObjectId>>()
            for ((name, file) in node.files) items += Triple(name.encodeToByteArray(), MODES.getValue(file.first), file.second)
            for ((name, child) in node.directories) items += Triple(name.encodeToByteArray(), "40000", write(child))
            items.sortWith { a, b -> RawEntry.compareBytes(key(a), key(b)) }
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
        return write(top)
    }

    private fun key(item: Triple<ByteArray, String, ObjectId>): ByteArray = if (item.second == "40000") item.first + '/'.code.toByte() else item.first

    /** A commit of [tree], as git stash writes one: [message] exactly as given, with or without a newline at its end. */
    private suspend fun commit(tree: ObjectId, parents: List<ObjectId>, who: Person, message: String): ObjectId {
        val text = buildString {
            append("tree $tree\n")
            parents.forEach { append("parent $it\n") }
            append("author ${who.line()}\n")
            append("committer ${who.line()}\n")
            append('\n')
            append(message)
        }
        return objects.insert(ObjectKind.Commit, text.encodeToByteArray())
    }

    /** One line of the stash's reflog: [rest] is the person and time, as written. */
    private data class Entry(val old: ObjectId?, val new: ObjectId, val rest: String, val message: String) {
        fun line(): String = "${old ?: RefUpdates.ZERO} $new $rest\t$message\n"

        companion object {
            fun parse(line: String): Entry? {
                val tab = line.indexOf('\t')
                val head = if (tab < 0) line else line.substring(0, tab)
                val old = ObjectId.parseOrNull(head.take(ObjectId.DIGITS)) ?: return null
                val new = ObjectId.parseOrNull(head.drop(ObjectId.DIGITS + 1).take(ObjectId.DIGITS)) ?: return null
                return Entry(old.takeIf { it.toString() != RefUpdates.ZERO }, new, head.drop(2 * ObjectId.DIGITS + 2), if (tab < 0) "" else line.substring(tab + 1))
            }
        }
    }

    private companion object {
        const val STASH = "refs/stash"

        val MODES = mapOf(
            FileMode.File to "100644",
            FileMode.Executable to "100755",
            FileMode.SymbolicLink to "120000",
            FileMode.Submodule to "160000",
            FileMode.Directory to "40000",
        )
    }
}

/**
 * A change [Stashes.push] can stash on its own, from [Stashes.choices]: a file's change of mode, its deletion, or one hunk
 * of its lines, as `git stash --patch` asks about each.
 */
class StashChoice internal constructor(
    /** The file, from the top of the working tree. */
    val path: String,
    /** Its place among the file's choices, from 0. */
    val index: Int,
    val kind: Kind,
    /** The lines, for [Kind.Lines]. */
    val hunk: Hunk?,
) {
    /** What a choice changes. */
    enum class Kind {
        /** The file's mode, as git asks "Stash mode change". */
        ModeChange,

        /** The file's deletion, as git asks "Stash deletion". */
        Deletion,

        /** A hunk of its lines, as git asks "Stash this hunk". */
        Lines,
    }

    override fun equals(other: Any?): Boolean =
        other is StashChoice && other.path == path && other.index == index && other.kind == kind && other.hunk?.toString() == hunk?.toString() &&
            other.hunk?.lines?.map { it.toString() } == hunk?.lines?.map { it.toString() }

    override fun hashCode(): Int = (path.hashCode() * 31 + index) * 31 + kind.hashCode()

    override fun toString(): String = "$path ${hunk?.header ?: kind.name}"
}

private const val CONTEXT = 3

/** A stash: its [position], 0 for the newest as `stash@{0}`, the commit [id] it is, and its [message]. */
class Stash internal constructor(val position: Int, val id: ObjectId, val message: String) {
    override fun toString(): String = "stash@{$position}: $message"
}

/** What bringing a stash back did; see [Stashes.apply]. */
sealed interface StashApplied {
    /** Its changes are back, merged with what changed since. */
    object Applied : StashApplied {
        override fun toString(): String = "Applied"
    }

    /**
     * Some of its changes conflicted with what changed since: [conflicts] are left in the index and the working tree as
     * a merge leaves them, to be resolved and staged; [notes] are git's account of each.
     */
    class Conflicted internal constructor(val conflicts: List<Conflict>, val notes: List<String>) : StashApplied {
        override fun toString(): String = notes.joinToString("\n")
    }
}
