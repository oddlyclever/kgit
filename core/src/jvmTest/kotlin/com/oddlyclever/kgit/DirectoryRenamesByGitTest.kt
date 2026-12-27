package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Merging where one side renamed a directory, against git merging the same branches in a copy of the same repository,
 * at the same time and by the same person, with each `merge.directoryRenames`: the same outcome, index, working tree,
 * merge files, commits and reflogs.
 */
class DirectoryRenamesByGitTest {
    private val root = Files.createTempDirectory("kgit-dir-renames").toRealPath().toFile()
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

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** Every file of the working tree, by path, with its contents. */
    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }
        .associate { it.relativeTo(at).path to it.readText() }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.exists() }?.readText()

    /** That kgit's repository [ours] is as git left [theirs]. */
    private fun same(ours: File, theirs: File) {
        assertEquals(tree(theirs), tree(ours), "working tree")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index")
        for (name in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "ORIG_HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), name)
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"), "HEAD")
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"), "reflog")
        assertEquals(git(theirs, "status", "--porcelain=v1", "--untracked-files=all"), git(ours, "status", "--porcelain=v1", "--untracked-files=all"), "status")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    /** A repository where main and topic each did their part to [base], with `merge.directoryRenames` set to [mode], twice. */
    private fun diverged(mode: String?, base: (File) -> Unit, topic: (File) -> Unit, main: (File) -> Unit): Pair<File, File> {
        val n = made++
        val source = File(root, "source$n")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        git(source, "config", "user.name", "C. Committer")
        git(source, "config", "user.email", "committer@example.com")
        mode?.let { git(source, "config", "merge.directoryRenames", it) }
        base(source); commit(source, "base")
        git(source, "checkout", "-q", "-b", "topic")
        topic(source); commit(source, "topic")
        git(source, "checkout", "-q", "main")
        main(source); commit(source, "main")
        clock += 60
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor()
        ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor()
        return ours to theirs
    }

    /** Both merge topic: git with `git merge --no-edit`, kgit with [directoryRenames] or the setting. */
    private suspend fun both(ours: File, theirs: File, directoryRenames: DirectoryRenames? = null, vararg gitConfig: String): MergeResult {
        clock += 60
        val result = kgit(ours) { it.merges.merge("topic", MergeOptions(committer = committer, directoryRenames = directoryRenames)) }
        run(theirs, *gitConfig, "merge", "--no-edit", "topic")
        same(ours, theirs)
        return result
    }

    private fun lines(name: String, n: Int = 3) = (1..n).joinToString("") { "$name line $it\n" }

    private fun threeFiles(at: File) = listOf("a", "b", "c").forEach { at.write("old/$it.txt", lines(it)) }

    private fun rename(at: File, from: String, to: String) {
        git(at, "mv", from, to)
    }

    @Test
    fun a_file_added_in_a_renamed_directory_follows_it_as_each_setting_says() = runTest {
        for (mode in listOf(null, "conflict", "true", "false")) {
            val (ours, theirs) = diverged(mode, ::threeFiles, { rename(it, "old", "new") }, { it.write("old/added.txt", "added\n") })
            val result = both(ours, theirs)
            when (mode) {
                null, "conflict" -> {
                    assertIs<MergeResult.Conflicted>(result)
                    val conflict = result.conflicts.single()
                    assertEquals("new/added.txt", conflict.path)
                    assertEquals(ConflictKind.AddedByUs, conflict.kind)
                    assertTrue(result.notes.single().startsWith("CONFLICT (file location): old/added.txt added in HEAD inside a directory that was renamed in topic"))
                }
                "true" -> {
                    assertIs<MergeResult.Merged>(result)
                    assertTrue(File(ours, "new/added.txt").exists())
                }
                else -> {
                    assertIs<MergeResult.Merged>(result)
                    assertTrue(File(ours, "old/added.txt").exists())
                }
            }
        }
    }

    @Test
    fun the_option_overrides_the_setting() = runTest {
        val (ours, theirs) = diverged("conflict", ::threeFiles, { rename(it, "old", "new") }, { it.write("old/added.txt", "added\n") })
        assertIs<MergeResult.Merged>(both(ours, theirs, DirectoryRenames.Follow, "-c", "merge.directoryRenames=true"))
        val (ours2, theirs2) = diverged(null, ::threeFiles, { rename(it, "old", "new") }, { it.write("old/added.txt", "added\n") })
        assertIs<MergeResult.Merged>(both(ours2, theirs2, DirectoryRenames.Ignore, "-c", "merge.directoryRenames=false"))
        // Renames turned off turn directory renames off with them.
        val (ours3, theirs3) = diverged(null, ::threeFiles, { rename(it, "old", "new") }, { it.write("old/added.txt", "added\n") })
        git(ours3, "config", "merge.renames", "false")
        git(theirs3, "config", "merge.renames", "false")
        assertIs<MergeResult.Merged>(both(ours3, theirs3))
    }

    @Test
    fun what_their_side_added_or_renamed_into_the_directory_follows_our_rename() = runTest {
        // Their new file, and a file they renamed into the directory that we did not change.
        val (ours, theirs) = diverged(null, { threeFiles(it); it.write("x.txt", lines("x", 6)) }, { at ->
            at.write("old/added.txt", "theirs\n"); rename(at, "x.txt", "old/x.txt")
        }, { rename(it, "old", "new") })
        val result = both(ours, theirs)
        assertIs<MergeResult.Conflicted>(result)
        assertEquals(listOf("new/added.txt" to ConflictKind.AddedByThem, "new/x.txt" to ConflictKind.AddedByThem), result.conflicts.map { it.path to it.kind })

        // A file they renamed into it that we changed under its old name: all three versions, merged.
        val (ours2, theirs2) = diverged(null, { threeFiles(it); it.write("x.txt", lines("x", 6)) }, { rename(it, "x.txt", "old/x.txt") }, { at ->
            rename(at, "old", "new"); at.write("x.txt", lines("x", 5) + "x changed by main\n")
        })
        val result2 = both(ours2, theirs2)
        assertIs<MergeResult.Conflicted>(result2)
        assertEquals(ConflictKind.BothModified, result2.conflicts.single().kind)
        assertTrue(result2.notes.single().startsWith("CONFLICT (file location): x.txt renamed to old/x.txt in topic"))
        assertTrue(File(ours2, "new/x.txt").readText().endsWith("x changed by main\n"))

        // With the setting true, both go on cleanly.
        val (ours3, theirs3) = diverged("true", { threeFiles(it); it.write("x.txt", lines("x", 6)) }, { at ->
            at.write("old/added.txt", "theirs\n"); rename(at, "x.txt", "old/x.txt")
        }, { rename(it, "old", "new") })
        assertIs<MergeResult.Merged>(both(ours3, theirs3))
    }

    @Test
    fun a_path_in_the_way_is_an_add_add_conflict_at_the_new_place() = runTest {
        val (ours, theirs) = diverged(null, ::threeFiles, { it.write("old/added.txt", "theirs\n") }, { at ->
            rename(at, "old", "new"); at.write("new/added.txt", "ours in the way\n")
        })
        val result = both(ours, theirs)
        assertIs<MergeResult.Conflicted>(result)
        assertEquals(ConflictKind.BothAdded, result.conflicts.single().kind)
    }

    @Test
    fun a_renamed_file_s_markers_name_each_side_s_path() = runTest {
        for (style in listOf("merge", "diff3", "zdiff3")) {
            val base = "1\n2\n3\n4\n5\n"
            // Ours renamed and changed it; theirs changed the same line under the old name; and the other way round.
            for (oursRenames in listOf(true, false)) {
                val (ours, theirs) = diverged(null, { it.write("x.txt", base) }, { at ->
                    if (!oursRenames) rename(at, "x.txt", "z.txt")
                    at.write(if (oursRenames) "x.txt" else "z.txt", base.replace("3", "THEIRS"))
                }, { at ->
                    if (oursRenames) rename(at, "x.txt", "y.txt")
                    at.write(if (oursRenames) "y.txt" else "x.txt", base.replace("3", "OURS"))
                })
                for (at in listOf(ours, theirs)) git(at, "config", "merge.conflictStyle", style)
                assertIs<MergeResult.Conflicted>(both(ours, theirs))
            }
            // A file moved by a directory rename onto one ours added there.
            val (ours, theirs) = diverged(null, ::threeFiles, { it.write("old/added.txt", "theirs\n") }, { at ->
                rename(at, "old", "new"); at.write("new/added.txt", "ours in the way\n")
            })
            for (at in listOf(ours, theirs)) git(at, "config", "merge.conflictStyle", style)
            assertIs<MergeResult.Conflicted>(both(ours, theirs))
        }
    }

    @Test
    fun a_directory_split_between_several_moves_nothing_unless_one_took_most() = runTest {
        val four = { at: File -> listOf("a", "b", "c", "d").forEach { at.write("old/$it.txt", lines(it)) } }
        fun split(toFirst: List<String>) = { at: File ->
            File(at, "d1").mkdirs(); File(at, "d2").mkdirs()
            for (f in listOf("a", "b", "c", "d")) rename(at, "old/$f.txt", if (f in toFirst) "d1/" else "d2/")
        }
        // Two and two: git cannot tell where it went, stops, and names no path.
        val (ours, theirs) = diverged(null, four, split(listOf("a", "b")), { it.write("old/added.txt", "added\n") })
        val result = both(ours, theirs)
        assertIs<MergeResult.Conflicted>(result)
        assertTrue(result.conflicts.isEmpty())
        assertTrue(result.notes.single().startsWith("CONFLICT (directory rename split): Unclear where to rename old to"))
        // Nothing is left unresolved, so a commit finishes it, as git's does.
        clock += 60
        kgit(ours) { it.commits.create(it.merges.inProgress()!!.message, committer, committer) }
        git(theirs, "commit", "-q", "--no-edit")
        same(ours, theirs)

        // Three and one: the three win.
        val (ours2, theirs2) = diverged(null, four, split(listOf("a", "b", "c")), { it.write("old/added.txt", "added\n") })
        val result2 = both(ours2, theirs2)
        assertIs<MergeResult.Conflicted>(result2)
        assertEquals("d1/added.txt", result2.conflicts.single().path)

        // A split with nothing added in it is no conflict at all.
        val (ours3, theirs3) = diverged(null, { four(it); it.write("z.txt", "z\n") }, split(listOf("a", "b")), { it.write("z.txt", "zz\n") })
        assertIs<MergeResult.Merged>(both(ours3, theirs3))
    }

    @Test
    fun a_directory_renamed_on_both_sides_or_kept_on_one_is_not_followed() = runTest {
        val (ours, theirs) = diverged(null, ::threeFiles, { rename(it, "old", "d2") }, { rename(it, "old", "d1") })
        val result = both(ours, theirs)
        assertIs<MergeResult.Conflicted>(result)
        assertTrue(result.notes.all { it.startsWith("CONFLICT (rename/rename)") })

        // They moved two of its three files: the directory is still there on their side, so it was not renamed.
        val (ours2, theirs2) = diverged(null, ::threeFiles, { at ->
            File(at, "new").mkdirs(); rename(at, "old/a.txt", "new/"); rename(at, "old/b.txt", "new/")
        }, { it.write("old/added.txt", "added\n") })
        assertIs<MergeResult.Merged>(both(ours2, theirs2))
        assertTrue(File(ours2, "old/added.txt").exists())
    }

    @Test
    fun nested_directories_and_their_parents_follow_as_git_follows_them() = runTest {
        // a/b/c moved to x/b/c: a and a/b went to x and x/b with it.
        val (ours, theirs) = diverged(null, { at -> listOf("f1", "f2", "f3").forEach { at.write("a/b/c/$it.txt", lines(it)) } }, { rename(it, "a", "x") }, { at ->
            at.write("a/new.txt", "n1\n"); at.write("a/b/new.txt", "n2\n"); at.write("a/b/c/new.txt", "n3\n")
        })
        val result = both(ours, theirs)
        assertIs<MergeResult.Conflicted>(result)
        assertEquals(listOf("x/b/c/new.txt", "x/b/new.txt", "x/new.txt"), result.conflicts.map { it.path })

        // A subdirectory moved elsewhere, its parent kept: only what was added in the subdirectory follows.
        val (ours2, theirs2) = diverged(null, { at ->
            listOf("f1", "f2").forEach { at.write("old/sub/$it.txt", lines(it)) }; at.write("old/g.txt", lines("g"))
        }, { at -> File(at, "elsewhere").mkdirs(); rename(at, "old/sub", "elsewhere/sub") }, { at ->
            at.write("old/sub/n.txt", "n\n"); at.write("old/m.txt", "m\n")
        })
        val result2 = both(ours2, theirs2)
        assertIs<MergeResult.Conflicted>(result2)
        assertEquals(listOf("elsewhere/sub/n.txt"), result2.conflicts.map { it.path })

        // The whole tree renamed: a file added in a subdirectory follows to the same subdirectory there.
        val (ours3, theirs3) = diverged("true", { at ->
            listOf("f1", "f2").forEach { at.write("old/sub/$it.txt", lines(it)) }; at.write("old/g.txt", lines("g"))
        }, { rename(it, "old", "new") }, { it.write("old/sub/n.txt", "n\n") })
        assertIs<MergeResult.Merged>(both(ours3, theirs3))
        assertTrue(File(ours3, "new/sub/n.txt").exists())
    }

    @Test
    fun a_merge_stopped_for_a_file_location_is_finished_by_git_or_by_kgit() = runTest {
        val (ours, theirs) = diverged(null, ::threeFiles, { rename(it, "old", "new") }, { it.write("old/added.txt", "added\n") })
        both(ours, theirs)
        clock += 60
        // Confirming the move is staging the file where it is.
        kgit(ours) { r -> r.index.stage("new/added.txt"); r.commits.create(r.merges.inProgress()!!.message, committer, committer) }
        git(theirs, "add", "new/added.txt")
        git(theirs, "commit", "-q", "--no-edit")
        same(ours, theirs)
    }
}
