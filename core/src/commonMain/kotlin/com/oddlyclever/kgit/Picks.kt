package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.MergeFiles
import com.oddlyclever.kgit.internal.Sequencer
import com.oddlyclever.kgit.internal.todoSubject
import com.oddlyclever.kgit.internal.TreeFile
import com.oddlyclever.kgit.internal.TreeMerge
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Cherry-picking and reverting commits, as `git cherry-pick` and `git revert` do. See [Repository.picks].
 *
 * ```kotlin
 * when (val result = repository.picks.cherryPick("fix-crash", "main..topic")) {
 *     is PickResult.Applied -> println("made ${result.commits.size} commits")
 *     is PickResult.Stopped -> {
 *         // Resolve and stage each conflict, as after a merge, then carry on with the rest.
 *         repository.index.stage("notes/today.md")
 *         repository.picks.proceed()
 *     }
 *     is PickResult.Staged -> {}
 * }
 * repository.picks.revert("HEAD~2")
 * ```
 *
 * Each commit is applied as git applies it: a three-way merge onto the commit checked out, of the commit against its
 * parent for a cherry-pick, or of the parent against the commit for a revert, with the changed lines found by
 * histogram as git's merge finds them. A cherry-pick keeps the commit's author and message; a revert is written by the
 * committer, with git's message. What cannot be combined stops it with conflicts, left in the index, the working tree,
 * `CHERRY_PICK_HEAD` or `REVERT_HEAD` and `MERGE_MSG` as git leaves them, and for several commits in git's own
 * `sequencer` directory, so git can carry on what kgit began and the other way round. [proceed], [skip] and [abort]
 * do what `--continue`, `--skip` and `--abort` do; [Commits.create] can make the stopped commit too, as `git commit`
 * can.
 */
class Picks internal constructor(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val workTree: String?,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val index: Index,
    private val checkout: Checkout,
    private val commits: Commits,
    private val recording: Recording,
    private val merges: Merges,
    private val resolve: suspend (String) -> ObjectId,
) {
    private val sequencer get() = Sequencer(storage, gitDirectory, limits)
    private val mergeFiles get() = MergeFiles(storage, gitDirectory, limits)

    /**
     * Applies the change each of [commits] made to the branch checked out, in order, and commits each with its author
     * and message, as `git cherry-pick` does. Each is anything [Repository.resolve] reads, such as `topic~2`, or a
     * range `a..b`: the commits `b` has that `a` does not, oldest first, each side read as [Repository.resolve] reads it.
     *
     * Work that is not committed is never lost: anything staged refuses it, unless [PickOptions.noCommit], and so does a
     * change not staged to a file it would change; nothing is written then. A cherry-pick, revert or merge already in
     * progress refuses it too.
     *
     * @return [PickResult.Applied] with the commits made; [PickResult.Staged] with [PickOptions.noCommit]; or
     *   [PickResult.Stopped] at a conflict or a commit that would be empty, for [proceed], [skip] or [abort].
     * @throws GitException [GitFailure.Conflict] for work in the way or an operation in progress, with nothing written;
     *   [GitFailure.Refused] for a merge commit without [PickOptions.mainline], a mainline the commit does not have, or a
     *   branch with no commit yet; [GitFailure.NotFound] for a name that names nothing; [GitFailure.Unsupported] in a
     *   bare repository. A commit needs a committer: [PickOptions.committer], or `user.name` and `user.email`, or
     *   [IllegalArgumentException] before anything is written.
     */
    suspend fun cherryPick(vararg commits: String, options: PickOptions = PickOptions()): PickResult = cherryPick(commits.toList(), options)

    /** Cherry-picks [commits]; see the other [cherryPick]. */
    suspend fun cherryPick(commits: List<String>, options: PickOptions = PickOptions()): PickResult =
        withContext(Dispatchers.Default) { start(commits, revert = false, options) }

    /**
     * Applies the reverse of each of [commits], in order, and commits each, as `git revert` does: written by the
     * committer, with git's message, `Revert "…"` and `This reverts commit …`, or `Reapply "…"` for a revert of a
     * revert. Names, refusals and results are as [cherryPick]'s; [PickOptions.recordOrigin] does not apply.
     */
    suspend fun revert(vararg commits: String, options: PickOptions = PickOptions()): PickResult = revert(commits.toList(), options)

    /** Reverts [commits]; see the other [revert]. */
    suspend fun revert(commits: List<String>, options: PickOptions = PickOptions()): PickResult =
        withContext(Dispatchers.Default) { start(commits, revert = true, options) }

    /**
     * Carries on the cherry-pick or revert in progress, git's or kgit's, as `--continue` does: the commit stopped at is
     * made from what is staged, with `MERGE_MSG` tidied as git tidies it, its comment lines taken out, and the commits
     * left are applied. Where the stopped commit was made already, by [Commits.create] or `git commit`, it goes straight
     * on. The options the operation began with carry on; [options] gives only the committer, the conflict style, how
     * renamed directories are followed and a resolver.
     *
     * @throws GitException [GitFailure.Refused] when none is in progress, or the stopped commit would be empty and
     *   empty commits were not to be kept: [skip] it; [GitFailure.Conflict] while a conflict is not resolved; and the
     *   failures of [cherryPick].
     */
    suspend fun proceed(options: PickOptions = PickOptions()): PickResult = withContext(Dispatchers.Default) {
        val sequence = sequencer
        val stopped = sequence.stopped()
        val active = sequence.active()
        if (stopped == null && !active) refused("There is no cherry-pick or revert in progress")
        val carried = if (active) sequence.options() else Sequencer.Options()
        val made = ArrayList<Commit>()
        if (stopped != null) {
            val (id, reverting) = stopped
            val entries = index.read().entries
            val conflicted = entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
            if (conflicted.isNotEmpty()) conflict("These have conflicts that are not resolved: ${conflicted.joinToString(", ")}")
            val staged = entries.filter { it.stage == 0 }.associate { it.pathText to (it.fileMode to it.id) }
            val picked = objects.commit(id)
            // Empty in itself by the parent it was applied against: the mainline's, for a merge.
            val parent = picked.parents.getOrNull((carried.mainline ?: 1) - 1)
            val originallyEmpty = picked.tree == (parent?.let { objects.commit(it).tree } ?: EMPTY_TREE)
            if (staged == index.headFiles() && !(carried.empty == EmptyCommits.Keep || carried.allowEmpty && originallyEmpty)) {
                refused("The ${if (reverting) "revert" else "cherry-pick"} of $id is now empty: skip it, or make an empty commit yourself")
            }
            val message = tidied(mergeFiles.message() ?: objects.commit(id).message)
            val maker = options.committer ?: recording.configuredPerson()
            made += commits.make(message, if (reverting) options.author ?: maker else null, maker, amend = false, allowEmpty = true, reflog = null)
        }
        if (!active) return@withContext PickResult.Applied(made)
        val rest = sequence.todo().drop(1).map { step -> Step(objects.find(step.id).let { objects.commit(it).id }, step.revert) }
        run(rest, carried, options, made, many = true)
    }

    /**
     * Skips the commit stopped at, as `--skip` does: what it changed goes back to what the branch has, in the index and
     * the working tree, and the commits left are applied.
     *
     * @throws GitException [GitFailure.Refused] when none is in progress; and the failures of [proceed].
     */
    suspend fun skip(options: PickOptions = PickOptions()): PickResult = withContext(Dispatchers.Default) {
        val sequence = sequencer
        val active = sequence.active()
        if (sequence.stopped() == null && !active) refused("There is no cherry-pick or revert in progress")
        reset()
        if (!active) return@withContext PickResult.Applied(emptyList())
        val rest = sequence.todo().drop(1).map { step -> Step(objects.find(step.id).let { objects.commit(it).id }, step.revert) }
        run(rest, sequence.options(), options, ArrayList(), many = true)
    }

    /**
     * Abandons the cherry-pick or revert in progress, git's or kgit's, as `--abort` does: what the stopped commit
     * changed goes back, and with several commits the branch goes back to where it was before the first, unless
     * something else moved it since, which git leaves alone too. Changes to files it did not touch are kept.
     *
     * @throws GitException [GitFailure.Refused] when none is in progress; [GitFailure.Conflict] when going back would
     *   lose work that is not committed.
     */
    suspend fun abort(): Unit = withContext(Dispatchers.Default) {
        val sequence = sequencer
        val active = sequence.active()
        if (sequence.stopped() == null && !active) refused("There is no cherry-pick or revert in progress")
        val tree = workTree ?: unsupported("A bare repository has nothing to abort")
        val before = currentHead()
        val target = if (active) sequence.head() else null
        val safe = target != null && (sequence.abortSafety() ?: before) == before
        if (target != null && safe && target != before) {
            // Refused before anything changes, as git's is, when going back would lose work.
            index.writing.withLock { checkout.refuseLosingWork(tree, "Aborting", target, merges.touched()) }
            merges.resetTouched(tree, recording.writable(), clearMerge = true)
            val head = references.head()
            val who = recording.configuredPerson()
            index.writing.withLock { checkout.update(tree, "Aborting", target, false) {
                val updates = recording.updates()
                val line = who?.let { it to "reset: moving to $target" }
                when (head) {
                    is Head.Branch -> {
                        updates.update(head.name, before, target, line)
                        line?.let { (p, m) -> updates.log("HEAD", before, target, p, m) }
                    }
                    else -> updates.update("HEAD", before, target, line)
                }
            } }
            recording.writable().replace("$gitDirectory/ORIG_HEAD", "$before\n".encodeToByteArray())
        } else {
            reset()
        }
        val writable = recording.writable()
        sequence.clearStopped(writable)
        sequence.end(writable)
    }

    /** The cherry-pick or revert in progress, git's or kgit's, or null when there is none. */
    suspend fun inProgress(): PickInProgress? = withContext(Dispatchers.Default) {
        val sequence = sequencer
        val stopped = sequence.stopped()
        val active = sequence.active()
        if (stopped == null && !active) return@withContext null
        val todo = if (active) sequence.todo() else emptyList()
        val reverting = stopped?.second ?: todo.firstOrNull()?.revert ?: false
        val left = (if (stopped != null || todo.isNotEmpty()) todo.drop(1) else todo).mapNotNull { step ->
            try { objects.find(step.id) } catch (e: GitException) { null }
        }
        PickInProgress(reverting, stopped?.first, left, mergeFiles.message())
    }

    private class Step(val commit: ObjectId, val revert: Boolean)

    private suspend fun start(names: List<String>, revert: Boolean, options: PickOptions): PickResult {
        require(names.isNotEmpty()) { "Name at least one commit" }
        workTree ?: unsupported("A bare repository has no working tree to ${if (revert) "revert" else "cherry-pick"} in")
        val sequence = sequencer
        if (mergeFiles.heads().isNotEmpty()) conflict("A merge is in progress: finish it with a commit, or abort it")
        if (sequence.stopped() != null || sequence.active()) conflict("A cherry-pick or revert is in progress: carry on with it, skip, or abort it")
        val head = currentHead()
        val ids = names.flatMap { expand(it) }
        if (ids.isEmpty()) refused("${names.joinToString()} names no commits")
        for (id in ids) {
            val parents = objects.commit(id).parents.size
            val mainline = options.mainline
            if (parents > 1 && mainline == null) refused("$id is a merge, and a mainline parent was not given")
            if (mainline != null && (mainline < 1 || mainline > maxOf(parents, 1))) refused("$id has no parent $mainline")
        }
        if (!options.noCommit && (options.committer ?: recording.configuredPerson()) == null) {
            throw IllegalArgumentException("A commit needs a committer: give one, or set user.name and user.email")
        }
        val carried = Sequencer.Options(
            noCommit = options.noCommit,
            edit = if (revert) false else null,
            allowEmpty = options.allowEmpty || options.empty == EmptyCommits.Keep,
            empty = options.empty,
            mainline = options.mainline,
            recordOrigin = options.recordOrigin && !revert,
            strategyOptions = options.strategyOptions.spellings(),
        )
        val many = ids.size > 1 && !options.noCommit
        if (many) sequence.begin(recording.writable(), head, carried)
        return run(ids.map { Step(it, revert) }, carried, options, ArrayList(), many)
    }

    /** Applies [steps] in turn, saving what is left for git's sequencer when [many], until one stops or none is left. */
    private suspend fun run(steps: List<Step>, carried: Sequencer.Options, options: PickOptions, made: MutableList<Commit>, many: Boolean): PickResult {
        val sequence = sequencer
        val writable = recording.writable()
        val committer = options.committer ?: recording.configuredPerson()
        steps.forEach { remember(it.commit) }
        fun lines(from: Int) = steps.drop(from).map { Sequencer.Step(it.revert, shortIds.getValue(it.commit), subjectsSeen.getValue(it.commit)) }
        for ((i, step) in steps.withIndex()) {
            // The strategy options carry over from the commits before, as git's sequencer keeps them, unless given again.
            val strategy = if (options.strategyOptions.spellings().isEmpty()) StrategyOptions.parse(carried.strategyOptions) else options.strategyOptions
            val applied = apply(step.commit, step.revert, carried.mainline, carried.noCommit, options, strategy)
            val commit = applied.commit
            val message = message(commit, step.revert, carried)
            val originallyEmpty = commit.tree == (applied.parent?.let { objects.commit(it).tree } ?: EMPTY_TREE)
            val stopsEmpty = !applied.stops && applied.empty && !carried.noCommit && when {
                originallyEmpty -> !carried.allowEmpty
                else -> carried.empty == EmptyCommits.Stop
            }
            if (applied.stops || stopsEmpty) {
                if (many) sequence.save(writable, lines(i), currentHead())
                if (!carried.noCommit) sequence.stop(writable, commit.id, step.revert)
                val proposed = if (applied.conflicted.isEmpty()) message else "$message\n# Conflicts:\n" + applied.conflicted.joinToString("") { "#\t$it\n" }
                writable.replace("$gitDirectory/MERGE_MSG", proposed.encodeToByteArray())
                val proposals = options.resolver?.takeIf { applied.conflicts.isNotEmpty() }?.let { resolver ->
                    merges.propose(resolver, applied.conflicts, currentHead(), listOf(commit.id), applied.style, listOfNotNull(applied.base))
                } ?: emptyList()
                return PickResult.Stopped(commit.id, step.revert, !applied.stops, applied.conflicts, applied.notes, proposals, made.toList())
            }
            if (carried.noCommit) {
                writable.replace("$gitDirectory/MERGE_MSG", message.encodeToByteArray())
                continue
            }
            if (applied.empty && !originallyEmpty && carried.empty == EmptyCommits.Drop) {
                if (many) sequence.save(writable, lines(i + 1), currentHead())
                continue
            }
            val author = if (step.revert) options.author ?: committer else commit.author
            val subject = message.lineSequence().map(String::trimEnd).dropWhile(String::isEmpty).takeWhile(String::isNotEmpty).joinToString(" ")
            made += commits.make(message, author, committer, amend = false, allowEmpty = true, reflog = "${if (step.revert) "revert" else "cherry-pick"}: $subject")
            if (many) sequence.save(writable, lines(i + 1), made.last().id)
        }
        if (many) sequence.end(writable)
        if (carried.noCommit) return PickResult.Staged(mergeFiles.message().orEmpty())
        return PickResult.Applied(made.toList())
    }

    /** What applying one commit did. */
    internal class Applied(
        val commit: Commit,
        val parent: ObjectId?,
        val base: ObjectId?,
        val style: ConflictStyle,
        val conflicted: List<String>,
        val conflicts: List<Conflict>,
        val notes: List<String>,
        val stops: Boolean,
        val empty: Boolean,
    )

    private val shortIds = HashMap<ObjectId, String>()

    /**
     * Applies [id] to the index and the working tree, as git's sequencer applies one commit: a three-way merge onto
     * `HEAD`, or onto what is staged with [noCommit]. Commits nothing.
     */
    internal suspend fun apply(id: ObjectId, revert: Boolean, mainline: Int?, noCommit: Boolean, options: PickOptions, strategy: StrategyOptions = options.strategyOptions): Applied {
        val tree = workTree ?: unsupported("A bare repository has no working tree")
        val writable = recording.writable()
        val config = index.currentConfig()
        val style = options.conflictStyle ?: merges.configuredStyle()
        val directories = options.directoryRenames ?: merges.configuredDirectoryRenames(config)
        val commit = objects.commit(id)
        val parent = if (commit.parents.isEmpty()) null else commit.parents[(mainline ?: 1) - 1]
        remember(commit.id)
        val short = shortIds.getValue(commit.id)
        val described = "$short (${commit.subject})"
        val base = if (revert) commit.id else parent
        val theirs = if (revert) parent else commit.id
        val baseLabel = if (revert) described else "parent of $described"
        val theirsLabel = if (revert) "parent of $described" else described
        return index.writing.withLock {
            val before = index.read()
            val unresolved = before.entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
            if (unresolved.isNotEmpty()) conflict("These have conflicts that are not resolved: ${unresolved.joinToString(", ")}")
            val headFiles = index.headFiles()
            val staged = before.entries.filter { it.stage == 0 }.associate { it.pathText to (it.fileMode to it.id) }
            val ours: Map<String, TreeFile> = if (noCommit) staged else headFiles
            if (!noCommit && staged != headFiles) {
                val changed = (staged.keys + headFiles.keys).filter { staged[it] != headFiles[it] }.sorted()
                conflict("${if (revert) "Reverting" else "Cherry-picking"} $short would lose work that is staged and not committed, in: ${changed.joinToString(", ")}")
            }
            val settings = merges.contentSettings(strategy, options.drivers, config, tree)
            val outcome = TreeMerge(objects, style, "HEAD", baseLabel, theirsLabel, directoryRenames = directories, settings = settings)
                .merge(base?.let { index.filesOf(it) } ?: emptyMap(), ours, theirs?.let { index.filesOf(it) } ?: emptyMap())
            merges.write(tree, writable, before, ours, outcome, "${if (revert) "Reverting" else "Cherry-picking"} $short")
            val conflicted = outcome.stages.keys.sorted()
            val stops = conflicted.isNotEmpty() || outcome.unclean
            val conflicts = conflicted.map { merges.conflict(it, outcome.stages.getValue(it), style, theirsLabel, baseLabel) }
            Applied(
                commit, parent, base, style, conflicted, conflicts, outcome.notes.toList(), stops,
                empty = !stops && outcome.clean == headFiles,
            )
        }
    }

    private val subjectsSeen = HashMap<ObjectId, String>()

    /** The message git gives [commit] when it is cherry-picked, or when it is reverted. */
    private suspend fun message(commit: Commit, revert: Boolean, carried: Sequencer.Options): String {
        if (!revert) {
            val text = commit.message.let { if (it.endsWith("\n")) it else "$it\n" }
            if (!carried.recordOrigin) return text
            val trimmed = text.trimEnd('\n')
            val last = trimmed.substringAfterLast("\n\n", trimmed)
            val trailers = trimmed.contains("\n\n") && last.lines().all { TRAILER.matches(it) }
            return trimmed + (if (trailers) "\n" else "\n\n") + "(cherry picked from commit ${commit.id})\n"
        }
        val subject = commit.subject
        val title = if (subject.startsWith("Revert \"") && subject.endsWith("\"") && subject.length > 9) {
            "Reapply \"" + subject.removePrefix("Revert \"").removeSuffix("\"") + "\""
        } else {
            "Revert \"$subject\""
        }
        val reversing = carried.mainline?.takeIf { commit.parents.size > 1 }?.let { commit.parents[it - 1] }
        return "$title\n\nThis reverts commit ${commit.id}" + (reversing?.let { ", reversing\nchanges made to $it" } ?: "") + ".\n"
    }

    /** The commits [name] stands for: one, or a range `a..b`, oldest first. */
    private suspend fun expand(name: String): List<ObjectId> {
        // A message search may hold `..` of its own, so it is one commit, not a range.
        val at = if (name.startsWith(":/") || "^{/" in name) -1 else name.indexOf("..")
        if (at < 0) return listOf(objects.commit(resolve(name)).id.also { remember(it) })
        val from = objects.commit(resolve(name.substring(0, at).ifEmpty { "HEAD" })).id
        val to = objects.commit(resolve(name.substring(at + 2).ifEmpty { "HEAD" })).id
        val excluded = reachable(listOf(from))
        val wanted = LinkedHashMap<ObjectId, Commit>()
        val waiting = ArrayDeque(listOf(to))
        while (waiting.isNotEmpty()) {
            val id = waiting.removeFirst()
            if (id in excluded || id in wanted || !objects.contains(id)) continue
            val commit = objects.commit(id)
            wanted[id] = commit
            waiting += commit.parents
        }
        // Parents before children, the oldest first among those ready, as git's walk reversed gives them.
        val ordered = ArrayList<ObjectId>()
        val placed = HashSet<ObjectId>()
        while (ordered.size < wanted.size) {
            val ready = wanted.values.filter { it.id !in placed && it.parents.all { p -> p !in wanted || p in placed } }
            // History that leads back to itself cannot be made with ids that are checked as kgit checks them; refuse it
            // rather than loop, should it ever be read.
            if (ready.isEmpty()) damaged("The history from ${wanted.keys.first()} leads back to itself")
            val next = ready.minWith(compareBy<Commit> { it.committer.at }.thenBy { it.id.toString() })
            ordered += next.id
            placed += next.id
        }
        ordered.forEach { remember(it) }
        return ordered
    }

    private suspend fun remember(id: ObjectId) {
        shortIds.getOrPut(id) { merges.abbreviate(id) }
        subjectsSeen.getOrPut(id) { todoSubject(objects.commit(id).message) }
    }

    private suspend fun reachable(from: List<ObjectId>): Set<ObjectId> {
        val seen = HashSet<ObjectId>()
        val waiting = ArrayDeque(from)
        while (waiting.isNotEmpty()) {
            val id = waiting.removeLast()
            if (!seen.add(id) || !objects.contains(id)) continue
            waiting += objects.commit(id).parents
        }
        return seen
    }

    private suspend fun currentHead(): ObjectId = when (val head = references.head()) {
        is Head.Branch -> head.id
        is Head.Detached -> head.id
        is Head.Unborn -> refused("The branch has no commit yet")
    }

    /** Puts what the stopped commit changed back as the branch has it, as `git reset --merge` does, and notes it as git does. */
    private suspend fun reset() {
        val tree = workTree ?: unsupported("A bare repository has nothing to reset")
        val writable = recording.writable()
        merges.resetTouched(tree, writable, clearMerge = true)
        sequencer.clearStopped(writable)
        val at = currentHead()
        writable.replace("$gitDirectory/ORIG_HEAD", "$at\n".encodeToByteArray())
        recording.configuredPerson()?.let { recording.updates().log("HEAD", at, at, it, "reset: moving to $at") }
    }

    internal companion object {
        private val EMPTY_TREE = ObjectId.parse("4b825dc642cb6eb9a060e54bf8d69288fbee4904")
        private val TRAILER = Regex("^[A-Za-z0-9-]+: .*$")

        /** A message as git tidies it after an edit: comment lines out, trailing spaces and blank lines at either end gone. */
        fun tidied(message: String): String {
            val lines = message.split('\n').filter { !it.startsWith("#") }.map { it.trimEnd() }
            val kept = ArrayList<String>()
            for (line in lines) if (!(line.isEmpty() && (kept.isEmpty() || kept.last().isEmpty()))) kept += line
            while (kept.isNotEmpty() && kept.last().isEmpty()) kept.removeAt(kept.lastIndex)
            return kept.joinToString("\n") + "\n"
        }
    }
}

/** How commits are cherry-picked or reverted; see [Picks.cherryPick]. */
class PickOptions(
    /** Whether to stage the changes without committing them, as `--no-commit` does; several are staged together. */
    val noCommit: Boolean = false,
    /** Whether a cherry-pick's message records where it came from, `(cherry picked from commit …)`, as `-x` does. */
    val recordOrigin: Boolean = false,
    /** For a merge commit, which parent's side is the change, counted from 1, as `--mainline` says. Needed for one. */
    val mainline: Int? = null,
    /** Whether a commit that was empty itself is applied as an empty commit, as `--allow-empty` does, rather than stopping. */
    val allowEmpty: Boolean = false,
    /** What becomes of a commit whose change the branch has already, as `--empty` says. */
    val empty: EmptyCommits = EmptyCommits.Stop,
    /** Who makes the commits, and when: from `user.name` and `user.email`, now, unless given. */
    val committer: Person? = null,
    /** Who a revert names as its author: [committer] unless given. A cherry-pick keeps the picked commit's author. */
    val author: Person? = null,
    /** How conflicts are written: `merge.conflictStyle`, or else [ConflictStyle.Merge], unless given. */
    val conflictStyle: ConflictStyle? = null,
    /** Whether a directory renamed on one side is followed: `merge.directoryRenames`, unless given. */
    val directoryRenames: DirectoryRenames? = null,
    /** Asked for proposals when a commit stops with conflicts; they come back in [PickResult.Stopped.proposals]. */
    val resolver: ConflictResolver? = null,
    /**
     * The options of git's default strategy, `-X`, as [MergeOptions.strategyOptions] takes them: none unless given. With
     * several commits they carry over to the rest, as git's sequencer keeps them, so git can carry on with them too.
     */
    val strategyOptions: StrategyOptions = StrategyOptions(),
    /** Functions for the merge drivers `.gitattributes` names, as [MergeOptions.drivers] takes them. */
    val drivers: Map<String, MergeDriver> = emptyMap(),
)

/** What becomes of a commit whose change the branch already has; see [PickOptions.empty]. */
enum class EmptyCommits {
    /** Stop at it, as git does unless told otherwise, for [Picks.skip] or [Picks.proceed]. */
    Stop,

    /** Leave it out and go on, as `--empty=drop` does. */
    Drop,

    /** Make it as an empty commit, as `--empty=keep` does. */
    Keep,
}

/** What a cherry-pick or revert did; see [Picks.cherryPick]. */
sealed interface PickResult {
    /** Every commit was applied; [commits] are the ones made, in order, which leaves out any dropped as empty. */
    class Applied internal constructor(val commits: List<Commit>) : PickResult {
        override fun toString(): String = "Applied ${commits.size}"
    }

    /** Applied and staged, not committed, as asked; [message] is the last one's, in `MERGE_MSG`. */
    class Staged internal constructor(val message: String) : PickResult {
        override fun toString(): String = "Staged, not committed"
    }

    /**
     * Stopped at [commit], being reverted when [reverting]: with [conflicts] to resolve and stage, or, when [empty], as
     * a commit whose change the branch has already. [applied] are the commits made before it. [Picks.proceed],
     * [Picks.skip] or [Picks.abort] carry on; [proposals] are what [PickOptions.resolver] proposed, for [Merges.accept].
     */
    class Stopped internal constructor(
        val commit: ObjectId,
        val reverting: Boolean,
        val empty: Boolean,
        val conflicts: List<Conflict>,
        val notes: List<String>,
        val proposals: List<CheckedProposal>,
        val applied: List<Commit>,
    ) : PickResult {
        override fun toString(): String = "Stopped at $commit" + if (empty) ", which is empty" else ", ${conflicts.size} conflicts"
    }
}

/** A cherry-pick or revert in progress, git's or kgit's; see [Picks.inProgress]. */
class PickInProgress internal constructor(
    /** Whether it reverts, rather than cherry-picks. */
    val reverting: Boolean,
    /** The commit stopped at, or null when it was made and the rest wait for [Picks.proceed]. */
    val stoppedAt: ObjectId?,
    /** The commits left after it, in order. */
    val remaining: List<ObjectId>,
    /** The message proposed for the stopped commit, `MERGE_MSG`. */
    val message: String?,
) {
    override fun toString(): String = (if (reverting) "Revert" else "Cherry-pick") + (stoppedAt?.let { " stopped at $it" } ?: "") + ", ${remaining.size} left"
}
