package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.MergeFiles
import com.oddlyclever.kgit.internal.RebaseState
import com.oddlyclever.kgit.internal.RefNames
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.Sequencer
import com.oddlyclever.kgit.internal.Sha1
import com.oddlyclever.kgit.internal.TreeMerge
import com.oddlyclever.kgit.internal.replace
import com.oddlyclever.kgit.internal.todoSubject
import com.oddlyclever.kgit.internal.writeSymbolic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Rebasing the branch checked out onto another, as `git rebase` does, with a plan as `git rebase -i` takes one. See
 * [Repository.rebases].
 *
 * ```kotlin
 * // Bring the branch up to date with the one it came from.
 * repository.rebases.rebase("origin/main")
 *
 * // Tidy it before pushing: the plan git would start from, changed as a person would change it in an editor.
 * val plan = repository.rebases.plan("origin/main").mapIndexed { i, step ->
 *     if (i == 0) step else RebaseStep.Fixup(step.commit!!)
 * }
 * when (val result = repository.rebases.rebase("origin/main", plan = plan)) {
 *     is RebaseResult.Stopped -> {
 *         // Resolve and stage each conflict, as after a merge, then carry on.
 *         repository.index.stage("notes/today.md")
 *         repository.rebases.proceed()
 *     }
 *     else -> println(result)
 * }
 * ```
 *
 * The commits the branch has that the upstream does not are replayed onto the new base, oldest first, each as a
 * cherry-pick applies it, keeping its author; merge commits are left out, as git leaves them out, and so is each commit
 * whose change the upstream has already, judged as git judges it, by the change itself rather than the commit's id. A
 * commit whose parent is where the rebase has got to is reused as it is, as git reuses it. While it runs, `HEAD` is
 * detached and git's own `rebase-merge` directory says where it is, so git can carry on what kgit began and the other
 * way round; at the end the branch moves to the last commit and is checked out again, and `ORIG_HEAD` names where it
 * was, as git leaves them.
 */
class Rebases internal constructor(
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
    private val picks: Picks,
    private val differences: Differences,
    private val resolve: suspend (String) -> ObjectId,
) {
    private val state get() = RebaseState(storage, gitDirectory, limits)

    /**
     * The plan git would start from to rebase onto [upstream], or onto [onto] with the commits after [upstream], as
     * `git rebase -i` writes it for the editor: a [RebaseStep.Pick] of each commit the branch has that [upstream] does
     * not, oldest first, leaving out merges and changes [upstream] has already. Change it and give it to [rebase].
     *
     * [options] shape it as git's options do:
     * - [RebaseOptions.rebaseMerges] keeps the branch's merges, with [RebaseStep.Label], [RebaseStep.Reset] and
     *   [RebaseStep.Merge], as `--rebase-merges` writes them. The labels need not be named as git names them.
     * - [RebaseOptions.autosquash], or `rebase.autoSquash`, moves each `fixup!`, `squash!` and `amend!` commit after the
     *   commit it names and marks it, as `--autosquash` does.
     * - [RebaseOptions.updateRefs], or `rebase.updateRefs`, adds a [RebaseStep.UpdateRef] after each commit another
     *   branch points at, as `--update-refs` does; a branch checked out in this or another worktree is left out, as
     *   git leaves it.
     *
     * @throws GitException [GitFailure.NotFound] for a name that names nothing; [GitFailure.Refused] for a branch with
     *   no commit yet.
     */
    suspend fun plan(upstream: String, onto: String? = null, options: RebaseOptions = RebaseOptions()): List<RebaseStep> = withContext(Dispatchers.Default) {
        val head = currentHead()
        val base = objects.commit(resolve(upstream)).id
        // The plan is of what the branch has that [upstream] does not, as git's is, wherever it goes; [onto] must still
        // name a commit.
        onto?.let { objects.commit(resolve(it)) }
        val config = index.currentConfig()
        shaped(head, base, options, interactive = true, config.boolean("rebase.autosquash") ?: false)
    }

    /** The plan for [head] from [upstream], with merges kept, squashes moved and branches updated as [options] ask. */
    private suspend fun shaped(head: ObjectId, upstream: ObjectId, options: RebaseOptions, interactive: Boolean, configuredAutosquash: Boolean): List<RebaseStep> {
        val config = index.currentConfig()
        var steps = if (options.rebaseMerges) mergesPlan(head, upstream) else replayed(head, upstream).map { RebaseStep.Pick(it) }
        if (options.autosquash ?: (interactive && configuredAutosquash)) steps = autosquashed(steps)
        if (options.updateRefs ?: config.boolean("rebase.updaterefs") ?: false) steps = withUpdateRefs(steps)
        return steps
    }

    /**
     * Rebases the branch checked out onto [upstream], or onto [onto] with the commits after [upstream], as `git rebase`
     * does: the commits the branch has that [upstream] does not, as [plan] lists them, are applied in turn onto the new
     * base, unless [plan] says otherwise, as an edited `git rebase -i` list does. Where nothing would change, the branch
     * is up to date and nothing is written, as git leaves it; with a [plan], the plan is carried out regardless.
     *
     * A conflict, a [RebaseStep.Edit] or a [RebaseStep.Break] stops the rebase, as git stops it, for [proceed], [skip] or
     * [abort]; so does a commit that comes out empty, with a plan, unless [RebaseOptions.empty] says otherwise, as `git
     * rebase -i` does. Without one such a commit is left out, as `git rebase` leaves it. Without a plan,
     * [RebaseOptions.rebaseMerges], [RebaseOptions.autosquash] and [RebaseOptions.updateRefs] shape the one carried out,
     * as git's options shape a rebase without `-i`; at the end, branches an update-ref reached are moved, and labels go.
     *
     * Work that is not committed is never lost: any change to a tracked file, staged or not, refuses it, as git refuses
     * it, and so does a merge, cherry-pick, revert or rebase in progress; nothing is written then.
     *
     * @return [RebaseResult.UpToDate], [RebaseResult.Finished], or [RebaseResult.Stopped].
     * @throws GitException [GitFailure.Conflict] for work that is not committed or an operation in progress;
     *   [GitFailure.Refused] for a branch with no commit yet, a plan that squashes into nothing, or a plan with a
     *   [RebaseStep.Exec] and no [RebaseOptions.exec]; [GitFailure.NotFound]
     *   for a name that names nothing; [GitFailure.Unsupported] in a bare repository. Commits need a committer:
     *   [RebaseOptions.committer], or `user.name` and `user.email`, or [IllegalArgumentException] before anything is
     *   written.
     */
    suspend fun rebase(upstream: String, onto: String? = null, plan: List<RebaseStep>? = null, options: RebaseOptions = RebaseOptions()): RebaseResult =
        rebasing(upstream, onto, plan, options, "rebase")

    /** [rebase], with [action] naming it in the reflogs, as `pull --rebase` names its own. */
    internal suspend fun rebasing(upstream: String, onto: String?, plan: List<RebaseStep>?, options: RebaseOptions, action: String): RebaseResult =
        withContext(Dispatchers.Default) {
            val tree = workTree ?: unsupported("A bare repository has no working tree to rebase in")
            refuseInProgress()
            val who = options.committer ?: recording.configuredPerson()
                ?: throw IllegalArgumentException("A rebase needs a committer: give one, or set user.name and user.email")
            val head = references.head()
            val orig = currentHead()
            val upstreamId = objects.commit(resolve(upstream)).id
            val ontoId = objects.commit(resolve(onto ?: upstream)).id
            val shaping = options.rebaseMerges || options.autosquash == true || options.updateRefs == true ||
                (options.updateRefs == null && index.currentConfig().boolean("rebase.updaterefs") == true)
            val steps = plan ?: if (shaping) shaped(orig, upstreamId, options, interactive = false, configuredAutosquash = false) else replayed(orig, upstreamId).map { RebaseStep.Pick(it) }
            val first = steps.firstOrNull { it !is RebaseStep.Break && it !is RebaseStep.Drop && it !is RebaseStep.Label && it !is RebaseStep.Exec }
            if (first is RebaseStep.Squash || first is RebaseStep.Fixup) refused("A plan cannot begin with a squash or fixup: there is nothing before it to meld into")
            steps.firstOrNull { it is RebaseStep.Exec }?.let {
                if (options.exec == null) refused("The plan has `$it`, and kgit runs no program: give RebaseOptions.exec to carry it out")
            }
            val status = index.status(StatusOptions(untracked = false))
            if (status.files.isNotEmpty() || status.conflicted.isNotEmpty()) {
                conflict("Rebasing would lose work that is not committed, in: ${(status.files.map { it.path } + status.conflicted).distinct().sorted().joinToString(", ")}")
            }
            if (plan == null && !shaping && upToDate(orig, upstreamId, ontoId)) return@withContext RebaseResult.UpToDate

            val lines = steps.map { line(it) }
            // Picks at the start whose parent is where the rebase starts are reused as they are, and it starts after them,
            // as git skips them.
            var start = ontoId
            var skipped = 0
            while (skipped < lines.size && lines[skipped].command == "pick") {
                val commit = objects.commit(lines[skipped].commit!!)
                if (commit.parents.size != 1 || commit.parents[0] != start) break
                start = commit.id
                skipped++
            }
            // A file not tracked in the way of where the rebase starts refuses it before anything is written, as git's
            // refusal leaves no rebase behind.
            index.writing.withLock { checkout.refuseLosingWork(tree, "Rebasing", start, emptySet()) }

            val writable = recording.writable()
            val st = state
            val name = (head as? Head.Branch)?.name ?: "detached HEAD"
            writable.makeDirectory(st.dir)
            st.write(writable, "head-name", "$name\n")
            st.write(writable, "onto", "$ontoId\n")
            st.write(writable, "orig-head", "$orig\n")
            st.write(writable, "interactive", "")
            st.write(writable, "no-reschedule-failed-exec", "")
            when (options.empty ?: if (plan == null) EmptyCommits.Drop else EmptyCommits.Stop) {
                EmptyCommits.Drop -> st.write(writable, "drop_redundant_commits", "")
                EmptyCommits.Keep -> st.write(writable, "keep_redundant_commits", "")
                EmptyCommits.Stop -> {}
            }
            for (step in steps) {
                when (step) {
                    is RebaseStep.Reword -> st.give(writable, step.commit, withNewline(step.message))
                    is RebaseStep.Squash -> step.message?.let { st.give(writable, step.commit, withNewline(it)) }
                    else -> {}
                }
            }
            // Each branch an update-ref names, where it is now, and where it goes, unknown until it is reached, as git keeps them.
            val updated = steps.filterIsInstance<RebaseStep.UpdateRef>().map { it.ref }.distinct().sorted()
            if (updated.isNotEmpty()) {
                val now = updated.associateWith { ref -> references.find(ref)?.takeIf { it.name == ref }?.id ?: ZERO }
                st.write(writable, "update-refs", updated.joinToString("") { "$it\n${now.getValue(it)}\n$ZERO\n" })
            }
            st.writeLines(writable, "git-rebase-todo", lines.drop(skipped))
            st.writeLines(writable, "done", lines.take(skipped))
            st.write(writable, "msgnum", "$skipped\n")
            st.write(writable, "end", "${lines.size}\n")
            writable.replace("$gitDirectory/ORIG_HEAD", "$orig\n".encodeToByteArray())

            index.writing.withLock {
                checkout.update(tree, "Rebasing", start, false) { w ->
                    w.replace("$gitDirectory/HEAD", "$start\n".encodeToByteArray())
                    recording.updates().log("HEAD", orig, start, who, "$action (start): checkout ${onto ?: upstream}")
                }
            }
            run(options, action)
        }

    /**
     * Carries on the rebase in progress, git's or kgit's, as `git rebase --continue` does: what is staged is committed as
     * the commit stopped at, keeping its author, or melded into the one before for a squash or fixup, or, after an
     * edit, into the commit made there; then the rest of the plan is carried out. A commit already made by hand, with
     * [Commits.create] or `git commit`, is taken as it is. The options give the committer, how conflicts are written, how
     * renamed directories are followed and a resolver; the rest are those the rebase began with.
     *
     * @throws GitException [GitFailure.Refused] when no rebase is in progress; [GitFailure.Conflict] while a conflict is
     *   not resolved; and the failures of [rebase].
     */
    suspend fun proceed(options: RebaseOptions = RebaseOptions()): RebaseResult = withContext(Dispatchers.Default) {
        val st = state
        if (!st.active()) refused("There is no rebase in progress")
        st.branch()
        val entries = index.read().entries
        val conflicted = entries.filter { it.stage != 0 }.map { it.pathText }.distinct()
        if (conflicted.isNotEmpty()) conflict("These have conflicts that are not resolved: ${conflicted.joinToString(", ")}")
        val who = committer(options)
        val writable = recording.writable()
        val stopped = st.id("stopped-sha")
        val amend = st.id("amend")
        val head = currentHead()
        val staged = entries.filter { it.stage == 0 }.associate { it.pathText to (it.fileMode to it.id) }
        val changed = staged != index.headFiles()
        val fixups = fixups()
        var rebaseHead: ObjectId? = null
        if (stopped != null) {
            val last = done().lastOrNull()
            val inChain = last != null && (last.command == "squash" || last.command == "fixup") && last.commit == stopped
            when {
                inChain -> {
                    // A squash or fixup stopped at a conflict: what is staged is melded into the commit before it.
                    if (amend != null && head != amend) refused("HEAD moved since the rebase stopped; commit or reset it first")
                    // The run so far lists the commit stopped at already, as git lists it at the stop.
                    val chain = if (fixups.lastOrNull()?.second == stopped) fixups else fixups + (key(last!!) to stopped)
                    val ends = nextIsNotMeld()
                    val message = meldMessage(chain, final = ends, given = st.given(stopped), continuing = true)
                    val made = commits.make(message, null, who, amend = true, allowEmpty = true, reflog = "rebase (continue): ${subjectOf(message)}")
                    afterMeld(writable, stopped, key(last), made.id, ends)
                    // git stops for the editor on a squash's message, and leaves REBASE_HEAD naming the commit after it.
                    if (ends && chain.any { it.first == "squash" }) rebaseHead = stopped
                }
                last?.command == "merge" && MergeFiles(storage, gitDirectory, limits).heads().isNotEmpty() -> {
                    // A merge that stopped at a conflict: what is staged becomes the merge, as git makes it.
                    val original = objects.commit(stopped)
                    val message = Picks.tidied(st.text("message") ?: original.message)
                    val made = commits.make(message, st.author() ?: original.author, who, amend = false, allowEmpty = true, reflog = "rebase (continue): ${subjectOf(message)}")
                    appendRewritten(writable, stopped, made.id)
                }
                amend != null && head == amend && changed -> {
                    // After an edit: what is staged goes into the commit made there.
                    val made = commits.make(objects.commit(head).message, null, who, amend = true, allowEmpty = true, reflog = "rebase (continue): ${objects.commit(head).subject}")
                    appendRewritten(writable, stopped, made.id)
                }
                amend != null -> {
                    // After an edit, changed or committed by hand, or not at all.
                    appendRewritten(writable, stopped, head)
                }
                changed -> {
                    val original = objects.commit(stopped)
                    val message = st.given(stopped) ?: Picks.tidied(st.text("message") ?: original.message)
                    val author = st.author() ?: original.author
                    val made = commits.make(message, author, who, amend = false, allowEmpty = true, reflog = "rebase (continue): ${subjectOf(message)}")
                    appendRewritten(writable, stopped, made.id)
                }
                else -> {
                    // Nothing staged: the commit came out empty, and goes, as git lets it go.
                }
            }
            clearStop(writable)
            rebaseHead?.let { writable.replace("$gitDirectory/REBASE_HEAD", "$it\n".encodeToByteArray()) }
        }
        run(options)
    }

    /**
     * Skips the commit the rebase stopped at, as `git rebase --skip` does: what it changed goes back to what `HEAD` has,
     * and the rest of the plan is carried out.
     *
     * @throws GitException [GitFailure.Refused] when no rebase is in progress; and the failures of [proceed].
     */
    suspend fun skip(options: RebaseOptions = RebaseOptions()): RebaseResult = withContext(Dispatchers.Default) {
        val st = state
        if (!st.active()) refused("There is no rebase in progress")
        st.branch()
        val tree = workTree ?: unsupported("A bare repository has nothing to skip")
        val writable = recording.writable()
        val stopped = st.id("stopped-sha")
        val last = done().lastOrNull()
        val inChain = stopped != null && last != null && (last.command == "squash" || last.command == "fixup") && last.commit == stopped
        merges.resetTouched(tree, writable, clearMerge = true)
        clearStop(writable)
        if (inChain) {
            // A squash or fixup skipped: the run goes on without it, or, where it ended the run, the commit melded so
            // far is given its final message, as git gives it.
            val chain = fixups().filter { it.second != stopped }
            if (nextIsNotMeld()) {
                val head = currentHead()
                val made = if (chain.isEmpty()) head else {
                    val message = meldMessage(chain, final = true, given = st.given(chain.last().second))
                    commits.make(message, null, committer(options), amend = true, allowEmpty = true, reflog = "rebase (continue): ${subjectOf(message)}").id
                }
                val pending = st.text("rewritten-pending").orEmpty().lines().filter { it.isNotBlank() }
                val list = st.text("rewritten-list").orEmpty().lines().filter { it.isNotBlank() }
                writeList(writable, list + pending.map { "$it $made" })
                // As after a squash melded: REBASE_HEAD stays naming the commit stopped at.
                if (chain.any { it.first == "squash" }) writable.replace("$gitDirectory/REBASE_HEAD", "$stopped\n".encodeToByteArray())
                for (name in listOf("current-fixups", "message-squash", "message-fixup", "rewritten-pending", "amend", RebaseState.FIRST_MESSAGE)) st.remove(writable, name)
            } else {
                if (chain.isEmpty()) st.remove(writable, "current-fixups")
                else st.write(writable, "current-fixups", chain.joinToString("\n") { (c, i) -> "$c $i" })
            }
        } else {
            for (name in listOf("current-fixups", "message-squash", "message-fixup", "rewritten-pending", RebaseState.FIRST_MESSAGE)) st.remove(writable, name)
        }
        run(options)
    }

    /**
     * Abandons the rebase in progress, git's or kgit's, as `git rebase --abort` does: the branch is checked out again
     * where it was before the rebase. Like git's, it puts back the index and the working tree as the branch had them,
     * changes made while the rebase was stopped included, staged or not; files git does not track are left as they are,
     * but where the branch has a file of the same name.
     *
     * [options] gives only who the reflog names: [RebaseOptions.committer], or `user.name` and `user.email`; without
     * either the abort writes no reflog line.
     *
     * @throws GitException [GitFailure.Refused] when no rebase is in progress; [GitFailure.Damaged] when what git keeps
     *   for the rebase is not as git writes it, such as a `head-name` that is not a branch.
     */
    suspend fun abort(options: RebaseOptions = RebaseOptions()): Unit = withContext(Dispatchers.Default) {
        val st = state
        if (!st.active()) refused("There is no rebase in progress")
        val tree = workTree ?: unsupported("A bare repository has nothing to abort")
        val writable = recording.writable()
        val orig = st.id("orig-head") ?: damaged("rebase-merge/orig-head is not a commit")
        val name = st.branch()
        val at = currentHead()
        val who = options.committer ?: recording.configuredPerson()
        merges.resetTouched(tree, writable, clearMerge = true)
        index.writing.withLock {
            checkout.update(tree, "Aborting the rebase", orig, true) { w ->
                if (name != null) {
                    w.writeSymbolic(gitDirectory, "HEAD", name)
                    who?.let { recording.updates().log("HEAD", at, orig, it, "rebase (abort): returning to $name") }
                } else {
                    w.replace("$gitDirectory/HEAD", "$orig\n".encodeToByteArray())
                    who?.let { recording.updates().log("HEAD", at, orig, it, "rebase (abort): returning to $orig") }
                }
            }
        }
        clearStop(writable)
        deleteLabels()
        st.end(writable)
    }

    /** The rebase in progress, git's or kgit's, or null when there is none. */
    suspend fun inProgress(): RebaseInProgress? = withContext(Dispatchers.Default) {
        val st = state
        if (!st.active()) return@withContext null
        RebaseInProgress(
            branch = st.branch(),
            onto = st.id("onto") ?: damaged("rebase-merge/onto is not a commit"),
            originalHead = st.id("orig-head") ?: damaged("rebase-merge/orig-head is not a commit"),
            stoppedAt = st.id("stopped-sha"),
            remaining = st.lines("git-rebase-todo") { objects.find(it) }.map { step(it) },
        )
    }

    // The plan carried out.

    private suspend fun run(options: RebaseOptions, action: String = "rebase"): RebaseResult {
        val st = state
        val writable = recording.writable()
        val who = committer(options)
        while (true) {
            val todo = st.lines("git-rebase-todo") { objects.find(it) }
            if (todo.isEmpty()) return finish(who, action)
            val line = todo.first()
            // kgit runs no program: an exec needs the application's function, and without it nothing is moved on.
            if (line.command == "exec" && options.exec == null) refused("The plan has `exec ${line.arg}`, and kgit runs no program: give RebaseOptions.exec to carry it out")
            val done = st.lines("done") { objects.find(it) }
            st.writeLines(writable, "done", done + line)
            st.writeLines(writable, "git-rebase-todo", todo.drop(1))
            val number = (st.text("msgnum")?.trim()?.toIntOrNull() ?: 0) + 1
            st.write(writable, "msgnum", "$number\n")
            val stop = when (line.command) {
                "drop" -> null
                "break" -> RebaseResult.Stopped(RebaseStop.Break, null, emptyList(), emptyList(), emptyList())
                "squash", "fixup" -> meld(line, options, who, action)
                "exec" -> exec(line, options)
                "label" -> { label(line.arg!!); null }
                "reset" -> reset(line.arg!!, who, action)
                "merge" -> merge(line, options, who, action)
                "update-ref" -> { updateRef(line.arg!!); null }
                else -> pick(line, options, who, action)
            }
            if (stop != null) return stop
        }
    }

    private suspend fun pick(line: RebaseState.Line, options: RebaseOptions, who: Person, action: String = "rebase"): RebaseResult? {
        val st = state
        val writable = recording.writable()
        forgetRebaseHead(writable)
        val tree = workTree ?: unsupported("A bare repository has no working tree")
        val id = line.commit!!
        val commit = objects.commit(id)
        val head = currentHead()
        if (commit.parents.firstOrNull() == head && commit.parents.size == 1) {
            // Its parent is where the rebase has got to: it is reused as it is, as git fast-forwards to it.
            index.writing.withLock {
                checkout.update(tree, "Rebasing", id, false) { w ->
                    w.replace("$gitDirectory/HEAD", "$id\n".encodeToByteArray())
                    recording.updates().log("HEAD", head, id, who, "$action: fast-forward")
                }
            }
            if (line.command == "edit") return stopAt(commit, amend = id, RebaseStop.Edit)
            if (line.command == "reword") {
                val message = st.given(id) ?: commit.message
                val made = commits.make(message, null, who, amend = true, allowEmpty = true, reflog = "$action (reword): ${subjectOf(message)}")
                appendRewritten(writable, id, made.id)
            }
            return null
        }
        val applied = picks.apply(id, revert = false, mainline = null, noCommit = false, pickOptions(options, who))
        if (applied.stops) return stopConflicted(commit, applied, options)
        val originallyEmpty = commit.tree == (commit.parents.firstOrNull()?.let { objects.commit(it).tree } ?: EMPTY_TREE)
        if (applied.empty && !originallyEmpty) {
            when (emptyMode()) {
                EmptyCommits.Drop -> return null
                EmptyCommits.Stop -> return stopAt(commit, amend = null, RebaseStop.Empty)
                EmptyCommits.Keep -> {}
            }
        }
        // A reword is picked as it is, then given its new message, as git commits it twice.
        var made = commits.make(commit.message, commit.author, who, amend = false, allowEmpty = true, reflog = "$action (${line.command}): ${commit.subject}")
        if (line.command == "reword") {
            val message = st.given(id) ?: commit.message
            made = commits.make(message, null, who, amend = true, allowEmpty = true, reflog = "$action (reword): ${subjectOf(message)}")
        }
        // An edit's rewritten commit is recorded once it is carried on from, as git records it.
        if (line.command == "edit") return stopAt(commit, amend = made.id, RebaseStop.Edit)
        appendRewritten(writable, id, made.id)
        return null
    }

    /** A squash or fixup: [line]'s change melded into the commit before it. */
    private suspend fun meld(line: RebaseState.Line, options: RebaseOptions, who: Person, action: String = "rebase"): RebaseResult? {
        val st = state
        val writable = recording.writable()
        forgetRebaseHead(writable)
        val id = line.commit!!
        val commit = objects.commit(id)
        val head = currentHead()
        val chainBefore = fixups()
        if (chainBefore.isEmpty()) {
            // The commit before the run of squashes: what it was rewritten from waits until the run ends.
            val list = st.text("rewritten-list").orEmpty().lines().filter { it.isNotBlank() }
            val last = list.lastOrNull()?.split(' ')
            if (last != null && last.getOrNull(1) == head.toString()) {
                writeList(writable, list.dropLast(1))
                st.write(writable, "rewritten-pending", "${last[0]}\n")
            } else {
                st.write(writable, "rewritten-pending", "$head\n")
            }
            // git keeps the first commit's message apart only for a run that begins with a fixup; kgit keeps it always.
            val first = withNewline(objects.commit(head).message)
            if (line.command == "fixup") st.write(writable, "message-fixup", first)
            st.setFirstMessage(writable, first)
        }
        val chain = chainBefore + (key(line) to id)
        val combined = combined(chain)
        val applied = picks.apply(id, revert = false, mainline = null, noCommit = false, pickOptions(options, who))
        if (applied.stops) {
            st.write(writable, "current-fixups", chain.joinToString("\n") { (c, i) -> "$c $i" })
            st.write(writable, "message-squash", combined)
            st.write(writable, "amend", "$head\n")
            writable.replace("$gitDirectory/MERGE_MSG", combined.encodeToByteArray())
            return stopAt(commit, amend = head, RebaseStop.Conflict, applied = applied, message = combined, options = options)
        }
        val ends = nextIsNotMeld()
        val message = meldMessage(chain, final = ends, given = st.given(id))
        val made = commits.make(message, null, who, amend = true, allowEmpty = true, reflog = "$action (${line.command}): ${subjectOf(message)}")
        // git stops for the editor on a squash's message, and leaves REBASE_HEAD naming the commit after it.
        if (ends && chain.any { it.first == "squash" }) writable.replace("$gitDirectory/REBASE_HEAD", "$id\n".encodeToByteArray())
        afterMeld(writable, id, key(line), made.id, ends)
        return null
    }

    /** Records [id] melded as [made]: the run goes on, or ends with every commit in it rewritten as [made]. */
    private suspend fun afterMeld(writable: WritableGitStorage, id: ObjectId, command: String, made: ObjectId, ends: Boolean) {
        val st = state
        val before = fixups()
        val chain = if (before.lastOrNull()?.second == id) before else before + (command to id)
        if (!ends) {
            st.write(writable, "current-fixups", chain.joinToString("\n") { (c, i) -> "$c $i" })
            st.write(writable, "message-squash", combined(chain))
            st.write(writable, "rewritten-pending", st.text("rewritten-pending").orEmpty() + "$id\n")
            return
        }
        val pending = st.text("rewritten-pending").orEmpty().lines().filter { it.isNotBlank() } + id.toString()
        val list = st.text("rewritten-list").orEmpty().lines().filter { it.isNotBlank() }
        writeList(writable, list + pending.map { "$it $made" })
        for (name in listOf("current-fixups", "message-squash", "message-fixup", "rewritten-pending", "amend", RebaseState.FIRST_MESSAGE)) st.remove(writable, name)
    }

    /** The squashes and fixups melded so far in the run in progress, as `current-fixups` lists them. */
    private suspend fun fixups(): List<Pair<String, ObjectId>> =
        state.text("current-fixups").orEmpty().lines().filter { it.isNotBlank() }.map { l ->
            var parts = l.trim().split(' ', limit = 2)
            var command = parts[0].takeIf { it == "squash" || it == "fixup" } ?: damaged("rebase-merge/current-fixups lists \"${l.take(80)}\", not a squash or fixup")
            if (command == "fixup" && (parts.getOrNull(1)?.startsWith("-C ") == true || parts.getOrNull(1)?.startsWith("-c ") == true)) {
                command = "fixup ${parts[1].take(2)}"
                parts = listOf(parts[0], parts[1].drop(3))
            }
            val named = parts.getOrNull(1)?.trim()?.ifEmpty { null } ?: damaged("rebase-merge/current-fixups lists a $command without its commit")
            command to (ObjectId.parseOrNull(named) ?: objects.find(named))
        }

    /** Whether the next command does not meld into this one, so the run of squashes ends here. */
    private suspend fun nextIsNotMeld(): Boolean {
        val next = state.lines("git-rebase-todo") { objects.find(it) }.firstOrNull()
        return next == null || (next.command != "squash" && next.command != "fixup")
    }

    /** The message git proposes for a run of squashes and fixups, the first commit's and then each of [chain]'s. */
    private suspend fun combined(chain: List<Pair<String, ObjectId>>): String {
        val first = state.firstMessage() ?: objects.commit(currentHead()).message
        val text = StringBuilder()
        text.append("# This is a combination of ${chain.size + 1} commits.\n")
        text.append("# This is the 1st commit message:\n\n").append(withNewline(first))
        chain.forEachIndexed { i, (command, id) ->
            val message = withNewline(objects.commit(id).message)
            if (command == "squash") {
                text.append("\n# This is the commit message #${i + 2}:\n\n")
                // An autosquash commit's own `squash!`, `fixup!` or `amend!` line is commented out, as git comments it.
                if (message.startsWith("amend!") || message.startsWith("squash!") || message.startsWith("fixup!")) {
                    text.append("# ").append(message.substringBefore('\n')).append('\n').append(message.substringAfter('\n', ""))
                } else {
                    text.append(message)
                }
            } else {
                text.append("\n# The commit message #${i + 2} will be skipped:\n\n")
                message.removeSuffix("\n").lines().forEach { l -> text.append(if (l.isEmpty()) "#\n" else "# $l\n") }
            }
        }
        return text.toString()
    }

    /**
     * The message a run of squashes and fixups is committed with: while it goes on, the combined one as it is, as git
     * commits it; at its end, the combined one as git's editor would save it unchanged, or [given], where any is a
     * squash, the last `fixup -C` commit's own, and the first commit's where all are fixups.
     */
    private suspend fun meldMessage(chain: List<Pair<String, ObjectId>>, final: Boolean, given: String?, continuing: Boolean = false): String {
        val squashed = chain.any { it.first == "squash" }
        val first = state.firstMessage() ?: objects.commit(currentHead()).message
        // While the run goes on, each commit has the combined message as it is, comments and all, as git's has; one
        // carried on after a conflict keeps the first commit's while all so far are fixups, as git's does.
        if (!final && !(continuing && !squashed)) return combined(chain)
        // `fixup -C` and `-c` take that commit's message instead, without an `amend!` line, as git takes it.
        chain.lastOrNull { it.first.startsWith("fixup -") }?.let { return amended(objects.commit(it.second).message) }
        if (!squashed) return first
        return given ?: Picks.tidied(combined(chain))
    }

    /** Stops at [commit] with git's state for it: a conflict, an edit or a commit that came out empty. */
    private suspend fun stopAt(
        commit: Commit,
        amend: ObjectId?,
        reason: RebaseStop,
        applied: Picks.Applied? = null,
        message: String? = null,
        options: RebaseOptions = RebaseOptions(),
    ): RebaseResult {
        val st = state
        val writable = recording.writable()
        st.writeAuthor(writable, commit.author)
        st.write(writable, "message", message ?: withNewline(state.given(commit.id) ?: commit.message))
        st.write(writable, "stopped-sha", "${commit.id}\n")
        amend?.let { st.write(writable, "amend", "$it\n") }
        val parent = commit.parents.firstOrNull()
        st.write(writable, "patch", differences.patch(differences.between(parent, commit.id)))
        writable.replace("$gitDirectory/REBASE_HEAD", "${commit.id}\n".encodeToByteArray())
        val proposals = applied?.takeIf { it.conflicts.isNotEmpty() }?.let { a ->
            options.resolver?.let { merges.propose(it, a.conflicts, currentHead(), listOf(commit.id), a.style, listOfNotNull(a.base)) }
        } ?: emptyList()
        return RebaseResult.Stopped(reason, commit.id, applied?.conflicts ?: emptyList(), applied?.notes ?: emptyList(), proposals)
    }

    private suspend fun stopConflicted(commit: Commit, applied: Picks.Applied, options: RebaseOptions): RebaseResult {
        val writable = recording.writable()
        val base = state.given(commit.id) ?: withNewline(commit.message)
        val proposed = base + "\n# Conflicts:\n" + applied.conflicted.joinToString("") { "#\t$it\n" }
        val text = if (applied.conflicted.isEmpty()) base else proposed
        writable.replace("$gitDirectory/MERGE_MSG", text.encodeToByteArray())
        return stopAt(commit, amend = null, RebaseStop.Conflict, applied, text, options)
    }

    /** REBASE_HEAD, left after a squash's message, goes once the next commit is applied, as git lets it go. */
    private suspend fun forgetRebaseHead(writable: WritableGitStorage) {
        if (storage.stat("$gitDirectory/REBASE_HEAD") != null) writable.remove("$gitDirectory/REBASE_HEAD")
    }

    /** Clears what a stop leaves, once it is carried on from or skipped. */
    private suspend fun clearStop(writable: WritableGitStorage) {
        val st = state
        for (name in listOf("stopped-sha", "author-script", "message", "patch", "amend")) st.remove(writable, name)
        if (storage.stat("$gitDirectory/REBASE_HEAD") != null) writable.remove("$gitDirectory/REBASE_HEAD")
        MergeFiles(storage, gitDirectory, limits).clear(writable)
    }

    private suspend fun finish(who: Person, action: String = "rebase"): RebaseResult {
        val st = state
        val writable = recording.writable()
        val name = st.branch()
        val onto = st.id("onto") ?: damaged("rebase-merge/onto is not a commit")
        val orig = st.id("orig-head") ?: damaged("rebase-merge/orig-head is not a commit")
        val at = currentHead()
        if (name != null) {
            // A branch the rebase left where it was is not written, as git leaves it.
            if (at != orig) recording.updates().update(name, orig, at, who to "$action (finish): $name onto $onto")
            writable.writeSymbolic(gitDirectory, "HEAD", name)
            recording.updates().log("HEAD", at, at, who, "$action (finish): returning to $name")
        }
        // The branches an update-ref reached go where it found them, as git moves them; then the labels go.
        for ((ref, before, after) in updateRefs()) {
            if (after != ZERO && after != before) recording.updates().update(ref, before.takeIf { it != ZERO }, after, who to "rewritten during rebase")
        }
        deleteLabels()
        // REBASE_HEAD stays, as git leaves it after a squash's message was edited.
        st.end(writable)
        return RebaseResult.Finished(at)
    }

    // The commands a plan with merges, an exec or an update-ref adds.

    /** The key a squash or fixup goes by in `current-fixups`: its command, and `-C` or `-c` where it has one. */
    private fun key(line: RebaseState.Line): String = if (line.command == "fixup" && line.flag != null) "fixup ${line.flag}" else line.command

    /** An `exec`: the application's function runs [line]'s command; a failure, or changes it leaves, stop the rebase. */
    private suspend fun exec(line: RebaseState.Line, options: RebaseOptions): RebaseResult? {
        val run = options.exec ?: refused("The plan has `exec ${line.arg}`, and kgit runs no program: give RebaseOptions.exec to carry it out")
        val succeeded = try {
            run(line.arg!!)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        val stopped = RebaseResult.Stopped(RebaseStop.Exec, null, emptyList(), emptyList(), emptyList())
        if (!succeeded) return stopped
        // As git stops when the command succeeded but left changes to the index or the working tree.
        val status = index.status(StatusOptions(untracked = false))
        return if (status.files.isNotEmpty() || status.conflicted.isNotEmpty()) stopped else null
    }

    /** A label's name, checked as git checks one: something that can follow `refs/rewritten/`. */
    private fun labelName(name: String): String {
        if (name.isEmpty() || name.startsWith("#") || name.any { it.isWhitespace() } || !RefNames.isWellFormed("refs/rewritten/$name")) {
            refused("\"${name.take(200)}\" cannot name a label")
        }
        return name
    }

    /** The commit labelled [name] in this rebase, or null. */
    private suspend fun labelled(name: String): ObjectId? = references.find("refs/rewritten/$name")?.takeIf { it.name == "refs/rewritten/$name" }?.id

    /** A `label`: `refs/rewritten/<name>` names where the rebase has got to, and goes at the end, as git's does. */
    private suspend fun label(name: String) {
        val ref = "refs/rewritten/${labelName(name)}"
        val updates = recording.updates()
        updates.update(ref, updates.current(ref), currentHead(), null)
        val st = state
        val listed = st.text("refs-to-delete").orEmpty().lines().filter { it.isNotBlank() }
        if (ref !in listed) st.write(recording.writable(), "refs-to-delete", (listed + ref).joinToString("") { "$it\n" })
    }

    /** A `reset`: the working tree and `HEAD` go to the commit labelled [name], or named so, as git's does. */
    private suspend fun reset(name: String, who: Person, action: String): RebaseResult? {
        val tree = workTree ?: unsupported("A bare repository has no working tree")
        val target = labelled(name) ?: objects.commit(resolve(name)).id
        val head = currentHead()
        if (target == head) return null
        index.writing.withLock {
            checkout.update(tree, "Rebasing", target, false) { w ->
                w.replace("$gitDirectory/HEAD", "$target\n".encodeToByteArray())
                recording.updates().log("HEAD", head, target, who, "$action (reset): '$name'")
            }
        }
        return null
    }

    /**
     * A `merge`: the commit labelled as [line] says merged into where the rebase has got to, with the original merge's
     * message and author where it names one, as `merge -C` makes it; where nothing changed, the original is reused.
     */
    private suspend fun merge(line: RebaseState.Line, options: RebaseOptions, who: Person, action: String): RebaseResult? {
        val writable = recording.writable()
        forgetRebaseHead(writable)
        val tree = workTree ?: unsupported("A bare repository has no working tree")
        val labels = line.arg!!.split(' ')
        val label = labels.first()
        val targets = labels.map { labelled(it) ?: objects.commit(resolve(it)).id }
        val target = targets.first()
        val original = line.commit?.let { objects.commit(it) }
        val head = currentHead()
        if (original != null && original.parents == listOf(head) + targets) {
            // Its parents are where the rebase has got to and what it merges: reused as it is, as git fast-forwards.
            index.writing.withLock {
                checkout.update(tree, "Rebasing", original.id, false) { w ->
                    w.replace("$gitDirectory/HEAD", "${original.id}\n".encodeToByteArray())
                    recording.updates().log("HEAD", head, original.id, who, "$action: fast-forward")
                }
            }
            return null
        }
        val message = withNewline(original?.message ?: "Merge branch '$label'")
        if (targets.size > 1) return octopus(original, targets.zip(labels), message, options, who)
        val config = index.currentConfig()
        val style = options.conflictStyle ?: merges.configuredStyle()
        val directories = options.directoryRenames ?: merges.configuredDirectoryRenames(config)
        val bases = merges.mergeBases(head, target)
        val baseFiles = when (bases.size) {
            0 -> emptyMap()
            1 -> index.filesOf(bases[0])
            else -> merges.virtualBase(bases, 1, style, directories)
        }
        val baseLabel = when (bases.size) {
            0 -> "empty tree"
            1 -> merges.abbreviate(bases[0])
            else -> "merged common ancestors"
        }
        val applied = index.writing.withLock {
            val before = index.read()
            val ours = index.filesOf(head)
            val outcome = TreeMerge(objects, style, "HEAD", baseLabel, label, directoryRenames = directories).merge(baseFiles, ours, index.filesOf(target))
            merges.write(tree, writable, before, ours, outcome, "Merging $label")
            val conflicted = outcome.stages.keys.sorted()
            val stops = conflicted.isNotEmpty() || outcome.unclean
            val proposed = if (!stops) message else message + "\n# Conflicts:\n" + conflicted.joinToString("") { "#\t$it\n" }
            MergeFiles(storage, gitDirectory, limits).write(writable, listOf(target), proposed, noFastForward = true)
            val conflicts = conflicted.map { merges.conflict(it, outcome.stages.getValue(it), style, label, baseLabel) }
            Picks.Applied(original ?: objects.commit(target), head, bases.firstOrNull(), style, conflicted, conflicts, outcome.notes.toList(), stops, empty = false)
        }
        if (applied.stops) {
            val stopAtCommit = original ?: objects.commit(target)
            return stopAt(stopAtCommit, amend = null, RebaseStop.Conflict, applied, message, options)
        }
        val made = commits.make(message, original?.author ?: who, who, amend = false, allowEmpty = true, reflog = "$action (merge): ${subjectOf(message)}")
        if (original != null) appendRewritten(writable, original.id, made.id)
        return null
    }

    /**
     * A `merge` of several labels at once: git's octopus strategy, as `git merge -s octopus` makes it, with [original]'s
     * message and author; a conflict stops the rebase as one in any merge does.
     */
    private suspend fun octopus(original: Commit?, sides: List<Pair<ObjectId, String>>, message: String, options: RebaseOptions, who: Person): RebaseResult? {
        val writable = recording.writable()
        val head = currentHead()
        val style = options.conflictStyle ?: merges.configuredStyle()
        val merged = merges.octopus(
            sides, subsumed = false,
            MergeOptions(fastForward = FastForward.Never, message = message.trimEnd('\n'), author = original?.author ?: who, committer = who, conflictStyle = style),
            // git runs its own `merge` with the commits' ids, and its reflog says so.
            reflogAction = "merge " + sides.joinToString(" ") { it.first.toString() },
        )
        return when (merged) {
            is MergeResult.Merged -> {
                if (original != null) appendRewritten(writable, original.id, merged.commit.id)
                null
            }
            is MergeResult.Conflicted -> {
                val paths = merged.conflicts.map { it.path }.distinct().sorted()
                val applied = Picks.Applied(original ?: objects.commit(sides.first().first), head, null, style, paths, merged.conflicts, merged.notes, true, empty = false)
                stopAt(original ?: objects.commit(sides.first().first), amend = null, RebaseStop.Conflict, applied, message, options)
            }
            else -> null
        }
    }

    /** An `update-ref`: the branch is to go where the rebase has got to, once it finishes, as git records it. */
    private suspend fun updateRef(ref: String) {
        val head = currentHead()
        val entries = updateRefs().toMutableList()
        val at = entries.indexOfFirst { it.first == ref }
        if (at >= 0) {
            entries[at] = Triple(ref, entries[at].second, head)
        } else {
            entries += Triple(ref, references.find(ref)?.takeIf { it.name == ref }?.id ?: ZERO, head)
        }
        state.write(recording.writable(), "update-refs", entries.joinToString("") { (r, b, a) -> "$r\n$b\n$a\n" })
    }

    /** The branches `update-refs` lists: each one's name, where it was, and where it goes, all zeros until it is known. */
    private suspend fun updateRefs(): List<Triple<String, ObjectId, ObjectId>> {
        val lines = state.text("update-refs").orEmpty().lines().filter { it.isNotBlank() }
        if (lines.size % 3 != 0) damaged("rebase-merge/update-refs is not in threes of lines")
        return lines.chunked(3).map { (ref, before, after) ->
            if (!ref.startsWith("refs/") || !RefNames.isWellFormed(ref)) damaged("rebase-merge/update-refs names \"${ref.take(200)}\", not a reference")
            Triple(ref, ObjectId.parseOrNull(before) ?: damaged("rebase-merge/update-refs has an id that is not one"), ObjectId.parseOrNull(after) ?: damaged("rebase-merge/update-refs has an id that is not one"))
        }
    }

    /** Removes the labels `refs-to-delete` lists, as git removes them at the end. */
    private suspend fun deleteLabels() {
        val updates = recording.updates()
        for (ref in state.text("refs-to-delete").orEmpty().lines().map { it.trim() }.filter { it.startsWith("refs/rewritten/") && RefNames.isWellFormed(it) }) {
            if (updates.current(ref) != null) updates.delete(ref)
        }
    }

    /** [message] as `fixup -C` takes it: without the `amend!` line and the blank line after it, where it has them. */
    private fun amended(message: String): String {
        val subject = message.lineSequence().firstOrNull().orEmpty()
        val body = if (subject.startsWith("amend! ")) message.substringAfter("\n\n", "").ifBlank { message } else message
        return withNewline(body)
    }

    // Plans shaped as git's options shape them.

    /**
     * [steps] with each `fixup!`, `squash!` and `amend!` commit moved after the commit it names and marked, as git's
     * `--autosquash` does: the commit is found by its subject, then by the beginning of its id, then by the beginning of
     * its subject, among the commits before it; one that names none stays where it is.
     */
    private suspend fun autosquashed(steps: List<RebaseStep>): List<RebaseStep> {
        val subjects = steps.map { step -> step.takeIf { it is RebaseStep.Pick }?.commit?.let { objects.commit(it).subject } }
        val followers = HashMap<Int, MutableList<RebaseStep>>()
        val rootOf = HashMap<Int, Int>()
        val moved = HashSet<Int>()
        for ((i, subject) in subjects.withIndex()) {
            if (subject == null) continue
            val kind = PREFIXES.firstOrNull { subject.startsWith(it) } ?: continue
            var rest: String = subject
            while (true) rest = PREFIXES.firstOrNull { rest.startsWith(it) }?.let { rest.removePrefix(it) } ?: break
            val earlier = (0 until i).filter { subjects[it] != null }
            val target = earlier.firstOrNull { subjects[it] == rest }
                ?: earlier.firstOrNull { j -> rest.length >= 4 && rest.all { c -> c.isLetterOrDigit() } && steps[j].commit.toString().startsWith(rest.lowercase()) }
                ?: earlier.firstOrNull { subjects[it]!!.startsWith(rest) }
                ?: continue
            val root = rootOf[target] ?: target
            val commit = steps[i].commit!!
            val step = when (kind) {
                "squash! " -> RebaseStep.Squash(commit)
                "amend! " -> RebaseStep.Fixup(commit, FixupMessage.Use)
                else -> RebaseStep.Fixup(commit)
            }
            followers.getOrPut(root) { ArrayList() } += step
            rootOf[i] = root
            moved += i
        }
        return buildList {
            for ((i, step) in steps.withIndex()) {
                if (i in moved) continue
                add(step)
                followers[i]?.let { addAll(it) }
            }
        }
    }

    /**
     * [steps] with a [RebaseStep.UpdateRef] for each other branch at a commit they apply, other than one checked out in
     * any worktree, after that commit and any
     * squashes and fixups melded into it, as git's `--update-refs` adds them. The branch being rebased is left out.
     */
    private suspend fun withUpdateRefs(steps: List<RebaseStep>): List<RebaseStep> {
        val current = (references.head() as? Head.Branch)?.name
        // A branch checked out here or in another worktree stays where it is, as git leaves it.
        val checkedOut = checkedOutElsewhere() + listOfNotNull(current)
        val branches = references.branches().filter { it.name !in checkedOut }.groupBy({ it.id }, { it.name })
        val pending = LinkedHashSet<String>()
        return buildList {
            for ((i, step) in steps.withIndex()) {
                add(step)
                val commit = step.takeIf { it !is RebaseStep.Drop }?.commit
                commit?.let { branches[it]?.let(pending::addAll) }
                val next = steps.getOrNull(i + 1)
                if (pending.isNotEmpty() && next !is RebaseStep.Squash && next !is RebaseStep.Fixup) {
                    pending.sorted().forEach { add(RebaseStep.UpdateRef(it)) }
                    pending.clear()
                }
            }
        }
    }

    /** The branches checked out in the repository's other worktrees, by their `HEAD`s, as git looks for them. */
    private suspend fun checkedOutElsewhere(): Set<String> {
        val worktrees = "${recording.commonDirectory}/worktrees"
        if (storage.kind(worktrees) != StorageKind.Directory) return emptySet()
        return storage.list(worktrees).mapNotNull { name ->
            if ("$worktrees/$name" == gitDirectory) return@mapNotNull null
            storage.readWhole("$worktrees/$name/HEAD", limits)?.decodeToString()?.trim()?.takeIf { it.startsWith("ref: ") }?.removePrefix("ref: ")?.trim()
        }.toSet()
    }

    /**
     * The plan that keeps the branch's merges, as `--rebase-merges` makes one: each side of a merge first, from where it
     * began, ending with a label, then the branch itself, merging each side by its label. Where a side began from a
     * commit of the branch, that commit is labelled and the side resets to it.
     */
    private suspend fun mergesPlan(head: ObjectId, upstream: ObjectId): List<RebaseStep> {
        val inRange = only(head, exclude = upstream)
        val claimed = HashSet<ObjectId>()
        val labels = HashMap<ObjectId, String>()
        val used = hashSetOf("onto")
        val out = ArrayList<RebaseStep>()
        out += RebaseStep.Label("onto")
        fun unique(base: String): String {
            val clean = base.map { if (it.isLetterOrDigit() || it in "._-/") it else '-' }.joinToString("").trim('-', '/', '.').ifEmpty { "branch" }
            var name = clean
            var n = 2
            while (name in used || !RefNames.isWellFormed("refs/rewritten/$name")) name = "$clean-${n++}"
            used += name
            return name
        }
        fun labelFor(commit: ObjectId): String = labels.getOrPut(commit) {
            val name = unique("branch-point")
            val at = out.indexOfLast { it.commit == commit && it !is RebaseStep.Label }
            out.add(at + 1, RebaseStep.Label(name))
            name
        }
        suspend fun walk(tip: ObjectId): List<ObjectId> {
            val chain = ArrayList<ObjectId>()
            var at: ObjectId? = tip
            while (at != null && at in inRange && at !in claimed && at !in chain) {
                chain += at
                at = objects.commit(at).parents.firstOrNull()
            }
            return chain.asReversed()
        }
        suspend fun emit(tip: ObjectId, name: String?) {
            for (c in walk(tip)) {
                val commit = objects.commit(c)
                for ((i, p) in commit.parents.drop(1).withIndex()) {
                    if (p in inRange && p !in claimed) emit(p, unique(sideName(commit, i)))
                }
            }
            val chain = walk(tip)
            if (chain.isEmpty()) {
                if (name != null && tip !in labels) labels[tip] = name.also { n ->
                    val at = out.indexOfLast { it.commit == tip && it !is RebaseStep.Label }
                    out.add(at + 1, RebaseStep.Label(n))
                }
                return
            }
            claimed += chain
            val base = objects.commit(chain.first()).parents.firstOrNull()
            out += RebaseStep.Reset(if (base == null || base !in inRange) "onto" else labelFor(base))
            for (c in chain) {
                val commit = objects.commit(c)
                if (commit.parents.size > 1) {
                    // One label for each side; an octopus merges several, as git's plan writes it.
                    val sides = commit.parents.drop(1).map { side -> if (side in inRange) labelFor(side) else side.toString() }
                    out += RebaseStep.Merge(c, sides.first(), others = sides.drop(1))
                } else {
                    out += RebaseStep.Pick(c)
                }
            }
            if (name != null) {
                labels[chain.last()] = name
                out += RebaseStep.Label(name)
            }
        }
        emit(head, null)
        return out
    }

    // Small helpers.

    private suspend fun done() = state.lines("done") { objects.find(it) }

    private suspend fun appendRewritten(writable: WritableGitStorage, old: ObjectId, new: ObjectId) {
        val list = state.text("rewritten-list").orEmpty().lines().filter { it.isNotBlank() }
        writeList(writable, list + "$old $new")
    }

    private suspend fun writeList(writable: WritableGitStorage, lines: List<String>) {
        if (lines.isEmpty()) state.remove(writable, "rewritten-list") else state.write(writable, "rewritten-list", lines.joinToString("") { "$it\n" })
    }

    private suspend fun emptyMode(): EmptyCommits {
        val st = state
        return when {
            storage.stat("${st.dir}/drop_redundant_commits") != null -> EmptyCommits.Drop
            storage.stat("${st.dir}/keep_redundant_commits") != null -> EmptyCommits.Keep
            else -> EmptyCommits.Stop
        }
    }

    private suspend fun committer(options: RebaseOptions): Person = options.committer ?: recording.configuredPerson()
        ?: throw IllegalArgumentException("A rebase needs a committer: give one, or set user.name and user.email")

    private fun pickOptions(options: RebaseOptions, who: Person) =
        PickOptions(
            committer = who, conflictStyle = options.conflictStyle, directoryRenames = options.directoryRenames,
            strategyOptions = options.strategyOptions, drivers = options.drivers,
        )

    private suspend fun refuseInProgress() {
        if (state.active() || storage.stat("$gitDirectory/rebase-apply") != null) conflict("A rebase is in progress: carry on with it, skip, or abort it")
        if (MergeFiles(storage, gitDirectory, limits).heads().isNotEmpty()) conflict("A merge is in progress: finish it with a commit, or abort it")
        val sequence = Sequencer(storage, gitDirectory, limits)
        if (sequence.stopped() != null || sequence.active()) conflict("A cherry-pick or revert is in progress: carry on with it, skip, or abort it")
    }

    private suspend fun currentHead(): ObjectId = when (val head = references.head()) {
        is Head.Branch -> head.id
        is Head.Detached -> head.id
        is Head.Unborn -> refused("The branch has no commit yet")
    }

    private suspend fun line(step: RebaseStep): RebaseState.Line = when (step) {
        is RebaseStep.Break -> RebaseState.Line("break", null, null)
        is RebaseStep.Exec -> {
            if (step.text.isBlank() || '\n' in step.text || '\r' in step.text) refused("An exec step's command must be one line")
            RebaseState.Line("exec", null, null, step.text)
        }
        is RebaseStep.Label -> RebaseState.Line("label", null, null, labelName(step.name))
        is RebaseStep.Reset -> RebaseState.Line("reset", null, null, labelName(step.name))
        is RebaseStep.UpdateRef -> {
            if (!step.ref.startsWith("refs/") || !RefNames.isWellFormed(step.ref)) refused("\"${step.ref.take(200)}\" is not a reference an update-ref can move")
            RebaseState.Line("update-ref", null, null, step.ref)
        }
        is RebaseStep.Merge -> {
            val original = step.original?.let { objects.commit(it) }
            val labels = (listOf(step.label) + step.others).joinToString(" ") { labelName(it) }
            RebaseState.Line("merge", original?.id, original?.let { todoSubject(it.message) }, labels, if (original != null && step.reword) "-c" else null)
        }
        is RebaseStep.Fixup -> {
            val commit = objects.commit(step.commit)
            val flag = when (step.message) {
                FixupMessage.Keep -> null
                FixupMessage.Use -> "-C"
                FixupMessage.Edit -> "-c"
            }
            RebaseState.Line("fixup", commit.id, todoSubject(commit.message), flag = flag)
        }
        else -> {
            val commit = objects.commit(step.commit!!)
            RebaseState.Line(step.command, commit.id, todoSubject(commit.message))
        }
    }

    private suspend fun step(line: RebaseState.Line): RebaseStep {
        val id = line.commit
        return when (line.command) {
            "pick" -> RebaseStep.Pick(id!!)
            "reword" -> RebaseStep.Reword(id!!, state.given(id) ?: objects.commit(id).message)
            "edit" -> RebaseStep.Edit(id!!)
            "squash" -> RebaseStep.Squash(id!!, state.given(id))
            "fixup" -> RebaseStep.Fixup(id!!, when (line.flag) { "-C" -> FixupMessage.Use; "-c" -> FixupMessage.Edit; else -> FixupMessage.Keep })
            "drop" -> RebaseStep.Drop(id!!)
            "exec" -> RebaseStep.Exec(line.arg!!)
            "label" -> RebaseStep.Label(line.arg!!)
            "reset" -> RebaseStep.Reset(line.arg!!)
            "update-ref" -> RebaseStep.UpdateRef(line.arg!!)
            "merge" -> line.arg!!.split(' ').let { labels -> RebaseStep.Merge(id, labels.first(), line.flag == "-c", labels.drop(1)) }
            else -> RebaseStep.Break
        }
    }

    /**
     * Whether rebasing [head] onto [onto], from [upstream], would change nothing: [onto] is where the branch began from
     * already, as git judges a branch up to date.
     */
    private suspend fun upToDate(head: ObjectId, upstream: ObjectId, onto: ObjectId): Boolean {
        val bases = merges.mergeBases(onto, head)
        if (bases != listOf(onto)) return false
        if (upstream == onto) return true
        return merges.mergeBases(upstream, head) == listOf(onto)
    }

    /**
     * The commits [head] has that [upstream] does not, oldest first, as git replays them: no merge commits, and none
     * whose change [upstream]'s own commits have made already.
     */
    private suspend fun replayed(head: ObjectId, upstream: ObjectId): List<ObjectId> {
        val ours = only(head, exclude = upstream)
        val theirs = only(upstream, exclude = head)
        val applied = theirs.filter { objects.commit(it).parents.size == 1 }.mapNotNull { patchId(it) }.toSet()
        return ordered(ours).filter { id ->
            val commit = objects.commit(id)
            commit.parents.size <= 1 && (applied.isEmpty() || patchId(id)?.let { it !in applied } ?: true)
        }
    }

    /** What [from] reaches that [exclude] does not. */
    private suspend fun only(from: ObjectId, exclude: ObjectId): Set<ObjectId> {
        val excluded = reachable(exclude)
        val found = LinkedHashSet<ObjectId>()
        val waiting = ArrayDeque(listOf(from))
        while (waiting.isNotEmpty()) {
            val id = waiting.removeFirst()
            if (id in excluded || !found.add(id) || !objects.contains(id)) continue
            waiting += objects.commit(id).parents
        }
        return found
    }

    private suspend fun reachable(from: ObjectId): Set<ObjectId> {
        val seen = HashSet<ObjectId>()
        val waiting = ArrayDeque(listOf(from))
        while (waiting.isNotEmpty()) {
            val id = waiting.removeLast()
            if (!seen.add(id) || !objects.contains(id)) continue
            waiting += objects.commit(id).parents
        }
        return seen
    }

    /** [ids], parents before children, the oldest first among those ready. */
    private suspend fun ordered(ids: Set<ObjectId>): List<ObjectId> {
        val commits = ids.associateWith { objects.commit(it) }
        val ordered = ArrayList<ObjectId>()
        val placed = HashSet<ObjectId>()
        while (ordered.size < commits.size) {
            val ready = commits.values.filter { it.id !in placed && it.parents.all { p -> p !in commits || p in placed } }
            // History that leads back to itself cannot be made with ids that are checked as kgit checks them; refuse it
            // rather than loop, should it ever be read.
            if (ready.isEmpty()) damaged("The history from ${commits.keys.first()} leads back to itself")
            val next = ready.minWith(compareBy<Commit> { it.committer.at }.thenBy { it.id.toString() })
            ordered += next.id
            placed += next.id
        }
        return ordered
    }

    /**
     * What [id] changed, as one value that two commits making the same change share whatever their ids, as git's patch
     * id is: each file's changed lines and the lines around them, without whitespace or line numbers. Null for a commit
     * that changed nothing.
     */
    private suspend fun patchId(id: ObjectId): String? {
        val commit = objects.commit(id)
        val changes = differences.between(commit.parents.firstOrNull(), id, renames = false)
        if (changes.isEmpty()) return null
        val sha = Sha1()
        for (change in changes.sortedBy { it.newPath ?: it.oldPath }) {
            sha.update("${change.oldPath} ${change.newPath} ${change.oldMode} ${change.newMode}\n".encodeToByteArray())
            val lines = differences.lines(change)
            if (lines.binary || lines.tooLarge) {
                sha.update("${change.oldId} ${change.newId}\n".encodeToByteArray())
                continue
            }
            for (hunk in lines.hunks) for (l in hunk.lines) {
                sha.update((l.kind.name.first() + l.text.filterNot(Char::isWhitespace) + "\n").encodeToByteArray())
            }
        }
        return sha.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private companion object {
        val EMPTY_TREE = ObjectId.parse("4b825dc642cb6eb9a060e54bf8d69288fbee4904")
        val ZERO = ObjectId.parse("0000000000000000000000000000000000000000")

        fun withNewline(text: String) = if (text.endsWith("\n")) text else "$text\n"

        /** The prefixes `--autosquash` reads, as git reads them. */
        val PREFIXES = listOf("fixup! ", "squash! ", "amend! ")

        /** The branch a merge's message names, as git's own merge messages name it. */
        val SIDE = Regex("^Merge (?:remote-tracking )?branch '([^']+)'")
        private val QUOTED = Regex("'([^']+)'")

        /**
         * The label for side [i] of [commit]: the branch its message names, as git names labels; for an octopus, the
         * i-th name its message quotes, `Merge branches 'one' and 'two'`, as git's plan names them.
         */
        fun sideName(commit: Commit, i: Int): String = when {
            commit.parents.size > 2 && commit.subject.startsWith("Merge ") -> QUOTED.findAll(commit.subject).map { it.groupValues[1] }.elementAtOrNull(i) ?: "branch"
            else -> SIDE.find(commit.subject)?.groupValues?.get(1) ?: "branch"
        }

        /** The line a reflog names a commit by, as git's rebase writes it: the message's first line. */
        fun subjectOf(message: String) = message.lineSequence().map(String::trimEnd).firstOrNull(String::isNotEmpty).orEmpty()
    }
}

/**
 * One command of a rebase's plan, as `git rebase -i` names them; see [Rebases.plan] and [Rebases.rebase]. [commit] is
 * null only for [Break].
 */
sealed class RebaseStep(internal val command: String) {
    abstract val commit: ObjectId?

    /** Apply [commit] as it is. */
    class Pick(override val commit: ObjectId) : RebaseStep("pick")

    /** Apply [commit] with [message] in place of its own, as `reword` does once the editor has given one. */
    class Reword(override val commit: ObjectId, val message: String) : RebaseStep("reword")

    /** Apply [commit] and stop after it, for it to be changed, as `edit` does: [Rebases.proceed] carries on. */
    class Edit(override val commit: ObjectId) : RebaseStep("edit")

    /**
     * Meld [commit] into the commit before it, as `squash` does: at the end of a run of them, with every message
     * combined as git's editor offers them, or [message] when given.
     */
    class Squash(override val commit: ObjectId, val message: String? = null) : RebaseStep("squash")

    /**
     * Meld [commit] into the commit before it, as `fixup` does: keeping that commit's message, or, with [message]
     * [FixupMessage.Use] or [FixupMessage.Edit], this commit's, as `fixup -C` and `fixup -c` do, without the `amend!`
     * line of an `amend!` commit.
     */
    class Fixup(override val commit: ObjectId, val message: FixupMessage = FixupMessage.Keep) : RebaseStep("fixup")

    /** Leave [commit] out, as `drop` does. */
    class Drop(override val commit: ObjectId) : RebaseStep("drop")

    /** Stop here, as `break` does: [Rebases.proceed] carries on. */
    object Break : RebaseStep("break") {
        override val commit: ObjectId? = null
    }

    /**
     * Run [text], as `exec` does: kgit runs no program, so [RebaseOptions.exec] is called with it. A failure, or
     * changes it leaves in the index or the working tree, stop the rebase, as git's do.
     */
    class Exec(val text: String) : RebaseStep("exec") {
        override val commit: ObjectId? = null
    }

    /** Name where the rebase has got to [name], as `label` does, for a later [Reset] or [Merge]. */
    class Label(val name: String) : RebaseStep("label") {
        override val commit: ObjectId? = null
    }

    /** Go back to the commit labelled [name], or named so, as `reset` does; `onto` is where the rebase began. */
    class Reset(val name: String) : RebaseStep("reset") {
        override val commit: ObjectId? = null
    }

    /**
     * Merge the commit labelled [label] into where the rebase has got to, as `merge` does: with [original]'s message and
     * author, as `merge -C` does, or `merge -c` when [reword], which takes it as it is, since there is no editor; without
     * one, as `Merge branch '<label>'`. Where [original]'s parents are already those, it is reused as it is.
     *
     * With [others], the labels of an octopus's further sides, all are merged at once by git's octopus strategy, as
     * `merge -C <commit> one two` does in git's plan.
     */
    class Merge(val original: ObjectId?, val label: String, val reword: Boolean = false, val others: List<String> = emptyList()) : RebaseStep("merge") {
        override val commit: ObjectId? get() = original
    }

    /** Move the branch [ref], `refs/heads/…`, to where the rebase has got to, once it finishes, as `update-ref` does. */
    class UpdateRef(val ref: String) : RebaseStep("update-ref") {
        override val commit: ObjectId? = null
    }

    override fun toString(): String = when (this) {
        is Exec -> "exec $text"
        is Label -> "label $name"
        is Reset -> "reset $name"
        is UpdateRef -> "update-ref $ref"
        is Merge -> "merge" + (original?.let { " ${if (reword) "-c" else "-C"} $it" } ?: "") + " $label" + others.joinToString("") { " $it" }
        is Fixup -> "fixup" + when (message) { FixupMessage.Keep -> ""; FixupMessage.Use -> " -C"; FixupMessage.Edit -> " -c" } + " $commit"
        else -> "$command${commit?.let { " $it" } ?: ""}"
    }
}

/** Whose message a [RebaseStep.Fixup] keeps. */
enum class FixupMessage {
    /** The commit melded into, as `fixup` keeps it. */
    Keep,

    /** The fixup's own, as `fixup -C` uses it. */
    Use,

    /** The fixup's own, as `fixup -c` uses it; written as `-c` for git, and taken as it is, since there is no editor. */
    Edit,
}

/** How a rebase goes; see [Rebases.rebase]. */
class RebaseOptions(
    /** Who makes the commits, and when: from `user.name` and `user.email`, now, unless given. */
    val committer: Person? = null,
    /**
     * What becomes of a commit that comes out empty, its change on the new base already: left out without a plan, as
     * `git rebase` does, and stopped at with one, as `git rebase -i` does, unless given. Only for [Rebases.rebase].
     */
    val empty: EmptyCommits? = null,
    /** How conflicts are written: `merge.conflictStyle`, or else [ConflictStyle.Merge], unless given. */
    val conflictStyle: ConflictStyle? = null,
    /** Whether a directory renamed on one side is followed: `merge.directoryRenames`, unless given. */
    val directoryRenames: DirectoryRenames? = null,
    /** Asked for proposals when a commit stops with conflicts; they come back in [RebaseResult.Stopped.proposals]. */
    val resolver: ConflictResolver? = null,
    /**
     * The options of git's default strategy, `-X`, as [MergeOptions.strategyOptions] takes them, for each commit
     * replayed: none unless given. They are not kept for carrying on, so give them again to [Rebases.proceed].
     */
    val strategyOptions: StrategyOptions = StrategyOptions(),
    /** Functions for the merge drivers `.gitattributes` names, as [MergeOptions.drivers] takes them. */
    val drivers: Map<String, MergeDriver> = emptyMap(),
    /** Whether the plan keeps the branch's merges, as `--rebase-merges` does; see [Rebases.plan]. */
    val rebaseMerges: Boolean = false,
    /**
     * Whether `fixup!`, `squash!` and `amend!` commits are moved after the commits they name, as `--autosquash` does:
     * for [Rebases.plan], `rebase.autoSquash` unless given, and for [Rebases.rebase] without a plan, only when given, as
     * git reads it.
     */
    val autosquash: Boolean? = null,
    /** Whether other branches at the commits rebased are moved with them, as `--update-refs` does: `rebase.updateRefs` unless given. */
    val updateRefs: Boolean? = null,
    /**
     * Carries out a [RebaseStep.Exec], where git would run its command: called with the command, it returns whether it
     * succeeded. kgit runs no program itself, so a plan with an exec and no function here is refused.
     */
    val exec: (suspend (command: String) -> Boolean)? = null,
)

/** Why a rebase stopped; see [RebaseResult.Stopped]. */
enum class RebaseStop {
    /** A commit's change conflicts: resolve and stage each conflict, then [Rebases.proceed]. */
    Conflict,

    /** An [RebaseStep.Edit] was applied: change the commit as wanted, then [Rebases.proceed]. */
    Edit,

    /** A [RebaseStep.Break]. */
    Break,

    /** A commit came out empty: [Rebases.skip] it, or [Rebases.proceed] to leave it out too. */
    Empty,

    /** A [RebaseStep.Exec] failed, or left changes: put things right, then [Rebases.proceed]. */
    Exec,
}

/** What a rebase did; see [Rebases.rebase]. */
sealed interface RebaseResult {
    /** Nothing would change, and nothing was written. */
    object UpToDate : RebaseResult {
        override fun toString(): String = "Already up to date"
    }

    /** Finished: the branch, or `HEAD` when none was checked out, is at [head]. */
    class Finished internal constructor(val head: ObjectId) : RebaseResult {
        override fun toString(): String = "Rebased to $head"
    }

    /**
     * Stopped, for [reason], at [commit], which is null for a [RebaseStep.Break]; with [conflicts] to resolve and stage
     * for [RebaseStop.Conflict]. [Rebases.proceed], [Rebases.skip] or [Rebases.abort] carry on; [proposals] are what
     * [RebaseOptions.resolver] proposed, for [Merges.accept].
     */
    class Stopped internal constructor(
        val reason: RebaseStop,
        val commit: ObjectId?,
        val conflicts: List<Conflict>,
        val notes: List<String>,
        val proposals: List<CheckedProposal>,
    ) : RebaseResult {
        override fun toString(): String = "Stopped for $reason" + (commit?.let { " at $it" } ?: "")
    }
}

/** A rebase in progress, git's or kgit's; see [Rebases.inProgress]. */
class RebaseInProgress internal constructor(
    /** The branch being rebased, `refs/heads/…`, or null for a detached `HEAD`. */
    val branch: String?,
    /** The new base. */
    val onto: ObjectId,
    /** Where the branch was before the rebase. */
    val originalHead: ObjectId,
    /** The commit stopped at, or null at a break. */
    val stoppedAt: ObjectId?,
    /** What is left of the plan, in order. */
    val remaining: List<RebaseStep>,
) {
    override fun toString(): String = "Rebase of ${branch ?: "HEAD"} onto $onto, ${remaining.size} left"
}
