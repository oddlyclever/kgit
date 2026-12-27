package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Cherry-picking and reverting, against git doing the same in a copy of the same repository, at the same time and by
 * the same person: the same commits, index, working tree, the files git keeps while one is stopped, its sequencer, and
 * reflogs; and each carrying on what the other began.
 */
class PickByGitTest {
    private val root = Files.createTempDirectory("kgit-pick").toRealPath().toFile()
    private var clock = 1_700_400_000L
    private var made = 0

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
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

    /** A repository made by [build], then two copies of it: one for kgit and one for git. */
    private fun twins(build: (File) -> Unit): Pair<File, File> {
        val n = made++
        val source = File(root, "source$n")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        git(source, "config", "user.name", "C. Committer")
        git(source, "config", "user.email", "committer@example.com")
        build(source)
        clock += 60
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor()
        ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor()
        return ours to theirs
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** Every file of the working tree, by path. */
    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }
        .filter { it.isFile }.associate { it.relativeTo(at).path to it.readText() }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.exists() }?.readText()

    /** That kgit's repository [ours] is as git left [theirs]. */
    private fun same(ours: File, theirs: File) {
        assertEquals(tree(theirs), tree(ours), "working tree")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index")
        val names = listOf("CHERRY_PICK_HEAD", "REVERT_HEAD", "MERGE_MSG", "MERGE_HEAD", "ORIG_HEAD", "sequencer/head", "sequencer/todo", "sequencer/opts", "sequencer/abort-safety")
        for (name in names) assertEquals(gitFile(theirs, name), gitFile(ours, name), name)
        assertEquals(File(theirs, ".git/sequencer").exists(), File(ours, ".git/sequencer").exists(), "sequencer")
        assertEquals(git(theirs, "log", "--format=%H %an %cn %s", "-5"), git(ours, "log", "--format=%H %an %cn %s", "-5"), "history")
        assertEquals(git(theirs, "cat-file", "-p", "HEAD"), git(ours, "cat-file", "-p", "HEAD"))
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"), "reflog")
        assertEquals(git(theirs, "status", "--porcelain=v1", "--untracked-files=all"), git(ours, "status", "--porcelain=v1", "--untracked-files=all"), "status")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    /** A history with a topic branch of three commits, the second of which conflicts with main. */
    private val history = { at: File ->
        at.write("f.txt", "a\nb\nc\nd\ne\n"); at.write("g.txt", "x\n"); commit(at, "base")
        git(at, "checkout", "-q", "-b", "topic")
        at.write("f.txt", "a\nB\nc\nd\ne\n"); commit(at, "change b")
        at.write("f.txt", "a\nB\nc\nD\ne\n"); commit(at, "change d\n\nWith a body.")
        at.write("g.txt", "y\n"); at.write("new/h.txt", "h\n"); commit(at, "change g")
        git(at, "checkout", "-q", "main")
        at.write("f.txt", "a\nb\nc\nd\nE\n"); commit(at, "main e")
        Unit
    }

    /** Both cherry-pick [names] in their copies: git with [arguments], kgit with [options]. Returns kgit's result. */
    private suspend fun pickBoth(ours: File, theirs: File, names: List<String>, options: PickOptions = PickOptions(), vararg arguments: String): PickResult {
        clock += 60
        val result = kgit(ours) { it.picks.cherryPick(ids(ours, names), withCommitter(options)) }
        run(theirs, "cherry-pick", *arguments, *names.toTypedArray())
        same(ours, theirs)
        return result
    }

    private suspend fun revertBoth(ours: File, theirs: File, names: List<String>, options: PickOptions = PickOptions(), vararg arguments: String): PickResult {
        clock += 60
        val result = kgit(ours) { it.picks.revert(ids(ours, names), withCommitter(options)) }
        run(theirs, "revert", "--no-edit", *arguments, *names.toTypedArray())
        same(ours, theirs)
        return result
    }

    private val author get() = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun withCommitter(o: PickOptions) =
        PickOptions(o.noCommit, o.recordOrigin, o.mainline, o.allowEmpty, o.empty, committer, author, o.conflictStyle, o.directoryRenames, o.resolver)

    /** [names] as ids, as git reads them, since kgit reads no notation after a name. */
    private fun ids(at: File, names: List<String>): List<String> = names.map { name ->
        if (".." in name) name.split("..").joinToString("..") { git(at, "rev-parse", it) } else git(at, "rev-parse", name)
    }

    @Test
    fun one_commit_or_several_as_git_picks_them() = runTest {
        val (ours, theirs) = twins(history)
        assertIs<PickResult.Applied>(pickBoth(ours, theirs, listOf("topic~2")))
        assertIs<PickResult.Applied>(pickBoth(ours, theirs, listOf("topic"), PickOptions(recordOrigin = true), "-x"))
        val (ours2, theirs2) = twins(history)
        // A range, oldest first, stopping at the commit that conflicts, with git's sequencer.
        val stopped = pickBoth(ours2, theirs2, listOf("main..topic"))
        assertIs<PickResult.Stopped>(stopped)
        assertEquals(1, stopped.applied.size)
        assertEquals(listOf("f.txt"), stopped.conflicts.map { it.path })
    }

    @Test
    fun a_conflict_stops_as_git_stops_and_each_carries_on_the_others() = runTest {
        for (style in listOf(ConflictStyle.Merge, ConflictStyle.Diff3, ConflictStyle.ZealousDiff3)) {
            val name = mapOf(ConflictStyle.Merge to "merge", ConflictStyle.Diff3 to "diff3", ConflictStyle.ZealousDiff3 to "zdiff3").getValue(style)
            val (ours, theirs) = twins(history)
            git(ours, "config", "merge.conflictStyle", name)
            git(theirs, "config", "merge.conflictStyle", name)
            assertIs<PickResult.Stopped>(pickBoth(ours, theirs, listOf("main..topic"), PickOptions(recordOrigin = true), "-x"))
            for (at in listOf(ours, theirs)) {
                at.write("f.txt", "a\nB\nc\nD\nE\n")
                git(at, "add", "f.txt")
            }
            clock += 60
            val done = kgit(ours) { it.picks.proceed(PickOptions(committer = committer)) }
            git(theirs, "cherry-pick", "--continue")
            assertIs<PickResult.Applied>(done)
            same(ours, theirs)
        }
        // git carries on what kgit began, and kgit what git began.
        val (ours, theirs) = twins(history)
        assertIs<PickResult.Stopped>(pickBoth(ours, theirs, listOf("main..topic")))
        val (ours2, theirs2) = twins(history)
        clock += 60
        run(ours2, "cherry-pick", "main..topic")
        run(theirs2, "cherry-pick", "main..topic")
        for (at in listOf(ours, theirs, ours2, theirs2)) {
            at.write("f.txt", "a\nB\nc\nD\nE\n")
            git(at, "add", "f.txt")
        }
        clock += 60
        git(ours, "cherry-pick", "--continue")
        git(theirs, "cherry-pick", "--continue")
        same(ours, theirs)
        kgit(ours2) { it.picks.proceed(PickOptions(committer = committer)) }
        git(theirs2, "cherry-pick", "--continue")
        same(ours2, theirs2)
    }

    @Test
    fun skip_abort_and_a_commit_made_by_hand_as_git() = runTest {
        val (ours, theirs) = twins(history)
        assertIs<PickResult.Stopped>(pickBoth(ours, theirs, listOf("main..topic")))
        clock += 60
        val skipped = kgit(ours) { it.picks.skip(PickOptions(committer = committer)) }
        git(theirs, "cherry-pick", "--skip")
        assertIs<PickResult.Applied>(skipped)
        same(ours, theirs)

        val (ours2, theirs2) = twins(history)
        assertIs<PickResult.Stopped>(pickBoth(ours2, theirs2, listOf("main..topic")))
        clock += 60
        kgit(ours2) { it.picks.abort() }
        git(theirs2, "cherry-pick", "--abort")
        same(ours2, theirs2)
        assertNull(kgit(ours2) { it.picks.inProgress() })

        // One commit stopped: abort puts back only what it changed.
        val (ours3, theirs3) = twins(history)
        assertIs<PickResult.Stopped>(pickBoth(ours3, theirs3, listOf("topic~1")))
        clock += 60
        kgit(ours3) { it.picks.abort() }
        git(theirs3, "cherry-pick", "--abort")
        same(ours3, theirs3)

        // The stopped commit made as git commit makes it, the picked commit's author kept, then carried on.
        val (ours4, theirs4) = twins(history)
        assertIs<PickResult.Stopped>(pickBoth(ours4, theirs4, listOf("main..topic")))
        for (at in listOf(ours4, theirs4)) {
            at.write("f.txt", "a\nB\nc\nD\nE\n")
            git(at, "add", "f.txt")
        }
        clock += 60
        kgit(ours4) { r -> r.commits.create(r.picks.inProgress()!!.message!!.substringBefore("\n# Conflicts:").trimEnd() + "\n", committer = committer) }
        git(theirs4, "commit", "--no-edit", "-q", "--cleanup=strip")
        same(ours4, theirs4)
        clock += 60
        kgit(ours4) { it.picks.proceed(PickOptions(committer = committer)) }
        git(theirs4, "cherry-pick", "--continue")
        same(ours4, theirs4)
    }

    @Test
    fun reverts_as_git_writes_them() = runTest {
        val build = { at: File ->
            at.write("f.txt", "a\nb\nc\nd\ne\n"); at.write("g.txt", "x\n"); commit(at, "base")
            at.write("f.txt", "a\nB\nc\nd\ne\n"); commit(at, "change b")
            at.write("g.txt", "y\n"); commit(at, "change g")
            at.write("f.txt", "a\nBB\nc\nd\ne\n"); commit(at, "change b again")
            Unit
        }
        val (ours, theirs) = twins(build)
        assertIs<PickResult.Applied>(revertBoth(ours, theirs, listOf("HEAD~1")))
        assertIs<PickResult.Applied>(revertBoth(ours, theirs, listOf("HEAD")))
        assertEquals("Reapply \"change g\"", git(ours, "log", "-1", "--format=%s"))
        assertIs<PickResult.Applied>(revertBoth(ours, theirs, listOf("HEAD")))
        // Several, and one that conflicts.
        val (ours2, theirs2) = twins(build)
        git(ours2, "config", "merge.conflictStyle", "diff3")
        git(theirs2, "config", "merge.conflictStyle", "diff3")
        val stopped = revertBoth(ours2, theirs2, listOf("HEAD~1", "HEAD~2"))
        assertIs<PickResult.Stopped>(stopped)
        assertTrue(stopped.reverting)
        for (at in listOf(ours2, theirs2)) {
            at.write("f.txt", "a\nb\nc\nd\ne\n")
            git(at, "add", "f.txt")
        }
        clock += 60
        kgit(ours2) { it.picks.proceed(PickOptions(committer = committer, author = author)) }
        git(theirs2, "revert", "--continue")
        same(ours2, theirs2)
    }

    @Test
    fun merges_need_a_mainline_and_are_picked_and_reverted_by_it() = runTest {
        val build = { at: File ->
            at.write("f.txt", "a\nb\nc\nd\ne\n"); at.write("g.txt", "x\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "side")
            at.write("g.txt", "y\n"); commit(at, "side g")
            git(at, "checkout", "-q", "-b", "topic", "main")
            at.write("f.txt", "a\nB\nc\nd\ne\n"); commit(at, "topic b")
            clock += 60
            git(at, "merge", "-q", "--no-ff", "--no-edit", "side")
            git(at, "checkout", "-q", "main")
            at.write("f.txt", "a\nb\nc\nd\nE\n"); commit(at, "main e")
            Unit
        }
        val (ours, theirs) = twins(build)
        assertFailsWith<GitException> { kgit(ours) { it.picks.cherryPick(listOf("topic"), withCommitter(PickOptions())) } }
        assertIs<PickResult.Applied>(pickBoth(ours, theirs, listOf("topic"), PickOptions(mainline = 1), "-m", "1"))
        val (ours2, theirs2) = twins(build)
        git(ours2, "checkout", "-q", "topic")
        git(theirs2, "checkout", "-q", "topic")
        assertIs<PickResult.Applied>(revertBoth(ours2, theirs2, listOf("HEAD"), PickOptions(mainline = 1), "-m", "1"))
    }

    @Test
    fun empty_commits_and_staging_only_as_git_options_say() = runTest {
        // Picking a change main has already: stop, drop or keep.
        val build = { at: File ->
            history(at)
            git(at, "cherry-pick", "topic~2")
            Unit
        }
        val (ours, theirs) = twins(build)
        val stopped = pickBoth(ours, theirs, listOf("topic~2"))
        assertIs<PickResult.Stopped>(stopped)
        assertTrue(stopped.empty)
        // Carrying on is refused, as git refuses it, until it is skipped.
        val refusal = assertFailsWith<GitException> { kgit(ours) { it.picks.proceed(PickOptions(committer = committer)) } }
        assertEquals(GitFailure.Refused, refusal.failure)
        assertTrue(run(theirs, "cherry-pick", "--continue").first != 0)
        same(ours, theirs)
        clock += 60
        kgit(ours) { it.picks.skip(PickOptions(committer = committer)) }
        git(theirs, "cherry-pick", "--skip")
        same(ours, theirs)
        for ((mode, argument) in listOf(EmptyCommits.Drop to "--empty=drop", EmptyCommits.Keep to "--empty=keep")) {
            val (o, t) = twins(build)
            assertIs<PickResult.Applied>(pickBoth(o, t, listOf("topic~2", "topic"), PickOptions(empty = mode), argument))
        }
        // A commit empty itself needs allowEmpty.
        val emptyOne = { at: File ->
            history(at)
            git(at, "checkout", "-q", "topic")
            commit(at, "nothing")
            git(at, "checkout", "-q", "main")
            Unit
        }
        val (o2, t2) = twins(emptyOne)
        assertIs<PickResult.Applied>(pickBoth(o2, t2, listOf("topic"), PickOptions(allowEmpty = true), "--allow-empty"))
        // Staging only, several at once.
        val (o3, t3) = twins(history)
        assertIs<PickResult.Staged>(pickBoth(o3, t3, listOf("topic~2", "topic"), PickOptions(noCommit = true), "-n"))
    }

    @Test
    fun work_not_committed_is_never_lost() = runTest {
        val (ours, theirs) = twins(history)
        // A change not staged to a file it would change.
        ours.write("f.txt", "a\nb\nc\nd\nE\nmine\n")
        val before = tree(ours)
        val error = assertFailsWith<GitException> { kgit(ours) { it.picks.cherryPick(ids(ours, listOf("topic~2")), withCommitter(PickOptions())) } }
        assertEquals(GitFailure.Conflict, error.failure)
        assertEquals(before, tree(ours))
        git(ours, "checkout", "-q", "--", "f.txt")
        // Anything staged.
        ours.write("h.txt", "staged\n")
        git(ours, "add", "h.txt")
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.picks.cherryPick(ids(ours, listOf("topic~2")), withCommitter(PickOptions())) } }.failure)
        git(ours, "rm", "-q", "--cached", "h.txt")
        File(ours, "h.txt").delete()
        // A change not staged elsewhere is carried through, as git carries it.
        for (at in listOf(ours, theirs)) at.write("g.txt", "mine\n")
        assertIs<PickResult.Applied>(pickBoth(ours, theirs, listOf("topic~2")))
        // A cherry-pick in progress refuses another, and a merge.
        for (at in listOf(ours, theirs)) git(at, "checkout", "-q", "--", "g.txt")
        assertIs<PickResult.Stopped>(pickBoth(ours, theirs, listOf("topic~1")))
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.picks.cherryPick(listOf("topic"), withCommitter(PickOptions())) } }.failure)
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }.failure)
        assertTrue(kgit(ours) { it.picks.inProgress() }!!.stoppedAt != null)
    }

    @Test
    fun a_resolver_proposes_for_a_stopped_pick() = runTest {
        val build = { at: File ->
            at.write("f.txt", "a\nb\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("f.txt", "a\ntopic\nb\n"); commit(at, "topic adds")
            git(at, "checkout", "-q", "main")
            at.write("f.txt", "a\nmain\nb\n"); commit(at, "main adds")
            Unit
        }
        val (ours, theirs) = twins(build)
        clock += 60
        val stopped = kgit(ours) { it.picks.cherryPick(listOf("topic"), withCommitter(PickOptions(resolver = RulesResolver))) }
        assertIs<PickResult.Stopped>(stopped)
        assertEquals(listOf(listOf("main", "topic"), listOf("topic", "main")), stopped.proposals.map { (it.proposal as Proposal.OneHunk).lines })
        // The same from the merges' resolve, on git's own stopped cherry-pick.
        run(theirs, "cherry-pick", "topic")
        val again = kgit(theirs) { it.merges.resolve(RulesResolver) }
        assertEquals(stopped.proposals.map { it.proposal.toString() }, again.proposals().map { it.proposal.toString() })
        kgit(ours) { r ->
            r.merges.accept(stopped.proposals.take(1))
            r.picks.proceed(PickOptions(committer = committer))
        }
        assertEquals("a\nmain\ntopic\nb\n", File(ours, "f.txt").readText())
        assertEquals("A. Author", git(ours, "log", "-1", "--format=%an"))
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    private fun List<CheckedProposal>.proposals() = this
}
