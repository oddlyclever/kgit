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
 * Merging, against git merging the same branches in a copy of the same repository, at the same time and by the same
 * person: the same outcome, index, working tree, merge files, commits and reflogs.
 */
class MergeByGitTest {
    private val root = Files.createTempDirectory("kgit-merge").toRealPath().toFile()
    private var clock = 1_700_200_000L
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

    /** Every file of the working tree, by path: its contents, or a link's target. */
    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }
        .filter { Files.isSymbolicLink(it.toPath()) || it.isFile }
        .associate { f ->
            val path = f.relativeTo(at).path
            path to if (Files.isSymbolicLink(f.toPath())) "-> " + Files.readSymbolicLink(f.toPath()) else (if (f.canExecute()) "x " else "") + f.readText()
        }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.exists() }?.readText()

    /** That kgit's repository [ours] is as git left [theirs]. */
    private fun same(ours: File, theirs: File) {
        assertEquals(tree(theirs), tree(ours), "working tree")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index")
        for (name in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "ORIG_HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), name)
        assertEquals(git(theirs, "cat-file", "-p", "HEAD"), git(ours, "cat-file", "-p", "HEAD"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"), "HEAD")
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"), "reflog")
        assertEquals(git(theirs, "status", "--porcelain=v1", "--untracked-files=all"), git(ours, "status", "--porcelain=v1", "--untracked-files=all"), "status")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    /** Both merge [source] in their copies: git with [arguments], kgit with [options]. Returns kgit's result. */
    private suspend fun both(ours: File, theirs: File, source: String, options: MergeOptions = MergeOptions(), vararg arguments: String): MergeResult {
        clock += 60
        val result = kgit(ours) { it.merges.merge(source, MergeOptions(options.fastForward, options.commit, options.message, committer, null, options.conflictStyle, options.allowUnrelatedHistories)) }
        run(theirs, "merge", *arguments, source)
        same(ours, theirs)
        return result
    }

    @Test
    fun a_branch_behind_moves_forward_or_is_up_to_date() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("a.txt", "a\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("a.txt", "a, topic\n"); at.write("new/b.txt", "b\n"); commit(at, "topic")
            git(at, "checkout", "-q", "main")
        }
        val forward = both(ours, theirs, "topic")
        assertIs<MergeResult.FastForwarded>(forward)
        assertIs<MergeResult.UpToDate>(both(ours, theirs, "topic"))
        assertIs<MergeResult.UpToDate>(both(ours, theirs, git(ours, "rev-parse", "topic~1")))
    }

    @Test
    fun a_forward_move_can_be_refused_or_made_a_merge_commit() = runTest {
        val build = { at: File ->
            at.write("a.txt", "a\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("b.txt", "b\n"); commit(at, "topic")
            git(at, "checkout", "-q", "main")
            Unit
        }
        val (ours, theirs) = twins(build)
        assertIs<MergeResult.Merged>(both(ours, theirs, "topic", MergeOptions(fastForward = FastForward.Never), "--no-ff", "--no-edit"))
        assertEquals(2, git(ours, "cat-file", "-p", "HEAD").lines().count { it.startsWith("parent ") })

        val (ours2, theirs2) = twins { at ->
            build(at)
            at.write("c.txt", "c\n"); commit(at, "main moves on")
        }
        assertFailsWith<GitException> { kgit(ours2) { it.merges.merge("topic", MergeOptions(fastForward = FastForward.Only, committer = committer)) } }.also {
            assertEquals(GitFailure.Refused, it.failure)
        }
        assertEquals(git(theirs2, "rev-parse", "HEAD"), git(ours2, "rev-parse", "HEAD"))
        assertNull(gitFile(ours2, "MERGE_HEAD"))
    }

    @Test
    fun diverged_branches_merge_as_git_merges_them() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("lines.txt", (1..30).joinToString("") { "line $it\n" })
            at.write("gone.txt", "removed by topic\n")
            at.write("old/name.txt", (1..20).joinToString("") { "a rather longer line number $it\n" })
            at.write("run.sh", "echo\n")
            at.write("same.txt", "both change this the same way\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("lines.txt", (1..30).joinToString("") { if (it == 25) "line 25, topic\n" else "line $it\n" })
            File(at, "gone.txt").delete()
            at.write("added-by-topic.txt", "new\n")
            at.write("old/name.txt", (1..20).joinToString("") { if (it == 3) "changed by topic\n" else "a rather longer line number $it\n" })
            at.write("same.txt", "the same change\n")
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("lines.txt", (1..30).joinToString("") { if (it == 4) "line 4, main\n" else "line $it\n" })
            File(at, "new").mkdirs()
            git(at, "mv", "old/name.txt", "new/name.txt")
            File(at, "run.sh").setExecutable(true)
            at.write("same.txt", "the same change\n")
            at.write("added-by-main.txt", "also new\n")
            commit(at, "main")
        }
        val result = both(ours, theirs, "topic", arguments = arrayOf("--no-edit"))
        assertIs<MergeResult.Merged>(result)
        assertTrue(File(ours, "new/name.txt").readText().contains("changed by topic"))
    }

    @Test
    fun conflicts_are_left_as_git_leaves_them_in_each_style() = runTest {
        for (style in listOf(ConflictStyle.Merge, ConflictStyle.Diff3, ConflictStyle.ZealousDiff3)) {
            val name = when (style) {
                ConflictStyle.Merge -> "merge"
                ConflictStyle.Diff3 -> "diff3"
                ConflictStyle.ZealousDiff3 -> "zdiff3"
            }
            val (ours, theirs) = twins { at -> conflicting(at) }
            git(theirs, "config", "merge.conflictStyle", name)
            val result = both(ours, theirs, "topic", MergeOptions(conflictStyle = style))
            assertIs<MergeResult.Conflicted>(result)
            val byPath = result.conflicts.associateBy { it.path }
            assertEquals(ConflictKind.BothModified, byPath.getValue("text.txt").kind)
            assertTrue(byPath.getValue("text.txt").hunks.isNotEmpty())
            assertEquals(ConflictKind.BothAdded, byPath.getValue("added.txt").kind)
            assertEquals(ConflictKind.RemovedByThem, byPath.getValue("kept-by-main.txt").kind)
            assertEquals(ConflictKind.RemovedByUs, byPath.getValue("kept-by-topic.txt").kind)
            assertEquals(ConflictKind.BothModified, byPath.getValue("data.bin").kind)
            // What git says of the same paths.
            val status = git(theirs, "status", "--porcelain=v1").lines().associate { it.substring(3) to it.substring(0, 2) }
            assertEquals(mapOf("text.txt" to "UU", "added.txt" to "AA", "kept-by-main.txt" to "UD", "kept-by-topic.txt" to "DU", "data.bin" to "UU"), status.filterKeys { it in byPath })
            // kgit reads the conflicts of a merge in progress, as it would git's.
            val again = kgit(ours) { it.merges.conflicts(style) }
            assertEquals(result.conflicts.map { it.path to it.kind }, again.map { it.path to it.kind })
            assertEquals(result.conflicts.flatMap { c -> c.hunks.map { listOf(c.path, it.line, it.ours, it.theirs) } }, again.flatMap { c -> c.hunks.map { listOf(c.path, it.line, it.ours, it.theirs) } })
            // Each conflict's three versions are the ones git staged.
            val stages = git(theirs, "ls-files", "-s").lines().map { it.split(Regex("\\s+")) }.filter { it[2] != "0" }
                .groupBy({ it[3] }, { it[2].toInt() to it[1] })
            for (c in result.conflicts) {
                val staged = stages.getValue(c.path).toMap()
                assertEquals(listOf(staged[1], staged[2], staged[3]), listOf(c.base?.id?.toString(), c.ours?.id?.toString(), c.theirs?.id?.toString()), c.path)
                c.ours?.let { assertEquals(git(theirs, "show", ":2:${c.path}"), it.contents().decodeToString().trim()) }
            }
        }
    }

    private fun conflicting(at: File) {
        at.write("text.txt", (1..12).joinToString("") { "line $it\n" })
        at.write("kept-by-main.txt", "base\n")
        at.write("kept-by-topic.txt", "base\n")
        at.write("data.bin", "bin\u0000base")
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "topic")
        at.write("text.txt", (1..12).joinToString("") {
            when (it) {
                2 -> "topic two\n"
                3 -> "line 3\nextra from topic\n"
                9 -> "topic nine\n"
                else -> "line $it\n"
            }
        })
        File(at, "kept-by-main.txt").delete()
        at.write("kept-by-topic.txt", "changed by topic\n")
        at.write("added.txt", "added by topic\n")
        at.write("data.bin", "bin\u0000topic")
        commit(at, "topic")
        git(at, "checkout", "-q", "main")
        at.write("text.txt", (1..12).joinToString("") {
            when (it) {
                2 -> "main two\n"
                3 -> "line 3\nextra from main\n"
                9 -> "main nine\n"
                12 -> "line 12, main\n"
                else -> "line $it\n"
            }
        })
        at.write("kept-by-main.txt", "changed by main\n")
        File(at, "kept-by-topic.txt").delete()
        at.write("added.txt", "added by main\n")
        at.write("data.bin", "bin\u0000main")
        commit(at, "main")
    }

    @Test
    fun renames_and_types_that_conflict_are_recorded_as_git_records_them() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("renamed-twice.txt", (1..20).joinToString("") { "the first file's line $it\n" })
            at.write("renamed-and-removed.txt", (1..20).joinToString("") { "the second file's line $it\n" })
            at.write("kind.txt", "a file\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            git(at, "mv", "renamed-twice.txt", "by-topic.txt")
            git(at, "mv", "renamed-and-removed.txt", "moved.txt")
            File(at, "kind.txt").delete()
            Files.createSymbolicLink(File(at, "kind.txt").toPath(), File("elsewhere").toPath())
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            git(at, "mv", "renamed-twice.txt", "by-main.txt")
            File(at, "renamed-and-removed.txt").delete()
            at.write("kind.txt", "a file, changed\n")
            commit(at, "main")
        }
        val result = both(ours, theirs, "topic")
        assertIs<MergeResult.Conflicted>(result)
        assertEquals(ConflictKind.BothRemoved, result.conflicts.single { it.path == "renamed-twice.txt" }.kind)
        assertEquals(ConflictKind.AddedByUs, result.conflicts.single { it.path == "by-main.txt" }.kind)
        assertEquals(ConflictKind.RemovedByUs, result.conflicts.single { it.path == "moved.txt" }.kind)
    }

    @Test
    fun several_common_ancestors_are_merged_first() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("f.txt", (1..20).joinToString("") { "line $it\n" })
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("f.txt", (1..20).joinToString("") { if (it == 5) "topic five\n" else "line $it\n" })
            commit(at, "topic 1")
            git(at, "checkout", "-q", "main")
            at.write("f.txt", (1..20).joinToString("") { if (it == 15) "main fifteen\n" else "line $it\n" })
            commit(at, "main 1")
            // Each merges the other's first commit: two best common ancestors.
            clock += 60
            git(at, "merge", "-q", "--no-edit", "topic~0")
            git(at, "checkout", "-q", "topic")
            clock += 60
            git(at, "merge", "-q", "--no-edit", "main~1")
            at.write("g.txt", "topic adds\n")
            commit(at, "topic 2")
            git(at, "checkout", "-q", "main")
            at.write("h.txt", "main adds\n")
            commit(at, "main 2")
        }
        assertEquals(2, git(ours, "merge-base", "--all", "main", "topic").lines().size)
        assertIs<MergeResult.Merged>(both(ours, theirs, "topic", arguments = arrayOf("--no-edit")))
    }

    @Test
    fun several_common_ancestors_that_conflict_are_merged_as_git_merges_them() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("f.txt", (1..10).joinToString("") { "line $it\n" })
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "a")
            at.write("f.txt", (1..10).joinToString("") { if (it == 5) "a five\n" else "line $it\n" })
            commit(at, "a")
            git(at, "checkout", "-q", "-b", "b", "main")
            at.write("f.txt", (1..10).joinToString("") { if (it == 5) "b five\n" else "line $it\n" })
            commit(at, "b")
            // Two merges of a and b, each resolving the conflict its own way.
            git(at, "checkout", "-q", "-b", "topic", "a")
            clock += 60
            run(at, "merge", "-q", "b")
            at.write("f.txt", (1..10).joinToString("") { if (it == 5) "topic five\n" else "line $it\n" })
            commit(at, "topic resolves")
            git(at, "checkout", "-q", "-B", "main", "b")
            clock += 60
            run(at, "merge", "-q", "a")
            at.write("f.txt", (1..10).joinToString("") { if (it == 5) "main five\n" else "line $it\n" })
            commit(at, "main resolves")
        }
        for (style in listOf("merge", "diff3")) {
            val (o, t) = if (style == "merge") ours to theirs else twins2(ours, theirs)
            git(t, "config", "merge.conflictStyle", style)
            val result = both(o, t, "topic", MergeOptions(conflictStyle = if (style == "merge") ConflictStyle.Merge else ConflictStyle.Diff3))
            assertIs<MergeResult.Conflicted>(result)
        }
    }

    /** Fresh copies of [ours] before anything was merged there: [ours] itself is reset to where it was. */
    private fun twins2(ours: File, theirs: File): Pair<File, File> {
        git(ours, "merge", "--abort")
        git(theirs, "merge", "--abort")
        return ours to theirs
    }

    @Test
    fun work_in_the_way_refuses_the_merge_and_other_work_is_carried() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("touched.txt", "base\n")
            at.write("untouched.txt", "base\n")
            commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("touched.txt", "topic\n")
            at.write("arrives.txt", "from topic\n")
            commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("other.txt", "main\n")
            commit(at, "main")
        }
        // A change to a file the merge changes: refused, nothing written.
        for (at in listOf(ours, theirs)) at.write("touched.txt", "not committed\n")
        val refused = assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }
        assertEquals(GitFailure.Conflict, refused.failure)
        assertTrue("touched.txt" in refused.message!!)
        assertTrue(run(theirs, "merge", "--no-edit", "topic").first != 0)
        same(ours, theirs)
        // Staged, the same.
        for (at in listOf(ours, theirs)) git(at, "add", "touched.txt")
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }.failure)
        for (at in listOf(ours, theirs)) git(at, "reset", "-q", "--hard")
        // A file git does not track where the merge writes one.
        for (at in listOf(ours, theirs)) at.write("arrives.txt", "mine\n")
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }.failure)
        assertTrue(run(theirs, "merge", "--no-edit", "topic").first != 0)
        same(ours, theirs)
        for (at in listOf(ours, theirs)) File(at, "arrives.txt").delete()
        // A change the merge does not touch is carried through it.
        for (at in listOf(ours, theirs)) at.write("untouched.txt", "not committed, and kept\n")
        assertIs<MergeResult.Merged>(both(ours, theirs, "topic", arguments = arrayOf("--no-edit")))
        assertEquals("not committed, and kept\n", File(ours, "untouched.txt").readText())
    }

    @Test
    fun a_staged_change_to_a_file_the_merge_does_not_touch_is_treated_as_git_treats_it() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("untouched.txt", "base\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("topic.txt", "topic\n"); commit(at, "topic")
            git(at, "checkout", "-q", "main")
            at.write("main.txt", "main\n"); commit(at, "main")
        }
        for (at in listOf(ours, theirs)) {
            at.write("untouched.txt", "staged\n")
            git(at, "add", "untouched.txt")
        }
        clock += 60
        val refusedByGit = run(theirs, "merge", "--no-edit", "topic").first != 0
        val kgit = runCatching { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }
        assertEquals(refusedByGit, kgit.isFailure, "git ${if (refusedByGit) "refused" else "merged"}; kgit: $kgit")
        if (refusedByGit) assertEquals(GitFailure.Conflict, (kgit.exceptionOrNull() as GitException).failure)
        same(ours, theirs)
    }

    @Test
    fun a_merge_in_progress_is_reported_aborted_and_finished() = runTest {
        val (ours, theirs) = twins { at -> conflicting(at) }
        assertIs<MergeResult.Conflicted>(both(ours, theirs, "topic"))
        val progress = kgit(ours) { it.merges.inProgress() }!!
        assertEquals(git(ours, "rev-parse", "topic"), progress.heads.single().toString())
        assertTrue(progress.message.startsWith("Merge branch 'topic'\n\n# Conflicts:\n"))
        // Another merge while one is in progress is refused.
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) } }.failure)
        // Committing with conflicts left is refused.
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { kgit(ours) { it.commits.create("Merge", committer = committer) } }.failure)

        // Abandoned, as git abandons it.
        kgit(ours) { it.merges.abort() }
        git(theirs, "merge", "--abort")
        same(ours, theirs)
        assertNull(kgit(ours) { it.merges.inProgress() })

        // Merged again and finished: each conflict resolved and staged, then committed.
        assertIs<MergeResult.Conflicted>(both(ours, theirs, "topic"))
        clock += 60
        for (at in listOf(ours, theirs)) {
            at.write("text.txt", "resolved\n")
            at.write("added.txt", "resolved\n")
            at.write("data.bin", "resolved\n")
        }
        git(theirs, "add", "-A")
        kgit(ours) { it.index.stage("text.txt", "added.txt", "data.bin", "kept-by-main.txt", "kept-by-topic.txt") }
        kgit(ours) { it.commits.create("Merge branch 'topic'\n", committer = committer) }
        git(theirs, "commit", "-q", "-m", "Merge branch 'topic'")
        same(ours, theirs)
        assertNull(gitFile(ours, "MERGE_HEAD"))
    }

    @Test
    fun git_finishes_kgit_s_merge_and_kgit_finishes_git_s() = runTest {
        val (ours, theirs) = twins { at -> conflicting(at) }
        // kgit begins, git finishes.
        assertIs<MergeResult.Conflicted>(kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer)) })
        ours.write("text.txt", "resolved\n"); ours.write("added.txt", "resolved\n"); ours.write("data.bin", "resolved\n")
        git(ours, "add", "-A")
        git(ours, "commit", "-q", "--no-edit")
        assertEquals(listOf(git(ours, "rev-parse", "main~1"), git(ours, "rev-parse", "topic")), git(ours, "log", "-1", "--format=%P").split(" "))

        // git begins, kgit finishes.
        assertTrue(run(theirs, "merge", "topic").first != 0)
        assertEquals(5, kgit(theirs) { it.merges.conflicts() }.size)
        theirs.write("text.txt", "resolved\n"); theirs.write("added.txt", "resolved\n"); theirs.write("data.bin", "resolved\n")
        kgit(theirs) {
            it.index.stage("text.txt", "added.txt", "data.bin", "kept-by-main.txt", "kept-by-topic.txt")
            it.commits.create(it.merges.inProgress()!!.message.lines().takeWhile { line -> !line.startsWith("#") }.joinToString("\n").trim(), committer = committer)
        }
        assertEquals(listOf(git(theirs, "rev-parse", "main~1"), git(theirs, "rev-parse", "topic")), git(theirs, "log", "-1", "--format=%P").split(" "))
        assertEquals("", git(theirs, "status", "--porcelain"))
        git(theirs, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun not_committed_messages_and_unrelated_histories() = runTest {
        val (ours, theirs) = twins { at ->
            at.write("a.txt", "a\n"); commit(at, "base")
            git(at, "checkout", "-q", "-b", "topic")
            at.write("b.txt", "b\n"); commit(at, "topic")
            git(at, "checkout", "-q", "-b", "feature", "main")
            at.write("c.txt", "c\n"); commit(at, "feature")
            git(at, "tag", "v1", "topic")
        }
        // Into a branch other than main: "into feature". Not committed: staged, with the merge in progress.
        assertIs<MergeResult.Staged>(both(ours, theirs, "topic", MergeOptions(commit = false), "--no-commit"))
        kgit(ours) { it.merges.abort() }
        git(theirs, "merge", "--abort")
        same(ours, theirs)
        assertIs<MergeResult.Merged>(both(ours, theirs, "v1", arguments = arrayOf("--no-edit")))

        // A history with nothing in common is refused unless allowed.
        val start = clock
        for (at in listOf(ours, theirs)) {
            clock = start
            git(at, "checkout", "-q", "--orphan", "alone")
            git(at, "rm", "-rq", "--cached", ".")
            for (f in listOf("a.txt", "b.txt", "c.txt")) File(at, f).delete()
            at.write("alone.txt", "alone\n")
            commit(at, "alone")
            git(at, "checkout", "-q", "feature")
        }
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { kgit(ours) { it.merges.merge("alone", MergeOptions(committer = committer)) } }.failure)
        assertIs<MergeResult.Merged>(both(ours, theirs, "alone", MergeOptions(allowUnrelatedHistories = true), "--allow-unrelated-histories", "--no-edit"))
    }
}
