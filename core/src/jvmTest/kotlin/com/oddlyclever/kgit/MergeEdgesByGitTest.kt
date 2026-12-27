package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * The edges of merging and cherry-picking, against git doing the same in a copy of the same repository: where a file
 * set aside beside a directory or a link is written, what an inner merge of several ancestors keeps, an abort git would
 * refuse, and the checks a resolver's whole-file proposals go through.
 */
class MergeEdgesByGitTest {
    private val root = Files.createTempDirectory("kgit-edges").toRealPath().toFile()
    private var clock = 1_700_700_000L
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
            environment()["GIT_AUTHOR_NAME"] = "C. Committer"
            environment()["GIT_AUTHOR_EMAIL"] = "committer@example.com"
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

    private fun File.link(path: String, target: String) {
        val file = File(this, path)
        file.parentFile.mkdirs()
        file.delete()
        Files.createSymbolicLink(file.toPath(), File(target).toPath())
    }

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
        build(source)
        clock += 60
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        check(ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor() == 0)
        check(ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor() == 0)
        return ours to theirs
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** Every file of the working tree, by path: its contents, or a link's target. */
    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }
        .filter { Files.isSymbolicLink(it.toPath()) || it.isFile }
        .associate { f -> f.relativeTo(at).path to if (Files.isSymbolicLink(f.toPath())) "-> " + Files.readSymbolicLink(f.toPath()) else f.readText() }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.isFile }?.readText()

    /** That kgit left [ours] as git left [theirs]. */
    private fun same(ours: File, theirs: File, what: String) {
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index $what")
        assertEquals(tree(theirs), tree(ours), "working tree $what")
        for (name in listOf("MERGE_HEAD", "MERGE_MSG", "CHERRY_PICK_HEAD", "ORIG_HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), "$name $what")
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"), "status $what")
    }

    /** main has a link at `x` and a directory at `d`; a branch called [branch] has plain files at both. */
    private fun setAside(at: File, branch: String) {
        at.write("a.txt", "a\n")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", branch)
        at.write("x", "plain\n")
        at.write("d", "file\n")
        commit(at, "plain files")
        git(at, "checkout", "-q", "main")
        at.link("x", "target")
        at.write("d/bar", "bar\n")
        commit(at, "a link and a directory")
    }

    @Test
    fun a_file_set_aside_is_named_as_git_names_it_and_stays_in_the_working_tree() = runTest {
        // A branch name with a slash: git writes it with `_`, as one name, not a directory.
        val (ours, theirs) = twins { setAside(it, "feature/foo") }
        val merged = kgit(ours) { it.merges.merge("feature/foo", MergeOptions(committer = committer)) }
        assertIs<MergeResult.Conflicted>(merged)
        run(theirs, "merge", "feature/foo")
        same(ours, theirs, "merging feature/foo")
        assertTrue(File(ours, "x~feature_foo").isFile && File(ours, "d~feature_foo").isFile)

        // A commit whose subject climbs out of the working tree, cherry-picked: its label is one name too.
        val (ours2, theirs2) = twins { at ->
            setAside(at, "side")
            git(at, "checkout", "-q", "side")
            git(at, "commit", "-q", "--amend", "-m", "x/../../../escaped y")
            git(at, "checkout", "-q", "main")
        }
        val picked = kgit(ours2) { it.picks.cherryPick("side", options = PickOptions(committer = committer)) }
        assertIs<PickResult.Stopped>(picked)
        run(theirs2, "cherry-pick", "side")
        same(ours2, theirs2, "cherry-picking a commit with a climbing subject")
        assertFalse(File(root, "escaped y").exists() || File(root.parentFile, "escaped y").exists())
        assertTrue(tree(ours2).keys.all { !it.contains("..") || it.contains("_.._") })
    }

    @Test
    fun a_file_where_the_other_side_has_a_directory_is_set_aside_as_git_sets_it_aside() = runTest {
        val build = { at: File ->
            at.write("a.txt", "a\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("foo/bar", "bar\n")
            commit(at, "a directory")
            git(at, "checkout", "-q", "main")
            at.write("foo", "file\n")
            commit(at, "a file")
            Unit
        }
        // Ours has the file.
        val (ours, theirs) = twins(build)
        assertIs<MergeResult.Conflicted>(kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        run(theirs, "merge", "topic")
        same(ours, theirs, "with our file")
        // Theirs has the file.
        val (ours2, theirs2) = twins { at -> build(at); git(at, "checkout", "-q", "topic") }
        assertIs<MergeResult.Conflicted>(kgit(ours2) { it.merges.merge("main", MergeOptions(committer = committer)) })
        run(theirs2, "merge", "main")
        same(ours2, theirs2, "with their file")
        // The name it would take is taken already: git adds `_0`.
        val (ours3, theirs3) = twins { at ->
            setAside(at, "feature/foo")
            at.write("d~feature_foo", "taken\n")
            commit(at, "the name taken")
        }
        assertIs<MergeResult.Conflicted>(kgit(ours3) { it.merges.merge("feature/foo", MergeOptions(committer = committer)) })
        run(theirs3, "merge", "feature/foo")
        same(ours3, theirs3, "with the name taken")
        // git finishes the merge kgit stopped.
        git(ours, "add", "-A")
        clock += 60
        git(ours, "commit", "-q", "--no-edit")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    /** Two merge bases that changed a path differently, each merged into the other's line, so a merge of the two finds both. */
    private fun crissCross(at: File, base: (File) -> Unit, one: (File) -> Unit, two: (File) -> Unit, oursFinal: (File) -> Unit, theirsFinal: (File) -> Unit) {
        at.write("a.txt", "a\n")
        base(at)
        commit(at, "A")
        git(at, "checkout", "-q", "-b", "b1")
        one(at); commit(at, "B1")
        git(at, "checkout", "-q", "-b", "b2", "main")
        two(at); commit(at, "B2")
        fun mergeCommit(first: String, second: String, final: (File) -> Unit, branch: String, message: String) {
            git(at, "checkout", "-q", "-f", first)
            final(at)
            git(at, "add", "-A")
            clock += 60
            val tree = git(at, "write-tree")
            val made = git(at, "commit-tree", tree, "-p", first, "-p", second, "-m", message)
            git(at, "update-ref", "refs/heads/$branch", made)
        }
        mergeCommit("b1", "b2", oursFinal, "main", "M1")
        mergeCommit("b2", "b1", theirsFinal, "topic", "M2")
        git(at, "checkout", "-q", "-f", "main")
    }

    @Test
    fun an_inner_merge_keeps_links_and_modes_as_git_keeps_them() = runTest {
        // Links changed differently in each base: git's inner merge keeps their common ancestor's.
        val (ours, theirs) = twins { at ->
            crissCross(at, { it.link("x", "0") }, { it.link("x", "1") }, { it.link("x", "2") }, { it.link("x", "1") }, { it.link("x", "2") })
        }
        assertEquals(2, git(ours, "merge-base", "--all", "main", "topic").lines().size)
        assertIs<MergeResult.Conflicted>(kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        run(theirs, "merge", "topic")
        same(ours, theirs, "with links")

        // The same file added in each base with different modes: git's inner merge keeps the first base's.
        val (ours2, theirs2) = twins { at ->
            crissCross(at, {}, { it.write("f", "x\n") }, { it.write("f", "x\n"); File(it, "f").setExecutable(true) },
                { it.write("f", "y\n"); File(it, "f").setExecutable(false) }, { it.write("f", "z\n"); File(it, "f").setExecutable(true) })
        }
        assertIs<MergeResult.Conflicted>(kgit(ours2) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        run(theirs2, "merge", "topic")
        same(ours2, theirs2, "with modes")
    }

    @Test
    fun the_same_contents_with_a_mode_one_side_changed_merge_cleanly() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("f", "w\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("f", "x\n")
            commit(at, "their contents")
            git(at, "checkout", "-q", "main")
            at.write("f", "x\n")
            File(at, "f").setExecutable(true)
            commit(at, "our contents and mode")
        }
        assertIs<MergeResult.Merged>(kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        git(theirs, "merge", "-q", "--no-edit", "topic")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
    }

    @Test
    fun orig_head_is_written_before_a_refusal_as_git_writes_it() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("f.txt", "a\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("f.txt", "topic\n")
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("g.txt", "main\n")
            commit(at, "main")
        }
        for (at in listOf(ours, theirs)) File(at, ".git/ORIG_HEAD").writeText("0".repeat(40) + "\n")
        assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(fastForward = FastForward.Only, committer = committer)) } }
        run(theirs, "merge", "--ff-only", "topic")
        assertEquals(gitFile(theirs, "ORIG_HEAD"), gitFile(ours, "ORIG_HEAD"))
    }

    /** main and topic changed `f.txt` differently, and topic's first commit changed `g.txt`. */
    private fun twoToPick(at: File) {
        at.write("f.txt", "a\n")
        at.write("g.txt", "g\n")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "topic")
        at.write("g.txt", "g topic\n")
        commit(at, "t1")
        at.write("f.txt", "topic\n")
        commit(at, "t2")
        git(at, "checkout", "-q", "main")
        at.write("f.txt", "main\n")
        commit(at, "main")
    }

    @Test
    fun an_abort_git_would_refuse_is_refused_with_everything_as_it_was() = runTest {
        val (ours, theirs) = twins(::twoToPick)
        assertIs<PickResult.Stopped>(kgit(ours) { it.picks.cherryPick(git(ours, "rev-parse", "topic~1"), "topic", options = PickOptions(committer = committer)) })
        run(theirs, "cherry-pick", "topic~1", "topic")
        same(ours, theirs, "at the conflict")
        // A change, not staged, to a file the first pick changed: going back would lose it.
        for (at in listOf(ours, theirs)) File(at, "g.txt").appendText("local\n")
        val sequencer = { at: File -> File(at, ".git/sequencer").listFiles()!!.associate { it.name to it.readText() } }
        val before = sequencer(ours)
        val refused = assertFailsWith<GitException> { kgit(ours) { it.picks.abort() } }
        assertEquals(GitFailure.Conflict, refused.failure)
        assertEquals(128, run(theirs, "cherry-pick", "--abort").first)
        same(ours, theirs, "after the refused abort")
        assertEquals(before, sequencer(ours))
        assertNotNull(kgit(ours) { it.picks.inProgress() })
    }

    @Test
    fun a_no_commit_pick_that_conflicts_leaves_nothing_to_carry_on_as_git_leaves_it() = runTest {
        val (ours, theirs) = twins(::twoToPick)
        assertIs<PickResult.Stopped>(kgit(ours) { it.picks.cherryPick("topic", options = PickOptions(noCommit = true, committer = committer)) })
        run(theirs, "cherry-pick", "-n", "topic")
        same(ours, theirs, "after a no-commit pick")
        assertNull(kgit(ours) { it.picks.inProgress() })
        for (call in listOf<suspend (Repository) -> Unit>({ it.picks.abort() }, { it.picks.skip() }, { it.picks.proceed() })) {
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { kgit(ours) { r -> call(r) } }.failure)
        }
        for (what in listOf("--abort", "--skip", "--continue")) assertEquals(128, run(theirs, "cherry-pick", what).first)
    }

    @Test
    fun an_empty_result_is_judged_against_the_mainline_parent() = runTest {
        // A merge whose tree is its first parent's, picked by its second: not empty in itself.
        val (ours, theirs) = twins { at ->
            at.write("f.txt", "a\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "side")
            at.write("f.txt", "side\n")
            commit(at, "side")
            git(at, "checkout", "-q", "-b", "merged", "main")
            git(at, "merge", "-q", "-s", "ours", "--no-edit", "side")
            git(at, "checkout", "-q", "-b", "other", "side")
            at.write("f.txt", "other\n")
            commit(at, "other")
        }
        val options = PickOptions(mainline = 2, allowEmpty = true, committer = committer)
        // Twice, so that git's sequencer keeps the options, as it does for more than one commit.
        assertIs<PickResult.Stopped>(kgit(ours) { it.picks.cherryPick("merged", "merged", options = options) })
        run(theirs, "cherry-pick", "-m", "2", "--allow-empty", "merged", "merged")
        // Resolved to what the branch has: nothing to commit, and not empty to begin with, so git will not commit it.
        for (at in listOf(ours, theirs)) git(at, "checkout", "HEAD", "--", "f.txt")
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { kgit(ours) { it.picks.proceed(PickOptions(committer = committer)) } }.failure)
        run(theirs, "cherry-pick", "--continue")
        same(ours, theirs, "after continuing")
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        assertNotNull(kgit(ours) { it.picks.inProgress() })
    }

    @Test
    fun a_subject_with_a_carriage_return_adds_no_step() = runTest {
        val (ours, theirs) = twins { at ->
            twoToPick(at)
            val injected = git(at, "rev-parse", "main")
            git(at, "checkout", "-q", "topic")
            // The conflicting commit's subject carries a carriage return and what reads as another step.
            git(at, "commit", "-q", "--amend", "-m", "t2\rpick $injected injected")
            git(at, "checkout", "-q", "-b", "after")
            at.write("h.txt", "h\n")
            // A first paragraph of two lines: git's list shows the first.
            commit(at, "t3 first\nt3 second\n\nbody")
            git(at, "checkout", "-q", "main")
        }
        assertIs<PickResult.Stopped>(kgit(ours) { it.picks.cherryPick("topic", "after", options = PickOptions(committer = committer)) })
        run(theirs, "cherry-pick", "topic", "after")
        assertEquals(File(theirs, ".git/sequencer/todo").readText(), File(ours, ".git/sequencer/todo").readText())
        val left = kgit(ours) { it.picks.inProgress() }!!.remaining
        assertEquals(listOf(ObjectId.parse(git(ours, "rev-parse", "after"))), left)
        for (at in listOf(ours, theirs)) { at.write("f.txt", "resolved\n"); git(at, "add", "f.txt") }
        assertIs<PickResult.Applied>(kgit(ours) { it.picks.proceed(PickOptions(committer = committer)) })
        assertEquals(0, run(theirs, "cherry-pick", "--continue").first)
        assertEquals(git(theirs, "log", "--format=%H %s", "-4"), git(ours, "log", "--format=%H %s", "-4"))
    }

    @Test
    fun whole_file_removals_and_modes_a_resolver_proposes_are_checked() = runTest {
        val (ours, _) = twins { at ->
            at.write("text.txt", "kept\nbase\n")
            at.write("gone.txt", "g\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("text.txt", "kept\ntopic\n")
            at.write("gone.txt", "g changed\n")
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("text.txt", "kept\nmain\n")
            File(at, "gone.txt").delete()
            commit(at, "main")
        }
        assertIs<MergeResult.Conflicted>(kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        val checked = kgit(ours) { r ->
            r.merges.resolve({
                listOf(
                    Proposal.WholeFile("text.txt", null),
                    Proposal.WholeFile("text.txt", null, rewrites = true),
                    Proposal.WholeFile("gone.txt", null),
                )
            })
        }
        // Removing a file both sides kept needs saying so; removing one a side removed does not.
        assertEquals(listOf(ProposalCheck.KeptLinesDropped, null, null), checked.map { it.rejected })
        // A whole file is a file, an executable or a link, never a directory or a submodule.
        for (mode in listOf(FileMode.Directory, FileMode.Submodule)) {
            assertFailsWith<IllegalArgumentException> { Proposal.WholeFile("text.txt", "x\n".encodeToByteArray(), mode = mode) }
        }
        kgit(ours) { it.merges.accept(checked.drop(1)) }
        assertTrue(!File(ours, "text.txt").exists() && !File(ours, "gone.txt").exists())
        assertEquals("", git(ours, "ls-files", "-u"))
    }
}
