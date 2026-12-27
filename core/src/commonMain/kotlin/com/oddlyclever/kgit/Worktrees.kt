package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.ConfigText
import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.RefNames
import com.oddlyclever.kgit.internal.RefUpdates
import com.oddlyclever.kgit.internal.bestEffort
import com.oddlyclever.kgit.internal.editConfig
import com.oddlyclever.kgit.internal.readStart
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The repository's working trees: the main one and those linked to it, each checked out in its own folder from the same
 * history, as `git worktree` keeps them. See [Repository.worktrees].
 *
 * ```kotlin
 * val task = repository.worktrees.add("/work/acme-task-12", newBranch = "task-12")   // from HEAD, checked out
 * Repository.open(task.path).commits.create("Done", author)                         // work there
 * repository.worktrees.remove(task.path)                                             // the branch stays
 * repository.branches.delete("task-12", force = true)
 * ```
 *
 * They are kept as git keeps them, in `worktrees/<name>` in the repository and a `.git` file in each folder, so git and
 * kgit see the same worktrees: one added by either is listed, opened and removed by the other. Paths are written whole,
 * or relative to each other where `worktree.useRelativePaths` is set, as git writes them, which sets
 * `extensions.relativeWorktrees`.
 *
 * A relative path given to any of these is read from the main working tree, or the repository where it is bare.
 */
class Worktrees internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val network: GitNetwork?,
    private val recording: Recording,
    private val resolve: suspend (String) -> ObjectId,
) {
    /**
     * Every worktree, as `git worktree list` gives them: the main one first, then those linked to it in order of path.
     */
    suspend fun list(): List<Worktree> = withContext(Dispatchers.Default) {
        val config = recording.index.currentConfig()
        val bare = config.boolean("core.bare") == true
        val main = Worktree(mainPath(), null, headOf(commonDirectory), bare, null, missing = false)
        listOf(main) + linked().sortedBy { it.path }
    }

    /**
     * Adds a linked worktree at [path], checked out, as `git worktree add` does, and returns it.
     *
     * What is checked out is, as git chooses it:
     * - with [newBranch], a new branch of that name made at [commitish], `HEAD` unless given;
     * - with [detach], [commitish] or `HEAD`, with no branch;
     * - with [commitish] the name of a branch, that branch; or of a branch only one remote has, a new branch of that name
     *   following it, as `git switch` makes one; anything else [Repository.resolve] reads, detached there;
     * - with none of them, the branch named as [path]'s last part, made at `HEAD` if there is none.
     *
     * A new branch is recorded `branch: Created from <commitish>` in its reflog, and the new worktree's `HEAD` as git
     * records it. The worktree is named in the repository as [path]'s last part, made a valid name and numbered if that
     * is taken, as git names it. Where the worktree this is called on has a sparse checkout, the new one gets the same
     * patterns and settings, as git gives it.
     *
     * Its folder is made, with those it is in. Cancelling it, or a failure, takes away the folder and the worktree's
     * entry; a branch it made stays, as git leaves it.
     *
     * @param lock whether to lock it as it is added, with this reason, empty for none, as `git worktree add --lock`.
     * @param force whether to check out a branch another worktree has checked out, and to take [path] from a worktree
     *   whose folder is missing, as `git worktree add --force` does. A [path] with something in it is refused even so,
     *   as git refuses it.
     * @param person who to record in the reflogs: `user.name` and `user.email` from the configuration unless given.
     * @throws GitException [GitFailure.Refused] for a [path] with something in it or that a worktree whose folder is
     *   missing is registered at, a branch checked out in another worktree, a [newBranch] that is there already or a name
     *   git would not take; [GitFailure.NotFound] when [commitish] names nothing or there is no commit yet;
     *   [GitFailure.Ambiguous] when it could be a branch of more than one remote; [GitFailure.Conflict] when the checkout
     *   would write through what it cannot, as [Checkout.switchTo] does.
     */
    suspend fun add(
        path: String,
        commitish: String? = null,
        newBranch: String? = null,
        detach: Boolean = false,
        lock: String? = null,
        force: Boolean = false,
        person: Person? = null,
    ): Worktree = withContext(Dispatchers.Default) {
        if (newBranch != null && detach) refused("A new branch and a detached HEAD cannot both be asked for")
        val writable = recording.writable()
        val target = absolute(path)
        when (storage.kind(target)) {
            null -> {}
            StorageKind.Directory -> if (storage.list(target).isNotEmpty()) refused("$path already exists")
            else -> refused("$path already exists")
        }
        // A worktree whose folder went missing still holds its path.
        linked().firstOrNull { it.path == target }?.let { stale ->
            if (!force) refused("$path is a missing but already registered worktree; add with force to take it, or prune or remove it")
            if (stale.isLocked) refused("$path is a missing but locked worktree; unlock it first")
            writable.removeAll("$commonDirectory/worktrees/${stale.name}")
        }

        val who = person ?: recording.configuredPerson()
        val updates = recording.updates()
        val (commit, branch) = choose(target, commitish, newBranch, detach, force)
        if (branch != null && branch.second != null) {
            // A branch made for this, as git makes it before the worktree.
            updates.update(branch.first, null, commit, who?.let { it to "branch: Created from ${branch.second}" })
            branch.third?.let { follow -> track(writable, branch.first, follow) }
        }

        val made = storage.kind(target) == null
        writable.makeDirectory(target)
        val folder = storage.realPath(target) ?: target
        val (name, entry) = claim(writable, Paths.name(folder))
        try {
            val relative = recording.index.currentConfig().boolean("worktree.userelativepaths") == true
            writable.replace("$entry/commondir", "../..\n".encodeToByteArray())
            writable.replace("$entry/gitdir", "${if (relative) Paths.relative(entry, "$folder/.git") else "$folder/.git"}\n".encodeToByteArray())
            writable.replace("$entry/HEAD", (if (branch != null) "ref: ${branch.first}\n" else "$commit\n").encodeToByteArray())
            writable.makeDirectory("$entry/refs")
            writable.replace("$folder/.git", "gitdir: ${if (relative) Paths.relative(folder, entry) else entry}\n".encodeToByteArray())
            if (relative) {
                writable.editConfig("$commonDirectory/config", limits) {
                    ConfigText.setValue(ConfigText.setValue(it, "core", "repositoryformatversion", "1"), "extensions", "relativeworktrees", "true")
                }
            }
            copySparse(writable, entry)

            val added = Repository.open(folder, storage, limits, network, filters = recording.index.filters.values.toList())
            added.index.writing.withLock {
                added.checkout.update(folder, "Adding the worktree", commit, discardChanges = false) {}
            }
            writable.replace("$entry/ORIG_HEAD", "$commit\n".encodeToByteArray())
            if (who != null) {
                val log = RefUpdates(writable, entry, commonDirectory, limits, logAll = true)
                log.log("HEAD", null, commit, who, "")
                if (branch != null) log.log("HEAD", commit, commit, who, "reset: moving to HEAD")
            }
            if (lock != null) writable.replace("$entry/locked", lock.lineSequence().first().let { if (it.isEmpty()) it else "$it\n" }.encodeToByteArray())
            else writable.remove("$entry/locked")
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                bestEffort { writable.removeAll(entry) }
                bestEffort { if (made) writable.removeAll(folder) else for (each in storage.list(folder)) writable.removeAll("$folder/$each") }
                bestEffort { removeEmptyWorktrees(writable) }
            }
            throw e
        }
        linked().first { it.name == name }
    }

    /**
     * Locks the worktree at [worktree], a path or its name, so that [prune] leaves it and [remove] refuses it, as
     * `git worktree lock` does: for one on a drive that is not always there, say.
     *
     * @throws GitException [GitFailure.NotFound] when there is no such worktree; [GitFailure.Refused] for the main one,
     *   or one locked already.
     */
    suspend fun lock(worktree: String, reason: String = ""): Unit = withContext(Dispatchers.Default) {
        val found = find(worktree)
        if (found.isLocked) refused("${found.path} is already locked${found.lockReason?.takeIf { it.isNotEmpty() }?.let { ", reason: $it" }.orEmpty()}")
        val line = reason.lineSequence().first()
        recording.writable().replace("$commonDirectory/worktrees/${found.name}/locked", (if (line.isEmpty()) "" else "$line\n").encodeToByteArray())
    }

    /**
     * Unlocks the worktree at [worktree], a path or its name, as `git worktree unlock` does.
     *
     * @throws GitException [GitFailure.NotFound] when there is no such worktree; [GitFailure.Refused] for the main one,
     *   or one not locked.
     */
    suspend fun unlock(worktree: String): Unit = withContext(Dispatchers.Default) {
        val found = find(worktree)
        if (!found.isLocked) refused("${found.path} is not locked")
        recording.writable().remove("$commonDirectory/worktrees/${found.name}/locked")
    }

    /**
     * Removes the worktree at [worktree], a path or its name: its folder, everything in it, ignored files too, and its
     * entry in the repository, as `git worktree remove` does. Its branch stays; [Branches.delete] removes that. One whose
     * folder is missing loses its entry.
     *
     * @param discardChanges whether to remove one that has changes, conflicts, untracked files or a submodule checked
     *   out, as `git worktree remove --force` does.
     * @param evenIfLocked whether to remove one that is locked, as `git worktree remove --force --force` does.
     * @throws GitException [GitFailure.NotFound] when there is no such worktree; [GitFailure.Refused] for the main one, or
     *   a locked one; [GitFailure.Conflict] for one with changes, naming them.
     */
    suspend fun remove(worktree: String, discardChanges: Boolean = false, evenIfLocked: Boolean = false): Unit = withContext(Dispatchers.Default) {
        val found = find(worktree)
        if (found.isLocked && !evenIfLocked) {
            refused("${found.path} is locked${found.lockReason?.takeIf { it.isNotEmpty() }?.let { ", reason: $it" }.orEmpty()}; unlock it or remove it even so")
        }
        val writable = recording.writable()
        if (!found.isMissing) {
            if (!discardChanges) {
                val opened = Repository.open(found.path, storage, limits, network, filters = recording.index.filters.values.toList())
                val status = opened.index.status()
                if (!status.isClean) conflict("${found.path} has changes or untracked files; remove it discarding them to lose them:\n$status")
                val submodules = opened.index.read().entries.filter { it.stage == 0 && it.fileMode == FileMode.Submodule }
                    .filter { storage.kind("${found.path}/${it.pathText}/.git") != null }
                if (submodules.isNotEmpty()) conflict("${found.path} has submodules checked out: ${submodules.joinToString(", ") { it.pathText }}; remove it discarding them to lose them")
            }
            writable.removeAll(found.path)
        }
        writable.removeAll("$commonDirectory/worktrees/${found.name}")
        removeEmptyWorktrees(writable)
    }

    /**
     * Removes the entries of worktrees whose folders are gone, or whose entries are broken, as `git worktree prune` does,
     * and returns their names. A locked one stays.
     */
    suspend fun prune(): List<String> = withContext(Dispatchers.Default) {
        val root = "$commonDirectory/worktrees"
        if (storage.kind(root) != StorageKind.Directory) return@withContext emptyList()
        val writable = recording.writable()
        val pruned = ArrayList<String>()
        for (name in storage.list(root).sorted()) {
            val entry = "$root/$name"
            val stale = when {
                storage.kind(entry) != StorageKind.Directory -> true
                storage.kind("$entry/locked") != null -> false
                else -> {
                    val said = storage.readStart("$entry/gitdir", MOST_GIT_FILE)?.trim()
                    said.isNullOrEmpty() || storage.kind(Paths.resolve(entry, said)) == null
                }
            }
            if (stale) {
                writable.removeAll(entry)
                pruned += name
            }
        }
        removeEmptyWorktrees(writable)
        pruned
    }

    /** The linked worktrees, in the order their entries are named. */
    private suspend fun linked(): List<Worktree> {
        val root = "$commonDirectory/worktrees"
        if (storage.kind(root) != StorageKind.Directory) return emptyList()
        return storage.list(root).sorted().mapNotNull { name ->
            val entry = "$root/$name"
            if (storage.kind(entry) != StorageKind.Directory) return@mapNotNull null
            val said = storage.readStart("$entry/gitdir", MOST_GIT_FILE)?.trim()?.takeIf { it.isNotEmpty() }
            val dotGit = said?.let { Paths.normal(Paths.resolve(entry, it)) }
            val path = dotGit?.let { (if (Paths.name(it) == ".git") Paths.parent(it) else null) ?: it } ?: entry
            val located = storage.realPath(path) ?: path
            val head = if (storage.kind("$entry/HEAD") != null) headOf(entry) else null
            val locked = if (storage.kind("$entry/locked") != null) storage.readWhole("$entry/locked", limits)?.decodeToString()?.trimEnd('\n').orEmpty() else null
            Worktree(located, name, head, false, locked, missing = dotGit == null || storage.kind(dotGit) == null)
        }
    }

    /** The worktree at [worktree], a path or the name of its entry; the main one is refused, as git refuses it. */
    private suspend fun find(worktree: String): Worktree {
        val linked = linked()
        val at = absolute(worktree).let { storage.realPath(it) ?: it }
        if (at == mainPath()) refused("$worktree is the main working tree")
        return linked.firstOrNull { it.path == at } ?: linked.firstOrNull { it.name == worktree }
            ?: notFound("$worktree is not a working tree of this repository")
    }

    /** The main working tree, or the repository where it is bare. */
    private suspend fun mainPath(): String {
        val config = recording.index.currentConfig()
        if (config.boolean("core.bare") == true) return commonDirectory
        config["core.worktree"]?.let { set -> return Paths.resolve(commonDirectory, set).let { storage.realPath(it) ?: Paths.normal(it) } }
        return if (Paths.name(commonDirectory) == ".git") Paths.parent(commonDirectory) ?: commonDirectory else commonDirectory
    }

    private suspend fun absolute(path: String): String = if (Paths.isAbsolute(path)) Paths.normal(path) else Paths.normal(Paths.resolve(mainPath(), path))

    /** What the `HEAD` in [directory] has checked out. */
    private suspend fun headOf(directory: String): Head {
        val text = storage.readStart("$directory/HEAD", MOST_GIT_FILE)?.trim() ?: damaged("$directory has no HEAD")
        if (!text.startsWith("ref:")) return Head.Detached(ObjectId.parseOrNull(text) ?: damaged("$directory/HEAD names no commit"))
        val name = text.removePrefix("ref:").trim()
        val id = recording.updates().current(name)
        return if (id == null) Head.Unborn(name) else Head.Branch(name, id)
    }

    /** The branches checked out in every worktree, the main one's among them, but for the one at [except]. */
    private suspend fun checkedOut(except: String): Set<String> {
        val all = listOf(Worktree(mainPath(), null, headOf(commonDirectory), false, null, false)) + linked()
        return all.filter { it.path != except }.mapNotNull { worktree ->
            when (val head = worktree.head) {
                is Head.Branch -> head.name
                is Head.Unborn -> head.name
                else -> null
            }
        }.toSet()
    }

    /**
     * The commit to check out and, for a branch, its whole name, the start it is made from when it is new, and the
     * remote branch it is to follow.
     */
    private suspend fun choose(
        target: String,
        commitish: String?,
        newBranch: String?,
        detach: Boolean,
        force: Boolean,
    ): Pair<ObjectId, Triple<String, String?, String?>?> {
        val updates = recording.updates()
        suspend fun existing(branch: String) {
            if (!force && branch in checkedOut(target)) refused("${branch.removePrefix("refs/heads/")} is already checked out in another worktree; add with force to check it out here as well")
        }
        if (newBranch != null) {
            recording.checkName("heads", newBranch)
            val full = "refs/heads/$newBranch"
            if (updates.current(full) != null) refused("The branch $newBranch is there already")
            val start = commitish ?: "HEAD"
            return commitOf(start) to Triple(full, start, null)
        }
        if (detach) return commitOf(commitish ?: "HEAD") to null
        if (commitish != null) {
            val local = "refs/heads/$commitish"
            if (RefNames.isWellFormed(local)) updates.current(local)?.let { id ->
                existing(local)
                return recording.objects.commit(id).id to Triple(local, null, null)
            }
            val remotes = recording.references.remoteBranches().map { it.name }.filter { !it.endsWith("/HEAD") }
            val guessed = remotes.filter { it.substringAfter("refs/remotes/").substringAfter('/') == commitish }
            if (guessed.size > 1) throw GitException(GitFailure.Ambiguous, "$commitish is a branch of more than one remote: ${guessed.joinToString(", ")}")
            if (guessed.size == 1 && RefNames.isWellFormed(local)) {
                val follow = guessed.single()
                return commitOf(follow) to Triple(local, follow, follow)
            }
            return commitOf(commitish) to null
        }
        val named = Paths.name(target)
        val local = "refs/heads/$named"
        if (RefNames.isWellFormed(local)) updates.current(local)?.let { id ->
            existing(local)
            return recording.objects.commit(id).id to Triple(local, null, null)
        }
        recording.checkName("heads", named)
        return commitOf("HEAD") to Triple(local, "HEAD", null)
    }

    private suspend fun commitOf(name: String): ObjectId {
        if (name == "HEAD" && recording.references.head() is Head.Unborn) notFound("There is no commit yet to check out")
        return recording.objects.commit(resolve(name)).id
    }

    /** Makes [branch] follow [remote], as git configures a branch made from a remote one. */
    private suspend fun track(writable: WritableGitStorage, branch: String, remote: String) {
        val origin = remote.removePrefix("refs/remotes/").substringBefore('/')
        val name = branch.removePrefix("refs/heads/")
        val merge = "refs/heads/${remote.removePrefix("refs/remotes/$origin/")}"
        writable.editConfig("$commonDirectory/config", limits) {
            ConfigText.addMissing(it, "branch", name, listOf("remote" to origin, "merge" to merge)) { false }
        }
    }

    /**
     * Claims an entry for a worktree named from [wanted], numbered if that is taken, as git names it, and locks it while
     * the worktree is made, so that a prune meanwhile leaves it. Returns its name and its directory.
     */
    private suspend fun claim(writable: WritableGitStorage, wanted: String): Pair<String, String> {
        val base = entryName(wanted)
        var counter = 0
        while (true) {
            val name = if (counter == 0) base else "$base$counter"
            val entry = "$commonDirectory/worktrees/$name"
            if (storage.kind(entry) == null) {
                writable.makeDirectory(entry)
                val taken = try {
                    writable.create("$entry/locked").apply {
                        write("initializing\n".encodeToByteArray())
                        close()
                    }
                    false
                } catch (_: GitException) {
                    true
                }
                if (!taken) return name to entry
            }
            counter++
            if (counter > MOST_NUMBERED) refused("There are too many worktrees named $base")
        }
    }

    /** Gives the new worktree the sparse checkout of this one, as git does. */
    private suspend fun copySparse(writable: WritableGitStorage, entry: String) {
        val config = recording.index.currentConfig()
        if (config.boolean("extensions.worktreeconfig") != true) return
        val own = storage.readWhole("$gitDirectory/config.worktree", limits)?.decodeToString() ?: return
        // Where the main working tree is, and whether it is bare, are its own.
        var inCore = false
        val copied = own.lines().filter { line ->
            Regex("""^\s*\[\s*([A-Za-z0-9.-]+)""").find(line)?.let { inCore = it.groupValues[1].equals("core", ignoreCase = true) }
            !(inCore && Regex("""^\s*(bare|worktree)\s*(=|$)""", RegexOption.IGNORE_CASE).containsMatchIn(line))
        }.joinToString("\n")
        writable.replace("$entry/config.worktree", copied.encodeToByteArray())
        if (Config.read(own).boolean("core.sparsecheckout") == true) {
            storage.readWhole("$gitDirectory/info/sparse-checkout", limits)?.let {
                writable.makeDirectory("$entry/info")
                writable.replace("$entry/info/sparse-checkout", it)
            }
        }
    }

    private suspend fun removeEmptyWorktrees(writable: WritableGitStorage) {
        val root = "$commonDirectory/worktrees"
        if (storage.kind(root) == StorageKind.Directory && storage.list(root).isEmpty()) writable.remove(root)
    }

    private companion object {
        /** A `.git` file, `gitdir` or `HEAD` is one line with a path or a name. */
        const val MOST_GIT_FILE = 16 * 1024

        /** How many numbered names are tried for one worktree before giving up. */
        const val MOST_NUMBERED = 10_000

        /**
         * [wanted] made a valid part of a reference name, as git names a worktree's entry: each character git would not
         * take becomes `-`, `..` becomes `.`, a `.` at the start becomes `-` and `.lock` at the end goes.
         */
        fun entryName(wanted: String): String {
            val out = StringBuilder()
            for (c in wanted) {
                when {
                    c.code < 0x20 || c.code == 0x7f || c in " ~^:?*[\\" -> out.append('-')
                    c == '.' && out.endsWith('.') -> {}
                    c == '{' && out.endsWith('@') -> out.append('-')
                    else -> out.append(c)
                }
            }
            var name = out.toString()
            while (name.endsWith(".lock")) name = name.removeSuffix(".lock")
            if (name.startsWith('.')) name = "-" + name.drop(1)
            return name.ifEmpty { "worktree" }
        }
    }
}

/** One of a repository's working trees; see [Worktrees.list]. */
class Worktree internal constructor(
    /** Its folder, or for a bare repository's main one, the repository. */
    val path: String,
    /** The name of its entry in the repository's `worktrees` folder; null for the main one. */
    val name: String?,
    /** What it has checked out; null where its entry has lost its `HEAD`. */
    val head: Head?,
    /** Whether it is a bare repository's, with no files checked out. */
    val isBare: Boolean,
    /** Why it is locked, empty when no reason was given; null when it is not locked. */
    val lockReason: String?,
    missing: Boolean,
) {
    /** Whether it is the main working tree, the one the repository itself is in. */
    val isMain: Boolean get() = name == null

    /** Whether it is locked; see [Worktrees.lock]. */
    val isLocked: Boolean get() = lockReason != null

    /** Whether its folder is gone, so that [Worktrees.prune] would remove its entry unless it is locked. */
    val isMissing: Boolean = missing

    override fun toString(): String = "$path ${head ?: "with no HEAD"}${if (isLocked) " locked" else ""}${if (isMissing) " missing" else ""}"
}
