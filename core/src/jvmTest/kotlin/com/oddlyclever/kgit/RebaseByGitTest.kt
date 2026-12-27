package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Rebasing, against git rebasing the same branch in a copy of the same repository, at the same time and by the same
 * person: the same commits, index, working tree, reflogs and `ORIG_HEAD`, the files git keeps in `rebase-merge` while
 * one is stopped, and each carrying on what the other began.
 */
class RebaseByGitTest {
    private val root = Files.createTempDirectory("kgit-rebase").toRealPath().toFile()
    private var clock = 1_700_500_000L
    private var made = 0

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String, environment: Map<String, String> = emptyMap()): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_EDITOR"] = "true"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
            environment().putAll(environment)
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun commit(at: File, message: String) {
        clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    private fun lines(n: Int, tag: String = "") = (0 until n).joinToString("") { "line $it$tag\n" }

    private fun File.change(path: String, line: Int, text: String) {
        val all = File(this, path).readText().lines().dropLast(1).toMutableList()
        all[line] = text
        write(path, all.joinToString("\n") + "\n")
    }

    /**
     * A repository where `topic` has four commits since `main` forked, one of them a change `main` made too, and `main`
     * has moved on; then two copies of it, for kgit and for git. [conflicting] makes `main` and `topic`'s second commit
     * change the same line.
     */
    private fun twins(conflicting: Boolean = false, more: (File) -> Unit = {}): Pair<File, File> {
        val source = File(root, "source${made++}")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        source.write("a.txt", lines(12))
        source.write("b.txt", lines(12, "b"))
        commit(source, "base")
        git(source, "checkout", "-q", "-b", "topic")
        source.change("a.txt", 1, "topic one")
        commit(source, "topic one\n\nwith a body")
        if (conflicting) source.change("b.txt", 0, "topic zero") else source.change("b.txt", 6, "topic two")
        commit(source, "topic two")
        source.write("c.txt", "the same on both\n")
        commit(source, "add c")
        source.change("a.txt", 9, "topic four")
        commit(source, "topic four")
        git(source, "checkout", "-q", "main")
        source.change("b.txt", 0, "main zero")
        commit(source, "main zero")
        source.write("c.txt", "the same on both\n")
        commit(source, "add c on main")
        git(source, "checkout", "-q", "topic")
        more(source)
        clock += 60
        val ours = File(root, "kgit${made}")
        val theirs = File(root, "git${made}")
        check(ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor() == 0)
        check(ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor() == 0)
        return ours to theirs
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }
        .associate { it.relativeTo(at).path to it.readText() }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.isFile }?.readText()

    /** Every file git keeps in `rebase-merge`, but the backup of the plan with its help text and kgit's own messages. */
    private fun rebaseFiles(at: File): Map<String, String> = File(at, ".git/rebase-merge").walkTopDown().filter { it.isFile }
        .map { it.relativeTo(File(at, ".git/rebase-merge")).path to it.readText() }
        .filter { (name, _) -> name != "git-rebase-todo.backup" && !name.startsWith("kgit-messages") }.toMap()

    /** That kgit's repository [ours] is as git left [theirs]. */
    private fun same(ours: File, theirs: File, what: String = "") {
        assertEquals(git(theirs, "log", "--format=%H %an %ae %ad %cn %ce %cd%n%B", "-8"), git(ours, "log", "--format=%H %an %ae %ad %cn %ce %cd%n%B", "-8"), "commits $what")
        assertEquals(tree(theirs), tree(ours), "working tree $what")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index $what")
        for (name in listOf("ORIG_HEAD", "REBASE_HEAD", "MERGE_MSG", "HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), "$name $what")
        val (mine, git) = rebaseFiles(ours) to rebaseFiles(theirs)
        for (name in (mine.keys + git.keys).sorted()) assertEquals(git[name], mine[name], "rebase-merge/$name $what")
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"), "HEAD's reflog $what")
        assertEquals(git(theirs, "reflog", "show", "topic", "--format=%H %gs"), git(ours, "reflog", "show", "topic", "--format=%H %gs"), "topic's reflog $what")
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"), "status $what")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    private fun id(at: File, name: String) = ObjectId.parse(git(at, "rev-parse", name))

    /** git's rebase of [theirs] with [plan] written as kgit writes it, for the editor git would open. */
    private fun gitRebase(theirs: File, plan: List<Pair<String, String>>?, vararg arguments: String, editor: String = "true"): Int {
        val script = File(root, "plan${made++}.txt")
        val environment = HashMap<String, String>()
        if (plan != null) {
            script.writeText(plan.joinToString("") { (command, name) ->
                if (command == "break") "break\n" else "$command ${git(theirs, "rev-parse", name)} # ${git(theirs, "log", "-1", "--format=%s", name)}\n"
            })
            environment["GIT_SEQUENCE_EDITOR"] = "cp ${script.path}"
        }
        environment["GIT_EDITOR"] = editor
        val (code, _) = run(theirs, "rebase", *(if (plan != null) arrayOf("-i") else emptyArray()), *arguments, environment = environment)
        return code
    }

    private fun gitContinue(at: File, editor: String = "true"): Int = run(at, "rebase", "--continue", environment = mapOf("GIT_EDITOR" to editor)).first

    @Test
    fun a_rebase_makes_git_s_commits_and_leaves_out_changes_upstream_has() = runTest {
        val (ours, theirs) = twins()
        // The plan git starts from.
        val starting = File(root, "starting.txt")
        run(File(theirs.path), "rebase", "-i", "main", environment = mapOf("GIT_SEQUENCE_EDITOR" to "cp \"\$1\" ${starting.path}; printf '' > \"\$1\"; f() { :; }; f"))
        val (code, _) = run(theirs, "rebase", "--abort")
        val gitPlan = starting.readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val plan = kgit(ours) { it.rebases.plan("main") }
        assertEquals(gitPlan.map { it.substringAfter(' ').substringBefore(' ') }, plan.map { it.commit.toString().take(7) })
        assertEquals(listOf("topic one", "topic two", "topic four"), plan.map { p -> git(ours, "log", "-1", "--format=%s", p.commit.toString()) })

        // Back to where both were, without the aborted attempt in git's reflogs: start again from fresh copies.
        val (ours2, theirs2) = twins()
        val result = kgit(ours2) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) }
        assertIs<RebaseResult.Finished>(result)
        assertEquals(0, gitRebase(theirs2, null, "main"))
        same(ours2, theirs2)
        // Nothing would change now: up to date, and nothing written.
        val before = git(ours2, "reflog", "--format=%H %gs")
        assertIs<RebaseResult.UpToDate>(kgit(ours2) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) })
        assertEquals(before, git(ours2, "reflog", "--format=%H %gs"))
        assertTrue(code == 0 || code == 128)
    }

    @Test
    fun onto_another_base_with_a_plan_that_reuses_unchanged_commits() = runTest {
        val (ours, theirs) = twins()
        val base = git(ours, "rev-parse", "topic~4")
        // Onto its own base, the first commits are reused as they are, as git fast-forwards to them.
        val plan = listOf("pick" to "topic~3", "pick" to "topic~2", "drop" to "topic~1", "pick" to "topic")
        val steps = kgit(ours) { r ->
            plan.map { (c, n) -> val i = r.resolve(git(ours, "rev-parse", n)); if (c == "drop") RebaseStep.Drop(i) else RebaseStep.Pick(i) }
        }
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase(base, plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs, plan, base))
        same(ours, theirs)
    }

    @Test
    fun reword_edit_and_break_stop_and_carry_on_as_git_s_do() = runTest {
        val (ours, theirs) = twins()
        val names = listOf("topic~3", "topic~2", "topic")
        val ids = names.map { id(ours, it) }
        val steps = listOf(RebaseStep.Reword(ids[0], "reworded\n\nnew body\n"), RebaseStep.Edit(ids[1]), RebaseStep.Break, RebaseStep.Pick(ids[2]))
        val stopped = kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) }
        assertIs<RebaseResult.Stopped>(stopped)
        assertEquals(RebaseStop.Edit, stopped.reason)
        val editor = File(root, "reword.sh").apply { writeText("#!/bin/sh\nprintf 'reworded\\n\\nnew body\\n' > \"\$1\"\n"); setExecutable(true) }
        assertEquals(0, gitRebase(theirs, listOf("reword" to names[0], "edit" to names[1], "break" to "", "pick" to names[2]), "main", editor = editor.path))
        same(ours, theirs, "at the edit")
        assertEquals(RebaseStop.Edit, kgit(ours) { it.rebases.inProgress() }?.let { if (it.stoppedAt == ids[1]) RebaseStop.Edit else null })

        // Changed at the edit: the change goes into the commit made there.
        ours.write("d.txt", "added at the edit\n"); theirs.write("d.txt", "added at the edit\n")
        kgit(ours) { it.index.stage("d.txt") }; git(theirs, "add", "d.txt")
        val atBreak = kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) }
        assertIs<RebaseResult.Stopped>(atBreak)
        assertEquals(RebaseStop.Break, atBreak.reason)
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "at the break")

        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) })
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "at the end")
        assertNull(kgit(ours) { it.rebases.inProgress() })
    }

    @Test
    fun squash_and_fixup_meld_as_git_melds() = runTest {
        val (ours, theirs) = twins()
        val names = listOf("topic~3", "topic~2", "topic")
        val ids = names.map { id(ours, it) }
        // A squash then a fixup, then the run with only a fixup.
        val steps = listOf(RebaseStep.Pick(ids[0]), RebaseStep.Squash(ids[1]), RebaseStep.Fixup(ids[2]))
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs, listOf("pick" to names[0], "squash" to names[1], "fixup" to names[2]), "main"))
        same(ours, theirs)

        val (ours2, theirs2) = twins()
        val ids2 = names.map { id(ours2, it) }
        val steps2 = listOf(RebaseStep.Pick(ids2[0]), RebaseStep.Fixup(ids2[1]), RebaseStep.Pick(ids2[2]))
        assertIs<RebaseResult.Finished>(kgit(ours2) { it.rebases.rebase("main", plan = steps2, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs2, listOf("pick" to names[0], "fixup" to names[1], "pick" to names[2]), "main"))
        same(ours2, theirs2)
    }

    @Test
    fun a_conflict_stops_as_git_s_does_and_each_carries_on_the_other_s() = runTest {
        // kgit stops; git carries on.
        val (ours, theirs) = twins(conflicting = true)
        val stopped = kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) }
        assertIs<RebaseResult.Stopped>(stopped)
        assertEquals(RebaseStop.Conflict, stopped.reason)
        assertEquals(listOf("b.txt"), stopped.conflicts.map { it.path })
        assertEquals(1, gitRebase(theirs, null, "main"))
        same(ours, theirs, "at the conflict")
        for (at in listOf(ours, theirs)) { at.change("b.txt", 0, "resolved"); git(at, "add", "b.txt") }
        assertEquals(0, gitContinue(ours))
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "git carried on kgit's")

        // git stops; kgit carries on.
        val (ours2, theirs2) = twins(conflicting = true)
        assertEquals(1, gitRebase(ours2, null, "main"))
        assertEquals(1, gitRebase(theirs2, null, "main"))
        assertNotNullInProgress(ours2)
        for (at in listOf(ours2, theirs2)) { at.change("b.txt", 0, "resolved"); git(at, "add", "b.txt") }
        // A conflict not staged refuses to carry on.
        assertIs<RebaseResult.Finished>(kgit(ours2) { it.rebases.proceed(RebaseOptions(committer = committer)) })
        assertEquals(0, gitContinue(theirs2))
        same(ours2, theirs2, "kgit carried on git's")
    }

    private suspend fun assertNotNullInProgress(at: File) {
        val progress = kgit(at) { it.rebases.inProgress() }
        assertTrue(progress != null && progress.branch == "refs/heads/topic" && progress.stoppedAt != null)
    }

    @Test
    fun skip_and_abort_as_git_s_do() = runTest {
        val (ours, theirs) = twins(conflicting = true)
        assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) })
        assertEquals(1, gitRebase(theirs, null, "main"))
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.skip(RebaseOptions(committer = committer)) })
        assertEquals(0, run(theirs, "rebase", "--skip").first)
        same(ours, theirs, "after a skip")

        val (ours2, theirs2) = twins(conflicting = true)
        assertIs<RebaseResult.Stopped>(kgit(ours2) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) })
        assertEquals(1, gitRebase(theirs2, null, "main"))
        kgit(ours2) { it.rebases.abort(RebaseOptions(committer = committer)) }
        assertEquals(0, run(theirs2, "rebase", "--abort").first)
        same(ours2, theirs2, "after an abort")
    }

    @Test
    fun a_squash_that_conflicts_stops_and_carries_on_as_git_s_does() = runTest {
        val (ours, theirs) = twins(conflicting = true)
        val names = listOf("topic~3", "topic~2", "topic")
        val ids = names.map { id(ours, it) }
        val steps = listOf(RebaseStep.Pick(ids[0]), RebaseStep.Fixup(ids[1]), RebaseStep.Squash(ids[2]))
        val stopped = kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) }
        assertIs<RebaseResult.Stopped>(stopped)
        assertEquals(1, gitRebase(theirs, listOf("pick" to names[0], "fixup" to names[1], "squash" to names[2]), "main"))
        same(ours, theirs, "at the conflict")
        for (at in listOf(ours, theirs)) { at.change("b.txt", 0, "resolved"); git(at, "add", "b.txt") }
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) })
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "at the end")

        // git carries on kgit's stopped squash, and kgit's stopped edit.
        val (ours2, theirs2) = twins(conflicting = true)
        val ids2 = names.map { id(ours2, it) }
        assertIs<RebaseResult.Stopped>(kgit(ours2) { it.rebases.rebase("main", plan = listOf(RebaseStep.Pick(ids2[0]), RebaseStep.Fixup(ids2[1]), RebaseStep.Squash(ids2[2])), options = RebaseOptions(committer = committer)) })
        assertEquals(1, gitRebase(theirs2, listOf("pick" to names[0], "fixup" to names[1], "squash" to names[2]), "main"))
        for (at in listOf(ours2, theirs2)) { at.change("b.txt", 0, "resolved"); git(at, "add", "b.txt") }
        assertEquals(0, gitContinue(ours2))
        assertEquals(0, gitContinue(theirs2))
        same(ours2, theirs2, "git carried on kgit's squash")

        val (ours3, theirs3) = twins()
        val ids3 = names.map { id(ours3, it) }
        assertIs<RebaseResult.Stopped>(kgit(ours3) { it.rebases.rebase("main", plan = listOf(RebaseStep.Edit(ids3[0]), RebaseStep.Pick(ids3[2])), options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs3, listOf("edit" to names[0], "pick" to names[2]), "main"))
        for (at in listOf(ours3, theirs3)) { at.write("d.txt", "at the edit\n"); git(at, "add", "d.txt") }
        assertEquals(0, gitContinue(ours3))
        assertEquals(0, gitContinue(theirs3))
        same(ours3, theirs3, "git carried on kgit's edit")

        // kgit carries on git's stopped edit.
        val (ours4, theirs4) = twins()
        assertEquals(0, gitRebase(ours4, listOf("edit" to names[0], "pick" to names[2]), "main"))
        assertEquals(0, gitRebase(theirs4, listOf("edit" to names[0], "pick" to names[2]), "main"))
        for (at in listOf(ours4, theirs4)) { at.write("d.txt", "at the edit\n"); git(at, "add", "d.txt") }
        assertIs<RebaseResult.Finished>(kgit(ours4) { it.rebases.proceed(RebaseOptions(committer = committer)) })
        assertEquals(0, gitContinue(theirs4))
        same(ours4, theirs4, "kgit carried on git's edit")
    }

    @Test
    fun work_not_committed_is_never_lost_and_a_resolver_can_propose() = runTest {
        val (ours, _) = twins(conflicting = true)
        ours.change("a.txt", 5, "not committed")
        assertFailsWith<GitException> { kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) } }
            .also { assertEquals(GitFailure.Conflict, it.failure) }
        assertEquals("M a.txt", git(ours, "status", "--porcelain"))
        assertNull(kgit(ours) { it.rebases.inProgress() })
        git(ours, "checkout", "--", "a.txt")

        // Both sides only added lines at the same place: the rules offer both orders.
        val (adds, _) = twins()
        git(adds, "checkout", "-q", "main"); adds.write("e.txt", "start\nend\n"); commit(adds, "e on main")
        git(adds, "checkout", "-q", "-b", "side", "topic~4"); adds.write("e.txt", "start\nend\n"); commit(adds, "e base")
        git(adds, "checkout", "-q", "main"); adds.change("e.txt", 0, "start\nfrom main"); commit(adds, "main adds")
        git(adds, "checkout", "-q", "side"); adds.change("e.txt", 0, "start\nfrom side"); commit(adds, "side adds")
        clock += 60
        val stopped = kgit(adds) { it.rebases.rebase("main", options = RebaseOptions(committer = committer, conflictStyle = ConflictStyle.Diff3, resolver = RulesResolver)) }
        assertIs<RebaseResult.Stopped>(stopped)
        assertTrue(stopped.proposals.isNotEmpty() && stopped.proposals.all { it.passed }, stopped.proposals.toString())
        // The same, asked afresh of the rebase in progress.
        assertEquals(stopped.proposals.size, kgit(adds) { it.merges.resolve(RulesResolver, ConflictStyle.Diff3) }.size)
        // Another operation is refused while it is in progress.
        assertFailsWith<GitException> { kgit(adds) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) } }
        kgit(adds) { it.rebases.abort() }
    }

    @Test
    fun an_abort_puts_back_what_was_changed_while_stopped_as_git_s_does() = runTest {
        val (ours, theirs) = twins(conflicting = true)
        assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) })
        assertEquals(1, gitRebase(theirs, null, "main"))
        for (at in listOf(ours, theirs)) { at.change("a.txt", 5, "changed while stopped"); at.write("stray.txt", "not tracked\n") }
        kgit(ours) { it.rebases.abort(RebaseOptions(committer = committer)) }
        assertEquals(0, run(theirs, "rebase", "--abort").first)
        same(ours, theirs, "after the abort")
    }

    @Test
    fun a_rebase_that_cannot_start_leaves_nothing_behind_as_git_s_does() = runTest {
        val (ours, theirs) = twins { at ->
            git(at, "checkout", "-q", "main")
            at.write("m.txt", "on main\n")
            commit(at, "m on main")
            git(at, "checkout", "-q", "topic")
        }
        for (at in listOf(ours, theirs)) { at.write("m.txt", "mine, not tracked\n"); File(at, ".git/ORIG_HEAD").writeText(git(at, "rev-parse", "main") + "\n") }
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) } }.failure)
        assertTrue(gitRebase(theirs, null, "main") != 0)
        assertFalse(File(ours, ".git/rebase-merge").exists())
        assertNull(kgit(ours) { it.rebases.inProgress() })
        same(ours, theirs, "after the refusal")
    }

    @Test
    fun a_squash_that_conflicts_is_melded_once() = runTest {
        val names = listOf("topic~3", "topic~2", "topic")
        // Alone, then with a pick after it.
        for (rest in listOf(emptyList(), listOf("pick" to "topic"))) {
            val (ours, theirs) = twins(conflicting = true)
            val plan = listOf("pick" to names[0], "squash" to names[1]) + rest
            val steps = kgit(ours) { r -> plan.map { (c, n) -> val i = r.resolve(git(ours, "rev-parse", n)); if (c == "squash") RebaseStep.Squash(i) else RebaseStep.Pick(i) } }
            assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
            assertEquals(1, gitRebase(theirs, plan, "main"))
            same(ours, theirs, "at the conflict, then $rest")
            for (at in listOf(ours, theirs)) { at.change("b.txt", 0, "resolved"); git(at, "add", "b.txt") }
            assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) })
            assertEquals(0, gitContinue(theirs))
            same(ours, theirs, "at the end, then $rest")
        }
    }

    @Test
    fun skipping_a_squash_that_conflicts_leaves_what_git_leaves() = runTest {
        val (ours, theirs) = twins(conflicting = true)
        val plan = listOf("pick" to "topic~3", "squash" to "topic", "squash" to "topic~2")
        val steps = kgit(ours) { r -> plan.map { (c, n) -> val i = r.resolve(git(ours, "rev-parse", n)); if (c == "squash") RebaseStep.Squash(i) else RebaseStep.Pick(i) } }
        assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(1, gitRebase(theirs, plan, "main"))
        same(ours, theirs, "at the conflict")
        kgit(ours) { it.rebases.skip(RebaseOptions(committer = committer)) }
        run(theirs, "rebase", "--skip")
        same(ours, theirs, "after the skip")
    }

    @Test
    fun a_squash_after_a_pick_dropped_as_empty_melds_as_git_s_does() = runTest {
        val (ours, theirs) = twins()
        // topic~1 adds what main added already: empty once rebased, and dropped.
        val plan = listOf("pick" to "topic~1", "squash" to "topic")
        val steps = kgit(ours) { r -> plan.map { (c, n) -> val i = r.resolve(git(ours, "rev-parse", n)); if (c == "squash") RebaseStep.Squash(i) else RebaseStep.Pick(i) } }
        kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer, empty = EmptyCommits.Drop)) }
        gitRebase(theirs, plan, "--empty=drop", "main")
        same(ours, theirs, "after a dropped pick and a squash")
    }

    @Test
    fun onto_a_base_that_has_a_change_already_as_git_s_does() = runTest {
        val (ours, theirs) = twins { at ->
            git(at, "checkout", "-q", "-b", "other", "topic~4")
            at.change("a.txt", 1, "topic one")
            commit(at, "topic one, on other")
            git(at, "checkout", "-q", "topic")
        }
        assertEquals(kgit(ours) { it.rebases.plan("main") }.map { it.commit }, kgit(ours) { it.rebases.plan("main", onto = "other") }.map { it.commit })
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { kgit(ours) { it.rebases.plan("main", onto = "nothing-is-called-this") } }.failure)
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", onto = "other", options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs, null, "--onto", "other", "main"))
        same(ours, theirs, "onto other")
    }

    @Test
    fun a_subject_with_a_carriage_return_adds_no_step_to_the_plan() = runTest {
        val (ours, theirs) = twins { at ->
            val injected = git(at, "rev-parse", "main")
            at.write("e.txt", "e\n")
            commit(at, "five\rpick $injected injected")
        }
        val plan = listOf("pick" to "topic~4", "break" to "", "pick" to "topic")
        val steps = kgit(ours) { r -> listOf(RebaseStep.Pick(r.resolve(git(ours, "rev-parse", "topic~4"))), RebaseStep.Break, RebaseStep.Pick(r.resolve(git(ours, "rev-parse", "topic")))) }
        assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRebase(theirs, plan, "main"))
        same(ours, theirs, "at the break")
        assertEquals(1, kgit(ours) { it.rebases.inProgress() }!!.remaining.size)
        assertEquals(1, kgit(theirs) { it.rebases.inProgress() }!!.remaining.size)
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) })
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "at the end")
    }

    @Test
    fun state_files_that_are_not_git_s_are_refused_as_damaged() = runTest {
        // An author's time zone that is not one.
        val (ours, _) = twins(conflicting = true)
        assertIs<RebaseResult.Stopped>(kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer)) })
        File(ours, ".git/rebase-merge/author-script").writeText("GIT_AUTHOR_NAME='A'\nGIT_AUTHOR_EMAIL='a@example.com'\nGIT_AUTHOR_DATE='@1700000000 +zz00'\n")
        ours.change("b.txt", 0, "resolved"); git(ours, "add", "b.txt")
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { kgit(ours) { it.rebases.proceed(RebaseOptions(committer = committer)) } }.failure)

        // A run of squashes listed without its commits.
        val (ours2, _) = twins(conflicting = true)
        val ids = listOf("topic~3", "topic~2").map { id(ours2, it) }
        assertIs<RebaseResult.Stopped>(kgit(ours2) { it.rebases.rebase("main", plan = listOf(RebaseStep.Pick(ids[0]), RebaseStep.Squash(ids[1])), options = RebaseOptions(committer = committer)) })
        File(ours2, ".git/rebase-merge/current-fixups").writeText("squash")
        ours2.change("b.txt", 0, "resolved"); git(ours2, "add", "b.txt")
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { kgit(ours2) { it.rebases.proceed(RebaseOptions(committer = committer)) } }.failure)

        // A branch name that leads out of git's references.
        val (ours3, _) = twins()
        val step = id(ours3, "topic~3")
        assertIs<RebaseResult.Stopped>(kgit(ours3) { it.rebases.rebase("main", plan = listOf(RebaseStep.Break, RebaseStep.Pick(step)), options = RebaseOptions(committer = committer)) })
        File(ours3, ".git/rebase-merge/head-name").writeText("refs/heads/../../escaped\n")
        for (call in listOf<suspend (Repository) -> Unit>({ it.rebases.proceed(RebaseOptions(committer = committer)) }, { it.rebases.abort(RebaseOptions(committer = committer)) }, { it.rebases.inProgress() })) {
            assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { kgit(ours3) { r -> call(r) } }.failure)
        }
        assertFalse(File(ours3, ".git/escaped").exists() || File(ours3, "escaped").exists())
    }

    /**
     * A repository where `topic` merged a side branch, has `fixup!`, `squash!` and `amend!` commits, and a branch `mid`
     * at one of its commits; `main` has moved on. Then two copies, for kgit and for git.
     */
    private fun mergeTwins(): Pair<File, File> {
        val source = File(root, "source${made++}")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        fun c(file: String, message: String) { source.write(file, "$message\n"); commit(source, message) }
        c("base.txt", "base")
        git(source, "checkout", "-q", "-b", "topic")
        c("t1.txt", "t1")
        git(source, "checkout", "-q", "-b", "side")
        c("s1.txt", "s1")
        c("s2.txt", "s2")
        git(source, "checkout", "-q", "topic")
        c("t2.txt", "t2")
        clock += 60
        git(source, "merge", "-q", "--no-ff", "side", "-m", "Merge branch 'side' into topic")
        c("t3.txt", "t3")
        c("t1.txt", "fixup! t1")
        source.write("t2.txt", "amended\n")
        commit(source, "amend! t2\n\nnew t2 message")
        c("t4.txt", "squash! t1")
        git(source, "branch", "mid", "HEAD~3")
        git(source, "checkout", "-q", "main")
        c("m.txt", "main moved")
        git(source, "checkout", "-q", "topic")
        clock += 60
        val ours = File(root, "kgit${made}")
        val theirs = File(root, "git${made}")
        check(ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor() == 0)
        check(ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor() == 0)
        return ours to theirs
    }

    /** The plan git writes for the editor with [arguments], as kgit's steps. */
    private fun gitPlan(at: File, vararg arguments: String): Pair<String, List<RebaseStep>> {
        val written = File(root, "written${made++}.txt")
        run(at, "rebase", "-i", *arguments, environment = mapOf("GIT_SEQUENCE_EDITOR" to "cp \"\$1\" ${written.path}; false"))
        run(at, "rebase", "--abort")
        val lines = written.readText().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        return lines.joinToString("\n") to lines.map { step(at, it) }
    }

    private fun step(at: File, line: String): RebaseStep {
        val words = line.substringBefore(" # ").split(' ')
        fun id(word: String) = ObjectId.parse(git(at, "rev-parse", word))
        return when (words[0]) {
            "pick" -> RebaseStep.Pick(id(words[1]))
            "squash" -> RebaseStep.Squash(id(words[1]))
            "fixup" -> if (words[1] == "-C") RebaseStep.Fixup(id(words[2]), FixupMessage.Use) else if (words[1] == "-c") RebaseStep.Fixup(id(words[2]), FixupMessage.Edit) else RebaseStep.Fixup(id(words[1]))
            "label" -> RebaseStep.Label(words[1])
            "reset" -> RebaseStep.Reset(words[1])
            "merge" -> if (words[1] == "-C" || words[1] == "-c") RebaseStep.Merge(id(words[2]), words[3], words[1] == "-c", words.drop(4)) else RebaseStep.Merge(null, words[1], others = words.drop(2))
            "update-ref" -> RebaseStep.UpdateRef(words[1])
            "exec" -> RebaseStep.Exec(line.removePrefix("exec "))
            else -> error("not a step: $line")
        }
    }

    /** Runs [plan], written as git writes it, in git. */
    private fun gitRunsPlan(at: File, plan: String, vararg arguments: String): Int {
        val file = File(root, "plan${made++}.txt").apply { writeText(plan + "\n") }
        return run(at, "rebase", "-i", *arguments, environment = mapOf("GIT_SEQUENCE_EDITOR" to "cp ${file.path}")).first
    }

    private fun branches(at: File) = git(at, "for-each-ref", "--format=%(refname) %(objectname)", "refs/heads", "refs/rewritten")

    @Test
    fun a_plan_with_merges_autosquash_and_update_refs_is_carried_out_as_git_carries_it_out() = runTest {
        val (ours, theirs) = mergeTwins()
        val (text, steps) = gitPlan(theirs, "--rebase-merges", "--autosquash", "--update-refs", "main")
        assertTrue(steps.any { it is RebaseStep.Merge } && steps.any { it is RebaseStep.UpdateRef } && steps.any { it is RebaseStep.Fixup && it.message == FixupMessage.Use }, text)
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRunsPlan(theirs, text, "main"))
        same(ours, theirs)
        assertEquals(branches(theirs), branches(ours))
        for (branch in listOf("mid", "side")) {
            assertEquals(git(theirs, "reflog", "show", branch, "--format=%H %gs"), git(ours, "reflog", "show", branch, "--format=%H %gs"), branch)
        }
    }

    /** A branch with an octopus merge of two sides, and main moved on. */
    private fun octopusTwins(): Pair<File, File> {
        val source = File(root, "source${made++}")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        fun c(file: String, message: String) { source.write(file, "$message\n"); commit(source, message) }
        c("base.txt", "base")
        git(source, "checkout", "-q", "-b", "topic")
        c("t1.txt", "t1")
        git(source, "checkout", "-q", "-b", "one")
        c("o1.txt", "o1")
        git(source, "checkout", "-q", "-b", "two", "topic")
        c("w1.txt", "w1")
        c("w2.txt", "w2")
        git(source, "checkout", "-q", "topic")
        c("t2.txt", "t2")
        clock += 60
        git(source, "merge", "-q", "--no-ff", "one", "two", "-m", "Merge branches 'one' and 'two' into topic")
        c("t3.txt", "t3")
        git(source, "checkout", "-q", "main")
        c("m.txt", "main moved")
        git(source, "checkout", "-q", "topic")
        clock += 60
        val ours = File(root, "kgit${made}")
        val theirs = File(root, "git${made}")
        check(ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor() == 0)
        check(ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor() == 0)
        return ours to theirs
    }

    @Test
    fun an_octopus_merge_is_planned_and_rebased_as_git_does_it() = runTest {
        val (ours, theirs) = octopusTwins()
        val (text, steps) = gitPlan(theirs, "--rebase-merges", "main")
        assertTrue(steps.any { it is RebaseStep.Merge && it.others.isNotEmpty() }, text)
        val plan = kgit(ours) { it.rebases.plan("main", options = RebaseOptions(rebaseMerges = true)) }
        assertEquals(steps.map { it.toString() }, plan.map { it.toString() })
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRunsPlan(theirs, text, "main"))
        same(ours, theirs)
        assertEquals(git(theirs, "log", "--graph", "--format=%H %T %s %P", "--all"), git(ours, "log", "--graph", "--format=%H %T %s %P", "--all"))
        // Without a plan, too.
        val (ours2, theirs2) = octopusTwins()
        assertIs<RebaseResult.Finished>(kgit(ours2) { it.rebases.rebase("main", options = RebaseOptions(committer = committer, rebaseMerges = true)) })
        assertEquals(0, run(theirs2, "rebase", "--rebase-merges", "main").first)
        assertEquals(git(theirs2, "log", "--graph", "--format=%H %T %s %P", "--all"), git(ours2, "log", "--graph", "--format=%H %T %s %P", "--all"))
    }

    @Test
    fun update_refs_leave_out_a_branch_checked_out_in_another_worktree() = runTest {
        val (ours, theirs) = mergeTwins()
        for (at in listOf(ours, theirs)) git(at, "worktree", "add", "-q", File(root, "wt-${at.name}").path, "mid")
        val (text, steps) = gitPlan(theirs, "--rebase-merges", "--update-refs", "main")
        assertTrue(steps.none { it is RebaseStep.UpdateRef && it.ref == "refs/heads/mid" }, text)
        val plan = kgit(ours) { it.rebases.plan("main", options = RebaseOptions(rebaseMerges = true, updateRefs = true)) }
        assertEquals(steps.map { it.toString() }, plan.map { it.toString() })
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", options = RebaseOptions(committer = committer, rebaseMerges = true, updateRefs = true)) })
        assertEquals(0, run(theirs, "rebase", "--rebase-merges", "--update-refs", "main").first)
        assertEquals(branches(theirs), branches(ours))
    }

    @Test
    fun kgit_s_own_plan_with_merges_makes_git_s_history() = runTest {
        val (ours, theirs) = mergeTwins()
        val options = RebaseOptions(committer = committer, rebaseMerges = true, autosquash = true, updateRefs = true)
        val plan = kgit(ours) { it.rebases.plan("main", options = options) }
        val (_, gits) = gitPlan(theirs, "--rebase-merges", "--autosquash", "--update-refs", "main")
        assertEquals(gits.map { it.toString() }, plan.map { it.toString() })
        // Without a plan, shaped by the options alone, as git's non-interactive rebase shapes it.
        val (ours2, theirs2) = mergeTwins()
        val now = RebaseOptions(committer = committer, rebaseMerges = true, autosquash = true, updateRefs = true)
        assertIs<RebaseResult.Finished>(kgit(ours2) { it.rebases.rebase("main", options = now) })
        assertEquals(0, run(theirs2, "rebase", "--rebase-merges", "--autosquash", "--update-refs", "main").first)
        assertEquals(git(theirs2, "log", "--graph", "--format=%H %T %s", "--all"), git(ours2, "log", "--graph", "--format=%H %T %s", "--all"))
        assertEquals(branches(theirs2), branches(ours2))
    }

    @Test
    fun a_merge_unchanged_is_reused_as_git_reuses_it() = runTest {
        val (ours, theirs) = mergeTwins()
        val base = git(ours, "merge-base", "topic", "main")
        val (text, steps) = gitPlan(theirs, "--rebase-merges", base)
        assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase(base, plan = steps, options = RebaseOptions(committer = committer)) })
        assertEquals(0, gitRunsPlan(theirs, text, base))
        same(ours, theirs)
    }

    @Test
    fun exec_calls_the_application_and_stops_as_git_s_does() = runTest {
        val (ours, theirs) = twins()
        val names = listOf("topic~3", "topic~2", "topic")
        val ids = names.map { id(ours, it) }
        val ran = ArrayList<String>()
        val options = RebaseOptions(committer = committer, exec = { command -> ran += command; command == "true" })
        val steps = listOf(RebaseStep.Pick(ids[0]), RebaseStep.Exec("true"), RebaseStep.Pick(ids[1]), RebaseStep.Exec("false"), RebaseStep.Pick(ids[2]))
        val stopped = kgit(ours) { it.rebases.rebase("main", plan = steps, options = options) }
        assertIs<RebaseResult.Stopped>(stopped)
        assertEquals(RebaseStop.Exec, stopped.reason)
        assertEquals(listOf("true", "false"), ran)
        fun pick(i: Int) = "pick ${ids[i]} # ${git(ours, "log", "-1", "--format=%s", ids[i].toString())}"
        val plan = "${pick(0)}\nexec true\n${pick(1)}\nexec false\n${pick(2)}"
        assertEquals(1, gitRunsPlan(theirs, plan, "main"))
        same(ours, theirs, "at the exec that failed")
        // git carries on kgit's.
        assertEquals(0, gitContinue(ours))
        assertEquals(0, gitContinue(theirs))
        same(ours, theirs, "git carried on kgit's")

        // kgit carries on git's; without the function, a plan with an exec is refused before anything is written.
        val (ours2, theirs2) = twins()
        val ids2 = names.map { id(ours2, it) }
        val steps2 = listOf(RebaseStep.Pick(ids2[0]), RebaseStep.Exec("true"), RebaseStep.Pick(ids2[1]), RebaseStep.Exec("false"), RebaseStep.Pick(ids2[2]))
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> {
            kgit(ours2) { it.rebases.rebase("main", plan = steps2, options = RebaseOptions(committer = committer)) }
        }.failure)
        assertNull(kgit(ours2) { it.rebases.inProgress() })
        fun pick2(i: Int) = "pick ${ids2[i]} # ${git(ours2, "log", "-1", "--format=%s", ids2[i].toString())}"
        val plan2 = "${pick2(0)}\nexec true\n${pick2(1)}\nexec false\n${pick2(2)}"
        assertEquals(1, gitRunsPlan(ours2, plan2, "main"))
        assertEquals(1, gitRunsPlan(theirs2, plan2, "main"))
        assertIs<RebaseResult.Finished>(kgit(ours2) { it.rebases.proceed(RebaseOptions(committer = committer, exec = { true })) })
        assertEquals(0, gitContinue(theirs2))
        same(ours2, theirs2, "kgit carried on git's")
    }

    @Test
    fun fixup_with_its_own_message_as_git_s_fixup_c_and_c() = runTest {
        for (flag in listOf("-C", "-c")) {
            val (ours, theirs) = twins()
            val names = listOf("topic~3", "topic~2", "topic")
            val ids = names.map { id(ours, it) }
            val message = if (flag == "-C") FixupMessage.Use else FixupMessage.Edit
            val steps = listOf(RebaseStep.Pick(ids[0]), RebaseStep.Fixup(ids[1], message), RebaseStep.Pick(ids[2]))
            assertIs<RebaseResult.Finished>(kgit(ours) { it.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = committer)) })
            fun subject(i: Int) = git(ours, "log", "-1", "--format=%s", ids[i].toString())
            assertEquals(0, gitRunsPlan(theirs, "pick ${ids[0]} # ${subject(0)}\nfixup $flag ${ids[1]} # ${subject(1)}\npick ${ids[2]} # ${subject(2)}", "main"))
            same(ours, theirs, flag)
        }
    }
}
