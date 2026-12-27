package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Config
import com.oddlyclever.kgit.internal.ContentSettings
import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.MergeFiles
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.Sequencer
import com.oddlyclever.kgit.internal.Similarity
import com.oddlyclever.kgit.internal.SimpleMerge
import com.oddlyclever.kgit.internal.Subtrees
import com.oddlyclever.kgit.internal.TextMerge
import com.oddlyclever.kgit.internal.TreeFile
import com.oddlyclever.kgit.internal.TreeMerge
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.removeFromWorkTree
import com.oddlyclever.kgit.internal.replace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Merging another branch, tag or commit into the one checked out, as `git merge` does. See [Repository.merges], and
 * [Repository.pull] for fetching and merging at once.
 *
 * ```kotlin
 * when (val result = repository.merges.merge("topic")) {
 *     is MergeResult.Conflicted -> for (conflict in result.conflicts) {
 *         // Show conflict.base, .ours and .theirs, write the resolution to the file, then:
 *         repository.index.stage(conflict.path)
 *     }
 *     else -> println(result)
 * }
 * // Once every conflict is staged, the commit finishes the merge.
 * repository.commits.create(repository.merges.inProgress()!!.message, author = me)
 * ```
 *
 * The merge is the one git's default strategy makes, unless [MergeOptions.strategy] names another: the two sides are
 * combined against their best common ancestor, several of which are first merged into one; files renamed on one side
 * are followed; text changed in different places is combined line by line, with the changed lines found by
 * [DiffAlgorithm.Histogram], as git's merge finds them; and what cannot be combined stops the merge with conflicts, left
 * in the index, the working tree and git's own merge files as git leaves them, so that git can finish what kgit began
 * and the other way round. [MergeOptions.strategyOptions] takes git's `-X` options, and `.gitattributes` `merge=` its
 * merge drivers, git's own or [MergeOptions.drivers] in place of a program.
 *
 * Several branches merge at once, as an octopus, through `merge(listOf(...))`.
 *
 * Conflicts can also be handed to a [ConflictResolver], through [MergeOptions.resolver] or [resolve], which proposes
 * resolutions that kgit checks and [accept] writes and stages; see [RulesResolver] for the one kgit ships.
 */
class Merges internal constructor(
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
    private val repositoryFiles: RepositoryFiles,
    private val history: () -> History,
    private val resolve: suspend (String) -> ObjectId,
) {
    private val files get() = MergeFiles(storage, gitDirectory, limits)

    /**
     * Merges [source], a branch, remote branch, tag or commit by name, id or anything else [Repository.resolve] reads,
     * into the branch checked out, as `git merge` does. A merge of `topic~2` or `topic^` is named, as git names it,
     * "branch 'topic' (early part)".
     *
     * Where the branch already has [source], nothing changes: [MergeResult.UpToDate]. Where [source] has the branch,
     * the branch moves forward to it, unless [MergeOptions.fastForward] says otherwise: [MergeResult.FastForwarded].
     * Otherwise the two are combined, and either make a merge commit, [MergeResult.Merged], or, with
     * [MergeOptions.commit] false, are staged for one, [MergeResult.Staged]; or the merge stops with
     * [MergeResult.Conflicted], with the conflicts in the index at stages 1 to 3 and in the working tree with markers,
     * styled by [MergeOptions.conflictStyle] or else `merge.conflictStyle`.
     *
     * Work that is not committed is never lost. A merge that has to combine the two is refused while anything is
     * staged, as git's is; a change not staged to a file the merge would change, or a file git does not track where the
     * merge would write one, refuses it too, and nothing is written. A move forward is refused only by work in its way,
     * as a checkout is. Changes not staged to other files are carried through either, as git carries them.
     *
     * A merge that stops, or is not committed, leaves `MERGE_HEAD`, `MERGE_MSG` and `MERGE_MODE` as git writes them,
     * and `ORIG_HEAD` at the commit the branch was at. [Commits.create] finishes it; [abort] abandons it.
     *
     * [MergeOptions.strategy] chooses how the two are combined, `pull.twohead` or else [MergeStrategy.Ort] unless
     * given; [MergeStrategy.Ours] and [MergeStrategy.Subtree] make a merge commit even where the branch could move
     * forward, as git's do, and [MergeStrategy.Resolve] first tries git's really trivial merge, which the reflog calls an
     * in-index merge. [MergeOptions.strategyOptions] are git's `-X` options.
     *
     * @throws GitException [GitFailure.Conflict] naming the paths in the way, with nothing written, or when a merge,
     *   cherry-pick or revert is in progress already or a conflict is not resolved, or when a strategy cannot merge
     *   them, as [MergeStrategy.Ours] and [MergeStrategy.Resolve] cannot with changes staged and
     *   [MergeStrategy.Octopus] cannot one branch that is not trivially merged; [GitFailure.Refused] when the two
     *   have no common history and [MergeOptions.allowUnrelatedHistories] is false, or when only a fast-forward was allowed and none is possible;
     *   [GitFailure.NotFound] when [source] names nothing; [GitFailure.Unsupported] in a bare repository; and the
     *   failures of reading the repository. A merge commit needs a committer: given in [MergeOptions.committer], or
     *   from `user.name` and `user.email`, or the merge is refused with [IllegalArgumentException] before anything is
     *   written.
     */
    suspend fun merge(source: String, options: MergeOptions = MergeOptions()): MergeResult = merge(listOf(source), options)

    /**
     * Merges [sources], one or several branches, tags or commits, into the branch checked out, as `git merge a b c`
     * does; with one, as [merge] does with it.
     *
     * Those another of them, or the branch, already has are left out first, as git leaves them out: with none left,
     * nothing changes; with one, it is merged as one. Several are merged by [MergeStrategy.Octopus] unless
     * [MergeOptions.strategy] or `pull.octopus` names another, into one commit with each as a parent, named as git names
     * it, `Merge branches 'a' and 'b'`. The branch is not a parent where one of them already has it, unless
     * [MergeOptions.fastForward] is [FastForward.Never].
     *
     * @throws GitException as [merge] does, and [GitFailure.Conflict] when the strategy cannot merge them, as an octopus
     *   whose branch before the last conflicts, with nothing written.
     */
    suspend fun merge(sources: List<String>, options: MergeOptions = MergeOptions()): MergeResult =
        // git's merge never updates submodules, `submodule.recurse` or not; kgit does when asked.
        mergeAll(sources, options).also { afterMerge(it, options.recurseSubmodules ?: false) }

    private suspend fun mergeAll(sources: List<String>, options: MergeOptions): MergeResult = withContext(Dispatchers.Default) {
        require(sources.isNotEmpty()) { "A merge needs something to merge" }
        val given = sources.map { objects.commit(resolve(it)).id to it }
        if (given.size == 1) {
            val (commit, source) = given.single()
            return@withContext merging(commit, source, describe(source), "merge $source", options)
        }
        val head = references.head()
        val ours = (head as? Head.Branch)?.id ?: (head as? Head.Detached)?.id
        // Those another one, or the branch, already has are left out, as git's merge reduces its heads.
        val all = listOfNotNull(ours?.let { it to HEAD_MARK }) + given
        val reaches = all.map { it.first }.distinct().associateWith { ancestors(listOf(it), emptySet()) }
        val independent = ArrayList<Pair<ObjectId, String>>()
        for ((i, item) in all.withIndex()) {
            if (all.subList(0, i).any { it.first == item.first }) continue
            if (all.any { other -> other.first != item.first && item.first in reaches.getValue(other.first) }) continue
            independent += item
        }
        val subsumed = ours != null && independent.none { it.first == ours }
        val remotes = independent.filter { it.first != ours }
        if (remotes.isEmpty()) {
            // git notes where the branch was even so.
            if (ours != null) (storage as? WritableGitStorage)?.replace("$gitDirectory/ORIG_HEAD", "$ours\n".encodeToByteArray())
            return@withContext MergeResult.UpToDate
        }
        if (remotes.size == 1) {
            val (commit, source) = remotes.single()
            return@withContext merging(commit, source, describe(source), "merge $source", options)
        }
        octopus(remotes, subsumed, options)
    }

    /**
     * Updates the submodules after a merge that moved `HEAD`: when [recurse] says, or, when it is null, as
     * `submodule.recurse` says, as `git pull` reads it.
     */
    internal suspend fun afterMerge(result: MergeResult, recurse: Boolean?) {
        if (result is MergeResult.Merged || result is MergeResult.FastForwarded) this.recurse?.invoke(recurse)
    }

    /** Updates the submodules; set by the repository. */
    internal var recurse: (suspend (Boolean?) -> Unit)? = null

    /** The merge [Repository.pull] makes: [commit], named [label] in markers, [what] in the message, [reflog] in the reflog. */
    internal suspend fun merging(commit: ObjectId, label: String, what: String, reflog: String, options: MergeOptions): MergeResult {
        val tree = workTree ?: unsupported("A bare repository has no working tree to merge in")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val config = index.currentConfig()
        val style = options.conflictStyle ?: when (config["merge.conflictstyle"]?.lowercase()) {
            "diff3" -> ConflictStyle.Diff3
            "zdiff3" -> ConflictStyle.ZealousDiff3
            else -> ConflictStyle.Merge
        }
        val strategy = options.strategy ?: config["pull.twohead"]?.let(::strategyNamed) ?: MergeStrategy.Ort
        // `ours` and `subtree` always make a merge commit, as git's do.
        val fastForward = if (strategy == MergeStrategy.Ours || strategy == MergeStrategy.Subtree) FastForward.Never else options.fastForward
        var toCommit: String? = null
        var made = "Merge made by the '${strategy.gitName}' strategy."
        val result = index.writing.withLock {
            if (files.heads().isNotEmpty()) conflict("A merge is in progress already: finish it with a commit, or abort it")
            val picking = Sequencer(storage, gitDirectory, limits)
            if (picking.stopped() != null || picking.active()) conflict("A cherry-pick or revert is in progress: carry on with it, skip, or abort it")
            val before = index.read()
            val unresolved = before.entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
            if (unresolved.isNotEmpty()) conflict("These have conflicts that are not resolved: ${unresolved.joinToString(", ")}")
            val head = references.head()
            val ours = when (head) {
                is Head.Branch -> head.id
                is Head.Detached -> head.id
                is Head.Unborn -> null
            }
            val updates = recording.updates()
            val who = options.committer ?: recording.configuredPerson()
            if (ours == null) {
                // A branch with no commit yet simply takes the other's.
                if (fastForward == FastForward.Never) refused("The branch has no commit yet to make a merge commit on")
                checkout.update(tree, "Merging $label", commit, false) {
                    head as Head.Unborn
                    updates.update(head.name, null, commit, who?.let { it to "$reflog: Fast-forward" })
                    who?.let { updates.log("HEAD", null, commit, it, "$reflog: Fast-forward") }
                }
                return@withLock MergeResult.FastForwarded(null, commit)
            }
            // git notes where the branch was before it looks any further, even when nothing comes of it.
            writable.replace("$gitDirectory/ORIG_HEAD", "$ours\n".encodeToByteArray())
            if (ours == commit) return@withLock MergeResult.UpToDate
            val bases = mergeBases(ours, commit)
            if (commit in bases) return@withLock MergeResult.UpToDate
            if (bases == listOf(ours) && fastForward != FastForward.Never) {
                checkout.update(tree, "Merging $label", commit, false) {
                    when (head) {
                        is Head.Branch -> {
                            updates.update(head.name, ours, commit, who?.let { it to "$reflog: Fast-forward" })
                            who?.let { updates.log("HEAD", ours, commit, it, "$reflog: Fast-forward") }
                        }
                        else -> updates.update("HEAD", ours, commit, who?.let { it to "$reflog: Fast-forward" })
                    }
                }
                return@withLock MergeResult.FastForwarded(ours, commit)
            }
            if (fastForward == FastForward.Only) refused("Merging $label is not possible as a fast-forward: the branch has commits it does not")
            if (bases.isEmpty() && !options.allowUnrelatedHistories) refused("$label has no history in common with the branch, and git refuses to merge unrelated histories unless told to")
            if (options.commit && who == null) throw IllegalArgumentException("A merge commit needs a committer: give one, or set user.name and user.email")

            val baseFiles: Map<String, TreeFile>
            val baseLabel: String
            when (bases.size) {
                0 -> { baseFiles = emptyMap(); baseLabel = "empty tree" }
                1 -> { baseFiles = index.filesOf(bases[0]); baseLabel = abbreviate(bases[0]) }
                else -> { baseFiles = virtualBase(bases, 1, style, options.directoryRenames ?: configuredDirectoryRenames(config)); baseLabel = "merged common ancestors" }
            }
            val oursFiles = index.filesOf(ours)
            var theirsFiles = index.filesOf(commit)
            val directories = options.directoryRenames ?: configuredDirectoryRenames(config)
            val staged = before.entries.associate { it.pathText to (it.fileMode to it.id) }
            val stagedChanges = (staged.keys + oursFiles.keys).filter { staged[it] != oursFiles[it] }
            // git's `ours`, `resolve` and `octopus` start only from an index that is what the branch has.
            if (strategy in setOf(MergeStrategy.Ours, MergeStrategy.Resolve, MergeStrategy.Octopus) && stagedChanges.isNotEmpty()) {
                conflict("Merge with strategy ${strategy.gitName} failed: these have changes staged, which the merge would overwrite: ${stagedChanges.sorted().joinToString(", ")}")
            }
            val outcome = when (strategy) {
                MergeStrategy.Ours -> TreeMerge.Outcome().also { it.clean.putAll(oursFiles) }
                MergeStrategy.Resolve, MergeStrategy.Octopus -> {
                    val baseTrees = bases.map { index.filesOf(it) }
                    val simple = SimpleMerge(objects, style, "HEAD", label)
                    // git tries a really trivial merge first, which only takes what one side changed.
                    val trivial = bases.size == 1 && options.commit && fastForward != FastForward.Only && trivial(baseTrees[0], oursFiles, theirsFiles)
                    when {
                        trivial -> {
                            made = "In-index merge"
                            simple.merge(baseTrees, oursFiles, theirsFiles)
                        }
                        strategy == MergeStrategy.Octopus -> conflict("Merge with strategy octopus failed: it merges two branches at least")
                        bases.isEmpty() -> conflict("Merge with strategy resolve failed: $label has no history in common with the branch")
                        else -> simple.merge(baseTrees, oursFiles, theirsFiles)
                    }
                }
                else -> {
                    val shifting = options.strategyOptions.subtree ?: if (strategy == MergeStrategy.Subtree) "" else null
                    var shiftedBase = baseFiles
                    if (shifting != null) {
                        val subtrees = Subtrees(objects)
                        val oursTree = objects.commit(ours).tree
                        suspend fun shift(other: ObjectId) = if (shifting.isEmpty()) subtrees.guess(oursTree, other) else subtrees.by(oursTree, other, shifting)
                        val theirsShift = shift(objects.commit(commit).tree)
                        theirsFiles = subtrees.apply(theirsShift, theirsFiles, oursFiles)
                        if (bases.size == 1) {
                            val baseShift = shift(objects.commit(bases[0]).tree)
                            shiftedBase = subtrees.apply(baseShift, baseFiles, oursFiles)
                        }
                    }
                    val settings = contentSettings(options.strategyOptions, options.drivers, config, tree)
                    TreeMerge(objects, style, "HEAD", baseLabel, label, directoryRenames = directories, settings = settings).merge(shiftedBase, oursFiles, theirsFiles)
                }
            }
            // As git's merge strategy demands: nothing staged at all. A staged change the merge would overwrite is
            // refused as any work in its way is; one elsewhere, as git refuses it, after noting HEAD did not move.
            val touched = outcome.stages.keys + outcome.shown.keys + outcome.clean.filter { (path, file) -> oursFiles[path] != file }.keys +
                oursFiles.keys.filter { it !in outcome.clean && it !in outcome.shown }
            if (stagedChanges.isNotEmpty() && stagedChanges.none { it in touched }) {
                who?.let { updates.log("HEAD", ours, ours, it, "$reflog: updating HEAD") }
                conflict("Merging $label would lose work that is staged and not committed, in: ${stagedChanges.sorted().joinToString(", ")}")
            }

            write(tree, writable, before, oursFiles, outcome, "Merging $label")
            val into = if (head is Head.Branch) head.name.removePrefix("refs/heads/") else "HEAD"
            val message = options.message ?: ("Merge $what" + if (into in QUIET_DESTINATIONS) "" else " into $into")
            val conflicted = outcome.stages.keys.sorted()
            val stops = conflicted.isNotEmpty() || outcome.unclean
            val proposed = if (!stops) "$message\n" else "$message\n\n# Conflicts:\n" + conflicted.joinToString("") { "#\t$it\n" }
            files.write(writable, listOf(commit), proposed, fastForward == FastForward.Never)
            when {
                stops -> MergeResult.Conflicted(conflicted.map { conflict(it, outcome.stages.getValue(it), style, label, baseLabel) }, outcome.notes.toList())
                !options.commit -> MergeResult.Staged(message)
                else -> {
                    toCommit = message
                    null
                }
            }
        }
        if (result is MergeResult.Conflicted && options.resolver != null) {
            val head = references.head()
            val ours = (head as? Head.Branch)?.id ?: (head as Head.Detached).id
            return MergeResult.Conflicted(result.conflicts, result.notes, propose(options.resolver, result.conflicts, ours, listOf(commit), style))
        }
        if (result != null) return result
        val committer = options.committer ?: recording.configuredPerson()!!
        val commitMade = commits.make(toCommit!!, options.author ?: committer, committer, amend = false, allowEmpty = true, reflog = "$reflog: $made")
        return MergeResult.Merged(commitMade)
    }

    /**
     * Several branches merged into the one checked out, [remotes] in order, as `git merge` merges them with the
     * strategy [MergeOptions.strategy] or `pull.octopus` names, [MergeStrategy.Octopus] unless one does.
     */
    internal suspend fun octopus(remotes: List<Pair<ObjectId, String>>, subsumed: Boolean, options: MergeOptions, reflogAction: String? = null): MergeResult {
        val tree = workTree ?: unsupported("A bare repository has no working tree to merge in")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val config = index.currentConfig()
        val style = options.conflictStyle ?: configuredStyle()
        val strategy = options.strategy ?: config["pull.octopus"]?.let(::strategyNamed) ?: MergeStrategy.Octopus
        if (strategy != MergeStrategy.Octopus && strategy != MergeStrategy.Ours) {
            conflict("Merge with strategy ${strategy.gitName} failed: it merges one branch at a time, and ${remotes.size} were given")
        }
        val fastForward = if (strategy == MergeStrategy.Ours) FastForward.Never else options.fastForward
        if (fastForward == FastForward.Only) refused("Merging ${remotes.size} branches is not possible as a fast-forward")
        var toCommit: String? = null
        val names = remotes.map { it.second }
        val reflog = reflogAction ?: "merge ${names.joinToString(" ")}"
        val result = index.writing.withLock {
            if (files.heads().isNotEmpty()) conflict("A merge is in progress already: finish it with a commit, or abort it")
            val picking = Sequencer(storage, gitDirectory, limits)
            if (picking.stopped() != null || picking.active()) conflict("A cherry-pick or revert is in progress: carry on with it, skip, or abort it")
            val before = index.read()
            val unresolved = before.entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
            if (unresolved.isNotEmpty()) conflict("These have conflicts that are not resolved: ${unresolved.joinToString(", ")}")
            val head = references.head()
            val ours = when (head) {
                is Head.Branch -> head.id
                is Head.Detached -> head.id
                is Head.Unborn -> refused("A branch with no commit yet can take exactly one commit to merge")
            }
            val who = options.committer ?: recording.configuredPerson()
            if (options.commit && who == null) throw IllegalArgumentException("A merge commit needs a committer: give one, or set user.name and user.email")
            writable.replace("$gitDirectory/ORIG_HEAD", "$ours\n".encodeToByteArray())
            val oursFiles = index.filesOf(ours)
            val staged = before.entries.associate { it.pathText to (it.fileMode to it.id) }
            val stagedChanges = (staged.keys + oursFiles.keys).filter { staged[it] != oursFiles[it] }
            if (stagedChanges.isNotEmpty()) {
                conflict("Merge with strategy ${strategy.gitName} failed: these have changes staged, which the merge would overwrite: ${stagedChanges.sorted().joinToString(", ")}")
            }
            val outcome = if (strategy == MergeStrategy.Ours) {
                TreeMerge.Outcome().also { it.clean.putAll(oursFiles) }
            } else {
                // Each branch in turn into what the ones before made, as git's octopus merges them: the first ones
                // that only move the branch forward do, and only the last may leave conflicts.
                var merged = listOf(ours)
                var result: TreeMerge.Outcome = TreeMerge.Outcome().also { it.clean.putAll(oursFiles) }
                var forward = true
                var failed: String? = null
                for ((commit, name) in remotes) {
                    if (failed != null) conflict("Merge with strategy octopus failed: merging $failed left conflicts, and only the last branch of an octopus may")
                    val common = mergeBasesOfMany(commit, merged)
                    if (commit in common) continue
                    if (forward && common == merged) {
                        merged = listOf(commit)
                        result = TreeMerge.Outcome().also { it.clean.putAll(index.filesOf(commit)) }
                        continue
                    }
                    forward = false
                    result = SimpleMerge(objects, style, "HEAD", name).merge(common.map { index.filesOf(it) }, HashMap(result.clean), index.filesOf(commit))
                    if (result.stages.isNotEmpty()) failed = name
                    merged = merged + commit
                }
                result
            }
            write(tree, writable, before, oursFiles, outcome, "Merging ${names.joinToString(", ")}")
            val into = if (head is Head.Branch) head.name.removePrefix("refs/heads/") else "HEAD"
            val message = options.message ?: ("Merge " + mergeTitle(names.map { describe(it) }) + if (into in QUIET_DESTINATIONS) "" else " into $into")
            val conflicted = outcome.stages.keys.sorted()
            val proposed = if (conflicted.isEmpty()) "$message\n" else "$message\n\n# Conflicts:\n" + conflicted.joinToString("") { "#\t$it\n" }
            files.write(writable, remotes.map { it.first }, proposed, fastForward == FastForward.Never)
            when {
                conflicted.isNotEmpty() -> MergeResult.Conflicted(conflicted.map { conflict(it, outcome.stages.getValue(it), style, names.last(), "base") }, outcome.notes.toList())
                !options.commit -> MergeResult.Staged(message)
                else -> {
                    toCommit = message
                    null
                }
            }
        }
        if (result != null) return result
        val committer = options.committer ?: recording.configuredPerson()!!
        val made = commits.make(
            toCommit!!, options.author ?: committer, committer, amend = false, allowEmpty = true,
            reflog = "$reflog: Merge made by the '${strategy.gitName}' strategy.", withoutHead = subsumed && fastForward != FastForward.Never,
        )
        return MergeResult.Merged(made)
    }

    /**
     * What a merge commit's title names its branches, as git groups them: `branch 'a'`, `branches 'a' and 'b'`, then
     * remote-tracking branches, tags and commits, each kind joined with commas and an `and` before the last.
     */
    private fun mergeTitle(described: List<String>): String {
        val kinds = listOf("branch" to "branches", "remote-tracking branch" to "remote-tracking branches", "tag" to "tags", "commit" to "commits")
        val groups = kinds.map { (one, many) ->
            val items = described.filter { it.substringBefore(" '") == one }.map { it.substring(one.length + 1) }
            when (items.size) {
                0 -> null
                1 -> "$one ${items.single()}"
                else -> "$many ${items.dropLast(1).joinToString(", ")} and ${items.last()}"
            }
        }
        return groups.filterNotNull().joinToString(", ")
    }

    /** The best common ancestors of [one] and the commits [many] together, as `git merge-base --all one many…` finds them. */
    private suspend fun mergeBasesOfMany(one: ObjectId, many: List<ObjectId>): List<ObjectId> {
        if (many.size == 1) return mergeBases(one, many.single())
        val ofOne = ancestors(listOf(one), emptySet())
        val ofMany = ancestors(many, emptySet())
        val common = ofOne.filter { it in ofMany }.toSet()
        val best = common.filter { c -> common.none { d -> d != c && c in ancestors(listOf(d), emptySet()) } }
        val times = best.associateWith { objects.commit(it).committer.at.epochSeconds }
        return best.sortedWith(compareBy<ObjectId> { times.getValue(it) }.thenBy { it.toString() })
    }

    /** Whether nothing in the merge needs more than one side's version, as git's really trivial in-index merge asks. */
    private fun trivial(base: Map<String, TreeFile>, ours: Map<String, TreeFile>, theirs: Map<String, TreeFile>): Boolean {
        for (path in base.keys + ours.keys + theirs.keys) {
            val b = base[path]
            val o = ours[path]
            val t = theirs[path]
            if (o == t) continue
            // A removal against an unchanged file, or one side's change against a removal, is not trivial to git.
            if (b != null && (o == null || t == null)) return false
            if (b != null && o != b && t != b) return false
            if (b == null && o != null && t != null) return false
        }
        return true
    }

    /** The strategy git's configuration names, or null for one it does not know, which git then refuses later. */
    private fun strategyNamed(name: String): MergeStrategy? = try {
        MergeStrategy.parse(name.trim().split(' ', '\t').first())
    } catch (e: IllegalArgumentException) {
        null
    }

    /** How the merge treats what both sides changed: [options], `.gitattributes` in [tree], and the configuration. */
    internal suspend fun contentSettings(options: StrategyOptions, drivers: Map<String, MergeDriver>, config: Config, tree: String?): ContentSettings {
        val rules = tree?.let { index.rules(it, StatusOptions()) }
        val renamesSetting = (config["merge.renames"] ?: config["diff.renames"])?.trim()?.lowercase()
        val renamesOn = renamesSetting == null || renamesSetting !in setOf("false", "no", "off", "0", "")
        val renormalize = options.renormalize ?: (config["merge.renormalize"]?.trim()?.lowercase() in setOf("true", "yes", "on", "1"))
        val configured = HashMap<String, String?>()
        for (key in config.keys) {
            if (!key.startsWith("merge.") || !key.endsWith(".driver")) continue
            val name = key.removePrefix("merge.").removeSuffix(".driver")
            if (name.isEmpty()) continue
            configured[name] = config["merge.$name.recursive"]
        }
        return ContentSettings(
            favor = options.favor,
            normalize = TextMerge.whitespace(options.ignoreAllSpace, options.ignoreSpaceChange, options.ignoreSpaceAtEol, options.ignoreCrAtEol),
            algorithm = options.diffAlgorithm ?: DiffAlgorithm.Histogram,
            renames = options.renames && renamesOn,
            renameScore = options.renameThreshold?.let { Similarity.WHOLE / 100 * it } ?: Similarity.RENAME,
            renormalize = if (renormalize && rules != null) rules::renormalize else null,
            attributes = rules?.let { r -> { path: String -> r.attributes.of(path) } },
            drivers = drivers,
            defaultDriver = config["merge.default"],
            configuredDrivers = configured,
        )
    }

    /**
     * The merge in progress, git's or kgit's, or null when there is none.
     *
     * @throws GitException [GitFailure.Damaged] when git's merge files are not as git writes them.
     */
    suspend fun inProgress(): MergeInProgress? = withContext(Dispatchers.Default) {
        val heads = files.heads()
        if (heads.isEmpty()) null else MergeInProgress(heads, files.message().orEmpty(), files.noFastForward())
    }

    /**
     * Each path left in conflict in the index, by any merge, git's included, with its common ancestor's, our and their
     * version, and for text, the hunks that conflict.
     *
     * The hunks are found again from the three versions, with [style], or else `merge.conflictStyle`: they are where the
     * merge put them, whatever the file holds now.
     *
     * @throws GitException the failures of [Index.entries].
     */
    suspend fun conflicts(style: ConflictStyle? = null): List<Conflict> = withContext(Dispatchers.Default) {
        val chosen = style ?: when (index.currentConfig()["merge.conflictstyle"]?.lowercase()) {
            "diff3" -> ConflictStyle.Diff3
            "zdiff3" -> ConflictStyle.ZealousDiff3
            else -> ConflictStyle.Merge
        }
        val heads = files.heads()
        val theirsLabel = heads.firstOrNull()?.toString() ?: "theirs"
        val staged = index.read().entries.filter { it.stage != 0 }.groupBy { it.pathText }
        staged.keys.sorted().map { path ->
            val sides = arrayOfNulls<TreeFile>(3)
            for (entry in staged.getValue(path)) sides[entry.stage - 1] = entry.fileMode to entry.id
            conflict(path, sides, chosen, theirsLabel, null)
        }
    }

    /**
     * Abandons the merge in progress, as `git merge --abort` does: each file the merge changed goes back to what the
     * branch has, in the index and the working tree, and the merge's state is cleared. Changes to files the merge did
     * not touch, which were carried through it, are kept.
     *
     * @throws GitException [GitFailure.Refused] when no merge is in progress; [GitFailure.Unsupported] in a bare
     *   repository; and the failures of reading the repository.
     */
    suspend fun abort(): Unit = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no merge to abort")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        if (files.heads().isEmpty()) refused("There is no merge to abort")
        resetTouched(tree, writable, clearMerge = true)
        // As `git reset --merge` records it.
        val at = (references.head() as? Head.Branch)?.id ?: (references.head() as? Head.Detached)?.id
        val who = recording.configuredPerson()
        if (at != null && who != null) recording.updates().log("HEAD", at, at, who, "reset: moving to HEAD")
    }

    /**
     * Puts each path the index or a conflict has differently from `HEAD` back as `HEAD` has it, in the index and the
     * working tree, as `git reset --merge` does after a merge, cherry-pick or revert stopped; with [clearMerge], the
     * merge's files go too. Changes not staged to other files are kept.
     */
    /** The paths [resetTouched] would put back: those in conflict, and those staged other than as `HEAD` has them. */
    internal suspend fun touched(): Set<String> {
        val before = index.read()
        val head = index.headFiles()
        val entries = before.entries.filter { it.stage == 0 }.associateBy { it.pathText }
        val conflicted = before.entries.filter { it.stage != 0 }.map { it.pathText }.toSet()
        return (entries.keys + conflicted + head.keys).filter { path ->
            path in conflicted || entries[path]?.let { it.fileMode to it.id } != head[path]
        }.toSet()
    }

    internal suspend fun resetTouched(tree: String, writable: WritableGitStorage, clearMerge: Boolean) {
        index.writing.withLock {
            val before = index.read()
            val head = index.headFiles()
            val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
            val conflicted = before.entries.filter { it.stage != 0 }.map { it.pathText }.toSet()
            val touched = (entries.keys + conflicted + head.keys).filter { path ->
                path in conflicted || entries[path]?.let { it.fileMode to it.id } != head[path]
            }.sorted()
            val rules = index.rules(tree, StatusOptions())
            val writes = ArrayList<String>()
            for (path in touched) {
                entries.remove(path)
                if (path in head) {
                    writes += path
                } else {
                    writable.removeFromWorkTree(location(tree, path))
                    checkout.pruneEmpty(writable, tree, path)
                }
            }
            objects.prefetch(writes.mapNotNull { head[it]?.takeIf { (mode, _) -> mode != FileMode.Submodule }?.second })
            checkout.foretell(rules, tree, writes, head)
            checkout.writeAll(writable, rules, tree, writes, head, entries)
            checkout.sparsen(writable, rules, tree, entries)
            index.write(IndexFile(before.version, entries.values.sortedWith(RawEntry.order)))
            if (clearMerge) files.clear(writable)
        }
    }

    /** Writes [outcome] to the index and the working tree, refusing first if that would lose work. */
    internal suspend fun write(
        tree: String,
        writable: WritableGitStorage,
        before: IndexFile,
        head: Map<String, TreeFile>,
        outcome: TreeMerge.Outcome,
        doing: String,
    ) {
        val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
        val rules = index.rules(tree, StatusOptions())
        val stamp = storage.stat("$gitDirectory/index")?.modified ?: 0
        // What the merge changes from what the branch has.
        val writes = HashMap<String, TreeFile>()
        for ((path, file) in outcome.clean) if (head[path] != file) writes[path] = file
        for ((path, file) in outcome.shown) writes[path] = file
        val removals = head.keys.filter { it !in outcome.clean && it !in outcome.shown }
        val changed = (writes.keys + removals + outcome.stages.keys).sorted()

        val inTheWay = ArrayList<String>()
        for (path in changed) {
            val entry = entries[path]
            val staged = entry?.let { it.fileMode to it.id }
            if (staged != head[path]) {
                inTheWay += path
                continue
            }
            if (entry != null) {
                if (rules.compare(path, entry, stamp) != Change.Unchanged) inTheWay += path
                continue
            }
            // Not tracked: a file there that the merge would write over, unless it is ignored or holds that already.
            val wanted = writes[path] ?: continue
            when (storage.stat(location(tree, path))?.kind) {
                null -> {}
                StorageKind.Directory -> if (checkout.holdsWork(tree, path, entries, rules)) inTheWay += path
                else -> if (!rules.ignoredPath(path) && !checkout.sameAs(rules, tree, path, wanted)) inTheWay += path
            }
        }
        if (inTheWay.isNotEmpty()) conflict("$doing would lose work that is not committed, in: ${inTheWay.distinct().sorted().joinToString(", ")}")

        objects.prefetch(writes.values.filter { it.first != FileMode.Submodule }.map { it.second })
        checkout.foretell(rules, tree, writes.keys.sorted(), writes, changed.filter { it !in writes })
        for (path in changed) {
            if (path in writes) continue
            if (storage.stat(location(tree, path)) != null) writable.removeFromWorkTree(location(tree, path))
            entries.remove(path)
            checkout.pruneEmpty(writable, tree, path)
        }
        checkout.writeAll(writable, rules, tree, writes.keys.sorted(), writes, entries)
        val stages = ArrayList<RawEntry>()
        for ((path, sides) in outcome.stages) {
            entries.remove(path)
            sides.forEachIndexed { i, side ->
                if (side != null) stages += RawEntry(path.encodeToByteArray(), RawEntry.modeOf(side.first), side.second, i + 1)
            }
        }
        // A sparse checkout keeps out what was merged cleanly where its patterns leave it out; a conflict stays out.
        checkout.sparsen(writable, rules, tree, entries)
        index.write(IndexFile(before.version, (entries.values + stages).sortedWith(RawEntry.order)))
    }

    /** One conflict, with what its hunks are when its sides are text. */
    internal suspend fun conflict(path: String, sides: Array<TreeFile?>, style: ConflictStyle, theirsLabel: String, baseLabel: String?): Conflict {
        val (b, o, t) = Triple(sides[0], sides[1], sides[2])
        val kind = when {
            b != null && o != null && t != null -> ConflictKind.BothModified
            o != null && t != null -> ConflictKind.BothAdded
            b != null && t != null -> ConflictKind.RemovedByUs
            b != null && o != null -> ConflictKind.RemovedByThem
            o != null -> ConflictKind.AddedByUs
            t != null -> ConflictKind.AddedByThem
            else -> ConflictKind.BothRemoved
        }
        fun side(file: TreeFile?) = file?.let { (mode, id) -> ConflictSide(mode, id) { (objects.read(id) as? Blob)?.bytes ?: damaged("$id is not a file's contents") } }
        val hunks = if (o != null && t != null && listOf(b, o, t).all { it == null || TreeMerge.kind(it.first) == 0 }) {
            val bytes = listOf(b, o, t).map { it?.let { (objects.read(it.second) as? Blob)?.bytes } ?: ByteArray(0) }
            if (bytes.any(TreeMerge::binary)) emptyList() else hunks(TextMerge(bytes[0], bytes[1], bytes[2], DiffAlgorithm.Histogram, style), style)
        } else {
            emptyList()
        }
        return Conflict(path, kind, side(b), side(o), side(t), hunks)
    }

    private fun hunks(merge: TextMerge, style: ConflictStyle): List<ConflictHunk> {
        val found = ArrayList<ConflictHunk>()
        var line = 1
        for (region in merge.regions) {
            if (!region.conflict) {
                line += if (region.takes == 2) region.tEnd - region.tStart else region.oEnd - region.oStart
                continue
            }
            fun text(lines: List<ByteArray>) = lines.map { it.decodeToString().removeSuffix("\n").removeSuffix("\r") }
            val base = text(merge.b.subList(region.bStart, region.bEnd))
            val ours = text(merge.o.subList(region.oStart, region.oEnd))
            val theirs = text(merge.t.subList(region.tStart, region.tEnd))
            found += ConflictHunk(line, base, ours, theirs)
            line += 3 + ours.size + theirs.size + if (style == ConflictStyle.Merge) 0 else 1 + base.size
        }
        return found
    }

    /**
     * Asks [resolver] for proposals for the merge, cherry-pick, revert or rebase in progress, git's or kgit's, and checks each, as
     * [MergeOptions.resolver] does for a merge as it stops. Nothing is written: [accept] writes the ones the
     * application wants. The hunks are found with [style], or else `merge.conflictStyle`.
     *
     * @throws GitException [GitFailure.Refused] when none is in progress, and the failures of [conflicts].
     */
    suspend fun resolve(resolver: ConflictResolver, style: ConflictStyle? = null): List<CheckedProposal> = withContext(Dispatchers.Default) {
        val heads = files.heads()
        val sequence = Sequencer(storage, gitDirectory, limits)
        val picked = if (heads.isEmpty()) sequence.stopped() ?: rebaseStopped()?.let { it to false } else null
        if (heads.isEmpty() && picked == null) refused("There is no merge, cherry-pick, revert or rebase in progress to resolve")
        val chosen = style ?: configuredStyle()
        val ours = when (val head = references.head()) {
            is Head.Branch -> head.id
            is Head.Detached -> head.id
            is Head.Unborn -> refused("The branch has no commit, so there is no merge to resolve")
        }
        if (picked == null) return@withContext propose(resolver, conflicts(chosen), ours, heads, chosen)
        // A cherry-pick's base is the commit's parent, and a revert's the commit itself, as git merges them.
        val (id, reverting) = picked
        val commit = objects.commit(id)
        val mainline = if (sequence.stopped() != null && sequence.active()) sequence.options().mainline else null
        val parent = commit.parents.getOrNull((mainline ?: 1) - 1)
        propose(resolver, conflicts(chosen), ours, listOf(id), chosen, listOfNotNull(if (reverting) id else parent))
    }

    /** The commit a rebase stopped at with conflicts, from git's `REBASE_HEAD`, or null. */
    private suspend fun rebaseStopped(): ObjectId? =
        storage.readWhole("$gitDirectory/REBASE_HEAD", limits)?.decodeToString()?.trim()?.let(ObjectId::parseOrNull)

    /**
     * Writes and stages the resolutions [proposals] propose, as a person resolving them by hand would: each file is
     * written in the working tree, over the markers and over anything written there since, and staged, so that its
     * conflict is resolved; a [Proposal.WholeFile] without contents removes it. The merge is not committed:
     * [Commits.create] does that once no conflict is left.
     *
     * A file whose resolution is given hunk by hunk is written only when every one of its hunks has a proposal here;
     * the lines the two sides did not conflict on are those the merge took.
     *
     * @return the paths resolved, sorted.
     * @throws IllegalArgumentException when a proposal did not pass its checks, or two are for the same hunk, or a file
     *   has a proposal for some of its hunks and not all, or both for the whole of it and for a hunk.
     * @throws GitException [GitFailure.Conflict] when a path is no longer in conflict, or its conflict is no longer the
     *   one proposed for; [GitFailure.Unsupported] in a bare repository; and the failures of reading the repository.
     */
    suspend fun accept(proposals: List<CheckedProposal>): List<String> = withContext(Dispatchers.Default) {
        val tree = workTree ?: unsupported("A bare repository has no conflicts to resolve")
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val refusedHere = proposals.filter { !it.passed }
        require(refusedHere.isEmpty()) { "Only proposals that passed their checks are accepted: ${refusedHere.joinToString()}" }
        val byPath = proposals.groupBy { it.proposal.path }
        for ((path, mine) in byPath) {
            val whole = mine.count { it.proposal is Proposal.WholeFile }
            require(whole == 0 || mine.size == 1) { "$path has more than one proposal for the whole of it, or one for the whole and for a hunk" }
            val hunks = mine.mapNotNull { (it.proposal as? Proposal.OneHunk)?.hunk }
            require(hunks.size == hunks.toSet().size) { "$path has two proposals for the same hunk; choose one" }
            require(mine.map { it.style }.toSet().size == 1) { "$path's proposals were made for hunks found in different styles" }
        }
        index.writing.withLock {
            val before = index.read()
            val staged = before.entries.filter { it.stage != 0 }.groupBy { it.pathText }
            val entries = before.entries.filter { it.stage == 0 }.associateByTo(HashMap()) { it.pathText }
            val writes = HashMap<String, TreeFile>()
            val removals = ArrayList<String>()
            for ((path, mine) in byPath) {
                val stages = staged[path] ?: conflict("$path is not in conflict")
                val sides = arrayOfNulls<TreeFile>(3)
                for (entry in stages) sides[entry.stage - 1] = entry.fileMode to entry.id
                val first = mine.first().proposal
                if (first is Proposal.WholeFile) {
                    val contents = first.contents
                    if (contents == null) {
                        removals += path
                    } else {
                        val mode = first.mode ?: sides[1]?.first ?: sides[2]?.first ?: FileMode.File
                        writes[path] = mode to objects.insert(ObjectKind.Blob, contents)
                    }
                    continue
                }
                val bytes = sides.map { side -> side?.let { (objects.read(it.second) as? Blob)?.bytes } ?: ByteArray(0) }
                val merge = TextMerge(bytes[0], bytes[1], bytes[2], DiffAlgorithm.Histogram, mine.first().style)
                val chosen = mine.associate { (it.proposal as Proposal.OneHunk).let { p -> p.hunk to p.lines } }
                val conflicts = merge.regions.count { it.conflict }
                if (chosen.keys.any { it !in 0 until conflicts }) conflict("$path's conflict is no longer the one proposed for")
                require(chosen.size == conflicts) { "$path has ${conflicts - chosen.size} of its $conflicts hunks without a proposal" }
                writes[path] = (sides[1]?.first ?: sides[2]?.first ?: FileMode.File) to objects.insert(ObjectKind.Blob, joined(merge, chosen))
            }
            val rules = index.rules(tree, StatusOptions())
            checkout.foretell(rules, tree, writes.keys.sorted(), writes, removals)
            for (path in removals) {
                if (storage.stat(location(tree, path)) != null) writable.removeFromWorkTree(location(tree, path))
                checkout.pruneEmpty(writable, tree, path)
            }
            checkout.writeAll(writable, rules, tree, writes.keys.sorted(), writes, entries)
            checkout.sparsen(writable, rules, tree, entries)
            val left = staged.filterKeys { it !in byPath }.values.flatten()
            index.write(IndexFile(before.version, (entries.values + left).sortedWith(RawEntry.order)))
        }
        byPath.keys.sorted()
    }

    /** [merge]'s result with each conflict replaced by the lines [chosen] for it, ended as the file ends its lines. */
    private fun joined(merge: TextMerge, chosen: Map<Int, List<String>>): ByteArray {
        val ending = if ((merge.o + merge.t).any { it.size >= 2 && it[it.size - 2] == '\r'.code.toByte() && it.last() == '\n'.code.toByte() }) "\r\n" else "\n"
        val out = ArrayList<ByteArray>()
        var n = 0
        merge.regions.forEachIndexed { r, region ->
            if (!region.conflict) {
                out += if (region.takes == 2) merge.t.subList(region.tStart, region.tEnd) else merge.o.subList(region.oStart, region.oEnd)
                return@forEachIndexed
            }
            val lines = chosen.getValue(n++)
            // A file whose last line has no ending keeps it so when the resolution ends it.
            val last = merge.o.subList(region.oStart, region.oEnd).lastOrNull() ?: merge.t.subList(region.tStart, region.tEnd).lastOrNull()
            val unended = r == merge.regions.lastIndex && last != null && last.lastOrNull() != '\n'.code.toByte()
            lines.forEachIndexed { i, line -> out += (line + if (unended && i == lines.lastIndex) "" else ending).encodeToByteArray() }
        }
        val size = out.sumOf { it.size }
        val result = ByteArray(size)
        var at = 0
        for (line in out) { line.copyInto(result, at); at += line.size }
        return result
    }

    /** [resolver]'s proposals for [conflicts], each checked. */
    internal suspend fun propose(
        resolver: ConflictResolver,
        conflicts: List<Conflict>,
        ours: ObjectId,
        theirs: List<ObjectId>,
        style: ConflictStyle,
        given: List<ObjectId>? = null,
    ): List<CheckedProposal> {
        val bases = given ?: mergeBases(ours, theirs.first())
        val merge = ConflictedMerge(conflicts, ours, theirs, bases, style, repositoryFiles, history())
        val proposed = resolver.propose(merge)
        val byPath = conflicts.associateBy { it.path }
        val wholes = proposed.filterIsInstance<Proposal.WholeFile>().map { it.path }.toSet()
        val sides = byPath.filterKeys { it in wholes }.mapValues { (_, c) ->
            listOf(c.base, c.ours, c.theirs).map { side -> side?.takeIf { it.mode != FileMode.Submodule }?.contents() }
        }
        return proposed.map { CheckedProposal(it, ProposalChecks.check(it, byPath, sides), style) }
    }

    /** `merge.directoryRenames`, as git reads it: off too when `merge.renames` turns renames off. */
    internal fun configuredDirectoryRenames(config: Config): DirectoryRenames {
        if (config.boolean("merge.renames") == false) return DirectoryRenames.Ignore
        val value = config["merge.directoryrenames"]?.trim()?.lowercase() ?: return DirectoryRenames.Conflict
        if (value == "conflict") return DirectoryRenames.Conflict
        return when (config.boolean("merge.directoryrenames")) {
            true -> DirectoryRenames.Follow
            false -> DirectoryRenames.Ignore
            null -> DirectoryRenames.Conflict
        }
    }

    internal suspend fun configuredStyle(): ConflictStyle = when (index.currentConfig()["merge.conflictstyle"]?.lowercase()) {
        "diff3" -> ConflictStyle.Diff3
        "zdiff3" -> ConflictStyle.ZealousDiff3
        else -> ConflictStyle.Merge
    }

    /**
     * The best common ancestors of [a] and [b]: those both have that are not ancestors of another such, as
     * `git merge-base --all` finds them, oldest first. A shallow clone's history stops where it was cut.
     */
    internal suspend fun mergeBases(a: ObjectId, b: ObjectId): List<ObjectId> {
        val ofA = ancestors(listOf(a), stopAt = emptySet())
        val common = LinkedHashSet<ObjectId>()
        val seen = HashSet<ObjectId>()
        val waiting = ArrayDeque(listOf(b))
        while (waiting.isNotEmpty()) {
            val id = waiting.removeFirst()
            if (!seen.add(id)) continue
            if (id in ofA) {
                common += id
                continue
            }
            if (objects.contains(id)) waiting += objects.commit(id).parents
        }
        val best = common.filter { c -> common.none { d -> d != c && c in ancestors(listOf(d), stopAt = emptySet()) } }
        val times = best.associateWith { objects.commit(it).committer.at.epochSeconds }
        return best.sortedWith(compareBy<ObjectId> { times.getValue(it) }.thenBy { it.toString() })
    }

    private suspend fun ancestors(from: List<ObjectId>, stopAt: Set<ObjectId>): Set<ObjectId> {
        val seen = HashSet<ObjectId>()
        val waiting = ArrayDeque(from)
        while (waiting.isNotEmpty()) {
            val id = waiting.removeLast()
            if (id in stopAt || !seen.add(id)) continue
            if (objects.contains(id)) waiting += objects.commit(id).parents
        }
        return seen
    }

    /**
     * The one ancestor a merge with several best common ones starts from: they are merged into each other, oldest
     * first, each pair against its own common ancestors, their conflicts kept as text with markers.
     */
    internal suspend fun virtualBase(bases: List<ObjectId>, depth: Int, style: ConflictStyle, directories: DirectoryRenames): Map<String, TreeFile> {
        var merged: Map<String, TreeFile> = index.filesOf(bases[0])
        var mergedCommits = listOf(bases[0])
        for (next in bases.drop(1)) {
            val inner = mergedCommits.flatMap { mergeBases(it, next) }.distinct()
            val innerBase = when (inner.size) {
                0 -> emptyMap()
                1 -> index.filesOf(inner[0])
                else -> virtualBase(inner, depth + 1, style, directories)
            }
            val label = if (inner.size == 1) abbreviate(inner[0]) else "merged common ancestors"
            val outcome = TreeMerge(objects, style, "Temporary merge branch 1", label, "Temporary merge branch 2", depth, directories)
                .merge(innerBase, merged, index.filesOf(next))
            merged = HashMap(outcome.clean)
            mergedCommits = mergedCommits + next
        }
        return merged
    }

    /** How a merge message names [source]: `branch 'topic'`, `remote-tracking branch 'origin/topic'`, `tag 'v1.0'` or `commit '…'`. */
    private suspend fun describe(source: String): String {
        val found = references.find(source)?.name
        if (found == null) earlier(source)?.let { return it }
        return when {
            found == null -> "commit '$source'"
            found.startsWith("refs/heads/") -> "branch '${found.removePrefix("refs/heads/")}'"
            found.startsWith("refs/remotes/") -> "remote-tracking branch '${found.removePrefix("refs/remotes/")}'"
            found.startsWith("refs/tags/") -> "tag '${found.removePrefix("refs/tags/")}'"
            else -> "commit '$source'"
        }
    }

    /**
     * `branch^`, `branch^^` or `branch~n` named as git names it in a merge message: "branch 'topic' (early part)", or
     * "branch 'topic'" for `~0`; null for anything else.
     */
    private suspend fun earlier(source: String): String? {
        val carets = source.length - source.trimEnd('^').length
        val (base, early) = if (carets > 0) {
            source.dropLast(carets) to true
        } else {
            val tilde = source.lastIndexOf('~').takeIf { it >= 0 } ?: return null
            val digits = source.substring(tilde + 1)
            if (!digits.all(Char::isDigit)) return null
            source.substring(0, tilde) to (digits.isEmpty() || digits.any { it != '0' })
        }
        val branch = references.find(base)?.name?.takeIf { it.startsWith("refs/heads/") } ?: return null
        return "branch '${branch.removePrefix("refs/heads/")}'" + if (early) " (early part)" else ""
    }

    internal suspend fun abbreviate(id: ObjectId): String = objects.abbreviate(id, index.currentConfig()["core.abbrev"])

    private companion object {
        /** The branches git does not name in a merge message's "into", by default. */
        val QUIET_DESTINATIONS = setOf("main", "master")

        /** Stands for the branch checked out among the heads being merged. */
        const val HEAD_MARK = "\u0000HEAD"
    }
}

/** How a merge goes; see [Merges.merge]. */
class MergeOptions(
    /** Whether the branch may simply move forward when the other has all its commits. */
    val fastForward: FastForward = FastForward.Allowed,
    /** Whether a merge without conflicts makes its commit, or stops with it staged, as `git merge --no-commit` does. */
    val commit: Boolean = true,
    /** The merge commit's message; `Merge branch 'topic'` and the like, as git words it, unless given. */
    val message: String? = null,
    /** Who makes the merge commit, and when: from `user.name` and `user.email`, now, unless given. */
    val committer: Person? = null,
    /** Who the merge commit names as its author: [committer] unless given. */
    val author: Person? = null,
    /** How conflicts are written in the working tree: `merge.conflictStyle`, or else [ConflictStyle.Merge], unless given. */
    val conflictStyle: ConflictStyle? = null,
    /** Whether to merge a commit with no history in common with the branch, which git refuses unless told to. */
    val allowUnrelatedHistories: Boolean = false,
    /**
     * Asked for proposals when the merge stops with conflicts, after the merge has been written: they come back checked
     * in [MergeResult.Conflicted.proposals], and nothing is written of them until [Merges.accept]. None unless given.
     */
    val resolver: ConflictResolver? = null,
    /**
     * What happens to a file one side added in a directory the other side renamed: `merge.directoryRenames`, or else
     * [DirectoryRenames.Conflict], as git's default, unless given.
     */
    val directoryRenames: DirectoryRenames? = null,
    /**
     * How the branches are combined, `git merge -s`: `pull.twohead`, or else [MergeStrategy.Ort], for one branch, and
     * `pull.octopus`, or else [MergeStrategy.Octopus], for several, unless given.
     */
    val strategy: MergeStrategy? = null,
    /** The options of git's default strategy, `git merge -X`: none unless given. */
    val strategyOptions: StrategyOptions = StrategyOptions(),
    /**
     * Functions for the merge drivers `.gitattributes` names, `merge=<name>`, by name, in place of the programs git
     * would run, which kgit never runs. A driver the configuration names with no function here is merged as text, and
     * the result's notes say so; `text`, `binary` and `union` are git's own and need none.
     */
    val drivers: Map<String, MergeDriver> = emptyMap(),
    /**
     * Whether to update each active submodule to the commit the merge records for it. A merge does only when this is
     * true, since git's never does; a pull does as `git pull --recurse-submodules` does, by `submodule.recurse` unless
     * given, and fetches into submodules by it too.
     */
    val recurseSubmodules: Boolean? = null,
)

/**
 * What a merge does with a file one side added, or renamed, into a directory the other side renamed, as git's
 * `merge.directoryRenames` says; see [MergeOptions.directoryRenames].
 *
 * A directory counts as renamed on one side when that side has none of its files left and moved them to other
 * directories, to the one most of them went to; its parents count as renamed with it as far as the old and the new path
 * end the same way. A directory whose files went to several, with none taking the most, is renamed to none, and a file
 * the other side added in it stops the merge with a conflict that names the directory and no path. A directory both
 * sides renamed is left to the renames of its files, and a file is never moved onto a path its own side already has.
 */
enum class DirectoryRenames {
    /** The file moves into the renamed directory, and the merge stops with a conflict there for the person to confirm: `conflict`, git's default. */
    Conflict,

    /** The file moves into the renamed directory, and the merge goes on: `true`. */
    Follow,

    /** Directory renames are not looked for, and the file stays where it was added: `false`. */
    Ignore,
}

/** Whether a merge may move a branch forward without a merge commit; see [MergeOptions.fastForward]. */
enum class FastForward {
    /** Where the other has all the branch's commits, the branch moves forward to it, as `git merge` does by default. */
    Allowed,

    /** A merge commit is made even then, as `git merge --no-ff` does. */
    Never,

    /** Only a move forward is allowed, and anything else is refused, as `git merge --ff-only` does. */
    Only,
}

/** How a conflict is written between markers, as `merge.conflictStyle` chooses it. */
enum class ConflictStyle {
    /** Our and their lines, narrowed to those that differ: git's default. */
    Merge,

    /** Our lines, the common ancestor's and theirs, as wide as the changes that met: `diff3`. */
    Diff3,

    /** As [Diff3], without the lines both sides begin and end with: `zdiff3`. */
    ZealousDiff3,
}

/** What a merge did; see [Merges.merge]. */
sealed interface MergeResult {
    /** The branch has everything already; nothing changed. */
    object UpToDate : MergeResult {
        override fun toString(): String = "Already up to date"
    }

    /** The branch moved forward from [from], null for a branch with no commit yet, to [to]. */
    class FastForwarded internal constructor(val from: ObjectId?, val to: ObjectId) : MergeResult {
        override fun toString(): String = "Fast-forward ${from ?: "(nothing)"} to $to"
    }

    /** The merge commit made. */
    class Merged internal constructor(val commit: Commit) : MergeResult {
        override fun toString(): String = "Merged as ${commit.id}"
    }

    /** Merged without conflicts and staged, not committed, as asked; [Commits.create] finishes it, with [message] or another. */
    class Staged internal constructor(val message: String) : MergeResult {
        override fun toString(): String = "Merged and staged, not committed"
    }

    /**
     * Stopped with [conflicts], each to be resolved and staged before [Commits.create] finishes the merge; [notes] are
     * git's account of each, as `git merge` prints them. [conflicts] may be empty: a directory split between several,
     * which a file was added in, stops the merge as git's does with only a note, and a commit finishes it. [proposals]
     * are what [MergeOptions.resolver] proposed, checked,
     * for [Merges.accept]; none without one.
     */
    class Conflicted internal constructor(
        val conflicts: List<Conflict>,
        val notes: List<String>,
        val proposals: List<CheckedProposal> = emptyList(),
    ) : MergeResult {
        override fun toString(): String = notes.joinToString("\n")
    }
}

/** A merge in progress, git's or kgit's; see [Merges.inProgress]. */
class MergeInProgress internal constructor(
    /** The commits being merged, from `MERGE_HEAD`. */
    val heads: List<ObjectId>,
    /** The message proposed for the commit that finishes it, from `MERGE_MSG`, as git wrote it: its `#` lines are notes. */
    val message: String,
    /** Whether a merge commit was asked for even where the branch could have moved forward. */
    val noFastForward: Boolean,
)

/** A path left in conflict by a merge; see [MergeResult.Conflicted] and [Merges.conflicts]. */
class Conflict internal constructor(
    /** Where, from the top of the working tree. */
    val path: String,
    val kind: ConflictKind,
    /** The common ancestor's version, or null where it had none here. */
    val base: ConflictSide?,
    /** Ours: the branch checked out's version, or null where it has none. */
    val ours: ConflictSide?,
    /** Theirs: the version being merged in, or null where it has none. */
    val theirs: ConflictSide?,
    /** Where both sides are text, each place they disagree; empty otherwise. */
    val hunks: List<ConflictHunk>,
) {
    override fun toString(): String = "$kind $path"
}

/** One version of a path in conflict. */
class ConflictSide internal constructor(val mode: FileMode, val id: ObjectId, private val read: suspend () -> ByteArray) {
    /** What the version holds, as stored. */
    suspend fun contents(): ByteArray = read()
}

/** One place in a text file where the two sides disagree; see [Conflict.hunks]. */
class ConflictHunk internal constructor(
    /** The line, from 1, of the file as merged where this hunk's `<<<<<<<` marker is. */
    val line: Int,
    /** The common ancestor's lines here, without their line endings; for [ConflictStyle.Merge], those of the changes that met. */
    val base: List<String>,
    /** Our lines here. */
    val ours: List<String>,
    /** Their lines here. */
    val theirs: List<String>,
)

/** Which sides a path in conflict has, as `git status` names them. */
enum class ConflictKind {
    /** Both changed it: `UU`. */
    BothModified,

    /** Both added it, differently: `AA`. */
    BothAdded,

    /** We removed it and they changed it: `DU`. */
    RemovedByUs,

    /** They removed it and we changed it: `UD`. */
    RemovedByThem,

    /** Only we have it, as when the two renamed one file differently: `AU`. */
    AddedByUs,

    /** Only they have it: `UA`. */
    AddedByThem,

    /** Neither has it any more, as when the two renamed one file differently: `DD`. */
    BothRemoved,
}

/** What [Repository.pull] fetched, and what merging it did. */
class PullResult internal constructor(
    /** What the fetch brought. */
    val fetch: FetchResult,
    /** The merge, or the move forward of a branch with nothing of its own; null when the pull rebased. */
    val merge: MergeResult?,
    /** The rebase, when the pull rebased; see [Repository.pull]. */
    val rebase: RebaseResult? = null,
) {
    override fun toString(): String = "$fetch\n${merge ?: rebase}"
}

/** Whether a pull merges or rebases; see [Repository.pull]. */
enum class PullRebase {
    /** Merge what was fetched, as `git pull --no-rebase` does. */
    Merge,

    /** Rebase onto what was fetched, as `git pull --rebase` does. */
    Rebase,

    /** Rebase, keeping the branch's merges, as `git pull --rebase=merges` does. */
    Merges,
}
