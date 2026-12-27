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
 * Stashing, against `git stash` doing the same in a copy of the same repository, at the same time and by the same
 * person: the same stash commits, reflogs, working tree, index and status; and each applying the other's stashes.
 */
class StashByGitTest {
    private val root = Files.createTempDirectory("kgit-stash").toRealPath().toFile()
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

    private val person get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun commit(at: File, message: String) {
        clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    /** A repository with a few files committed, changed by [change], then two copies of it: one for kgit and one for git. */
    private fun twins(change: (File) -> Unit = {}): Pair<File, File> {
        val n = made++
        val source = File(root, "source$n")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        git(source, "config", "user.name", "C. Committer")
        git(source, "config", "user.email", "committer@example.com")
        source.write("f.txt", "a\nb\nc\n")
        source.write("g.txt", "g\n")
        source.write("h.txt", "h\n")
        source.write("dir/d.txt", "d\n")
        source.write(".gitignore", "*.log\n")
        commit(source, "base")
        change(source)
        clock += 60
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        check(ProcessBuilder("cp", "-a", source.path, ours.path).start().waitFor() == 0)
        check(ProcessBuilder("cp", "-a", source.path, theirs.path).start().waitFor() == 0)
        return ours to theirs
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** Every file of the working tree, by path: its contents. */
    private fun tree(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }
        .filter { it.isFile }.associate { it.relativeTo(at).path to (if (it.canExecute()) "x " else "") + it.readText() }

    private fun gitFile(at: File, name: String): String? = File(at, ".git/$name").takeIf { it.exists() }?.readText()

    /** That kgit's repository [ours] is as git left [theirs]. */
    private fun same(ours: File, theirs: File) {
        assertEquals(tree(theirs), tree(ours), "working tree")
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"), "index")
        assertEquals(git(theirs, "status", "--porcelain=v1", "--untracked-files=all"), git(ours, "status", "--porcelain=v1", "--untracked-files=all"), "status")
        assertEquals(run(theirs, "rev-parse", "--verify", "-q", "refs/stash").second, run(ours, "rev-parse", "--verify", "-q", "refs/stash").second, "refs/stash")
        assertEquals(gitFile(theirs, "logs/refs/stash"), gitFile(ours, "logs/refs/stash"), "the stash's reflog")
        assertEquals(gitFile(theirs, "logs/HEAD"), gitFile(ours, "logs/HEAD"), "HEAD's reflog")
        assertEquals(git(theirs, "stash", "list"), git(ours, "stash", "list"), "stash list")
        for (name in listOf("MERGE_HEAD", "MERGE_MSG", "CHERRY_PICK_HEAD")) assertEquals(gitFile(theirs, name), gitFile(ours, name), name)
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    /** The changes most tests stash: staged, staged and changed again, not staged, removed, added, and untracked. */
    private val changes: (File) -> Unit = { at: File ->
        at.write("f.txt", "a\nb\nc\nstaged\n")
        git(at, "add", "f.txt")
        at.write("f.txt", "a\nb\nc\nstaged\nand not\n")
        at.write("g.txt", "g changed\n")
        File(at, "h.txt").delete()
        at.write("new.txt", "new\n")
        git(at, "add", "new.txt")
        at.write("loose.txt", "untracked\n")
        at.write("more/inside.txt", "untracked too\n")
        at.write("debug.log", "ignored\n")
    }

    /** git, with [input] for its questions. */
    private fun answering(at: File, input: String, vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
        }.start()
        process.outputStream.use { it.write(input.toByteArray()) }
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}:\n$output" }
        return output
    }

    @Test
    fun chosen_changes_are_stashed_as_git_s_patch_stashes_them() = runTest {
        val long = (1..20).joinToString("") { "line $it\n" }
        val (ours, theirs) = twins { at ->
            at.write("long.txt", long)
            commit(at, "long")
            at.write("long.txt", long.replace("line 2\n", "line two\n").replace("line 18\n", "line eighteen\n"))
            at.write("g.txt", "g changed\n")
            File(at, "h.txt").delete()
            File(at, "dir/d.txt").setExecutable(true)
            at.write("f.txt", "a\nb\nc\nstaged\n")
            git(at, "add", "f.txt")
        }
        val answers = listOf(true, false, true, false, true, true, false)
        val choices = kgit(ours) { it.stash.choices() }
        assertEquals(
            listOf("dir/d.txt ModeChange", "f.txt @@ -1,3 +1,4 @@", "g.txt @@ -1 +1 @@", "h.txt Deletion", "long.txt @@ -1,5 +1,5 @@", "long.txt @@ -15,6 +15,6 @@"),
            choices.map { it.toString() }.let { it.take(6) },
        )
        val picked = choices.filterIndexed { i, _ -> answers.getOrElse(i) { false } }
        kgit(ours) { it.stash.push(chosen = picked, person = person) }
        answering(theirs, answers.take(choices.size).joinToString("") { if (it) "y\n" else "n\n" }, "stash", "push", "-q", "-p")
        same(ours, theirs)
        // Taken back, as git brings it back.
        kgit(ours) { it.stash.pop() }
        git(theirs, "stash", "pop", "-q")
        same(ours, theirs)
    }

    @Test
    fun all_files_ignored_ones_too() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(all = true, person = person) }
        git(theirs, "stash", "push", "-q", "--all")
        same(ours, theirs)
        assertEquals(git(theirs, "cat-file", "-p", "refs/stash^3^{tree}"), git(ours, "cat-file", "-p", "refs/stash^3^{tree}"))
        kgit(ours) { it.stash.pop() }
        git(theirs, "stash", "pop", "-q")
        same(ours, theirs)
    }

    @Test
    fun pathspecs_select_what_git_s_select() = runTest {
        for (spec in listOf(listOf("*.txt"), listOf(".", ":!f.txt"), listOf(":(exclude)g.txt"), listOf(":(glob)dir/*.txt"), listOf(":(icase)G.TXT"), listOf("d*"), listOf(":(literal)f.txt"))) {
            val (ours, theirs) = twins(changes)
            kgit(ours) { it.stash.push(paths = spec, person = person) }
            git(theirs, *(listOf("stash", "push", "-q", "--") + spec).toTypedArray())
            same(ours, theirs)
        }
    }

    @Test
    fun a_stash_is_git_s() = runTest {
        val (ours, theirs) = twins(changes)
        val made = kgit(ours) { it.stash.push(person = person) }
        git(theirs, "stash", "push", "-q")
        assertEquals("stash@{0}: WIP on main: ${git(theirs, "rev-parse", "--short", "HEAD")} base", made.toString())
        assertEquals(git(theirs, "rev-parse", "refs/stash"), made!!.id.toString())
        same(ours, theirs)
    }

    @Test
    fun untracked_files_kept_index_and_a_message() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(message = "with untracked", untracked = true, person = person) }
        git(theirs, "stash", "push", "-q", "-u", "-m", "with untracked")
        same(ours, theirs)
        assertEquals(git(theirs, "cat-file", "-p", "refs/stash^3"), git(ours, "cat-file", "-p", "refs/stash^3"))

        val (ours2, theirs2) = twins(changes)
        kgit(ours2) { it.stash.push(keepIndex = true, person = person) }
        git(theirs2, "stash", "push", "-q", "--keep-index")
        same(ours2, theirs2)
    }

    @Test
    fun only_the_paths_given() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(paths = listOf("f.txt", "dir"), person = person) }
        git(theirs, "stash", "push", "-q", "--", "f.txt", "dir")
        same(ours, theirs)
        // Only g.txt, staged.
        val (ours2, theirs2) = twins(changes)
        kgit(ours2) { it.stash.push(paths = listOf("g.txt", "new.txt"), untracked = true, person = person) }
        git(theirs2, "stash", "push", "-q", "-u", "--", "g.txt", "new.txt")
        same(ours2, theirs2)
        kgit(ours2) { r -> assertFailsWith<GitException> { r.stash.push(paths = listOf("nothing-here"), person = person) } }
    }

    @Test
    fun detached_and_nothing_to_stash() = runTest {
        val (ours, theirs) = twins { at -> git(at, "checkout", "-q", "--detach"); at.write("g.txt", "detached\n") }
        kgit(ours) { it.stash.push(person = person) }
        git(theirs, "stash", "push", "-q")
        same(ours, theirs)
        assertNull(kgit(ours) { it.stash.push(person = person) })
        assertEquals("No local changes to save", git(theirs, "stash", "push"))
        same(ours, theirs)
    }

    /** Three stashes, made by kgit in one copy and by git in the other. */
    private suspend fun three(): Pair<File, File> {
        val (ours, theirs) = twins()
        for ((i, text) in listOf("one", "two", "three").withIndex()) {
            clock += 60
            for (at in listOf(ours, theirs)) {
                at.write("g.txt", "g $text\n")
                if (i == 1) {
                    at.write("added-$text.txt", "$text\n")
                    git(at, "add", "added-$text.txt")
                }
            }
            kgit(ours) { it.stash.push(message = text, person = person) }
            git(theirs, "stash", "push", "-q", "-m", text)
        }
        same(ours, theirs)
        return ours to theirs
    }

    @Test
    fun listing_applying_popping_dropping_and_clearing() = runTest {
        val (ours, theirs) = three()
        assertEquals(listOf("stash@{0}: On main: three", "stash@{1}: On main: two", "stash@{2}: On main: one"), kgit(ours) { it.stash.list() }.map { it.toString() })

        assertIs<StashApplied.Applied>(kgit(ours) { it.stash.apply(1) })
        git(theirs, "stash", "apply", "-q", "stash@{1}")
        same(ours, theirs)

        for (at in listOf(ours, theirs)) git(at, "reset", "-q", "--hard")
        assertIs<StashApplied.Applied>(kgit(ours) { it.stash.apply(1, restoreIndex = true, person = person) })
        git(theirs, "stash", "apply", "-q", "--index", "stash@{1}")
        same(ours, theirs)

        for (at in listOf(ours, theirs)) git(at, "reset", "-q", "--hard")
        kgit(ours) { it.stash.pop() }
        git(theirs, "stash", "pop", "-q")
        same(ours, theirs)

        kgit(ours) { it.stash.drop(1) }
        git(theirs, "stash", "drop", "-q", "stash@{1}")
        same(ours, theirs)

        for (at in listOf(ours, theirs)) git(at, "reset", "-q", "--hard")
        clock += 60
        for (at in listOf(ours, theirs)) at.write("h.txt", "again\n")
        kgit(ours) { it.stash.push(person = person) }
        git(theirs, "stash", "push", "-q")
        kgit(ours) { it.stash.drop(0) }
        git(theirs, "stash", "drop", "-q")
        same(ours, theirs)

        kgit(ours) { it.stash.clear() }
        git(theirs, "stash", "clear")
        same(ours, theirs)
        assertTrue(kgit(ours) { it.stash.list() }.isEmpty())
    }

    @Test
    fun each_applies_the_other_s_stashes() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(untracked = true, person = person) }
        git(theirs, "stash", "push", "-q", "-u")
        // git applies kgit's stash, and kgit applies git's: each ends as the other would.
        git(ours, "stash", "apply", "-q", "--index")
        assertIs<StashApplied.Applied>(kgit(theirs) { it.stash.apply(restoreIndex = true, person = person) })
        same(ours, theirs)
    }

    @Test
    fun applying_over_what_changed_since() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(untracked = true, person = person) }
        git(theirs, "stash", "push", "-q", "-u")
        val at0 = clock
        for (at in listOf(ours, theirs)) {
            clock = at0
            at.write("f.txt", "changed first\na\nb\nc\n")
            commit(at, "moved on")
            at.write("dir/d.txt", "d, not staged\n")
        }
        assertIs<StashApplied.Applied>(kgit(ours) { it.stash.pop() })
        git(theirs, "stash", "pop", "-q")
        same(ours, theirs)
    }

    @Test
    fun a_conflict_is_left_as_git_leaves_it_and_pop_keeps_the_stash() = runTest {
        for (style in listOf(ConflictStyle.Merge, ConflictStyle.Diff3)) {
            val (ours, theirs) = twins(changes)
            kgit(ours) { it.stash.push(person = person) }
            git(theirs, "stash", "push", "-q")
            val at0 = clock
            for (at in listOf(ours, theirs)) {
                clock = at0
                at.write("g.txt", "g moved on\n")
                commit(at, "moved on")
            }
            val result = kgit(ours) { it.stash.pop(conflictStyle = style) }
            assertIs<StashApplied.Conflicted>(result)
            assertEquals(listOf("g.txt"), result.conflicts.map { it.path })
            val (code, _) = run(theirs, "-c", "merge.conflictStyle=${if (style == ConflictStyle.Diff3) "diff3" else "merge"}", "stash", "pop")
            assertEquals(1, code)
            same(ours, theirs)
        }
    }

    @Test
    fun changes_in_the_way_refuse_it_and_nothing_is_written() = runTest {
        val (ours, theirs) = twins(changes)
        kgit(ours) { it.stash.push(person = person) }
        git(theirs, "stash", "push", "-q")
        for (at in listOf(ours, theirs)) at.write("g.txt", "here meanwhile\n")
        val refused = kgit(ours) { r -> assertFailsWith<GitException> { r.stash.apply() } }
        assertEquals(GitFailure.Conflict, refused.failure)
        assertEquals(128, run(theirs, "stash", "apply").first)
        same(ours, theirs)
        // And an untracked file where the stash has one.
        val (ours2, theirs2) = twins(changes)
        kgit(ours2) { it.stash.push(untracked = true, person = person) }
        git(theirs2, "stash", "push", "-q", "-u")
        for (at in listOf(ours2, theirs2)) at.write("loose.txt", "back meanwhile\n")
        assertEquals(GitFailure.Conflict, kgit(ours2) { r -> assertFailsWith<GitException> { r.stash.apply() } }.failure)
        assertTrue(run(theirs2, "stash", "apply").first != 0)
        assertEquals(tree(theirs2), tree(ours2))
        assertEquals(git(theirs2, "ls-files", "-s"), git(ours2, "ls-files", "-s"))
    }

    @Test
    fun housekeeping_keeps_stashes_as_git_keeps_them() = runTest {
        val (ours, theirs) = twins()
        // Stashes made long ago.
        val now = System.currentTimeMillis() / 1000
        for (days in listOf(200L, 100L, 10L)) {
            clock = now - days * 24 * 60 * 60
            for (at in listOf(ours, theirs)) at.write("g.txt", "g $days\n")
            kgit(ours) { it.stash.push(message = "$days days", person = person) }
            git(theirs, "stash", "push", "-q", "-m", "$days days")
        }
        same(ours, theirs)
        // git's general expiries never reach the stash; a pattern does.
        for (at in listOf(ours, theirs)) {
            git(at, "config", "gc.reflogExpire", "now")
            git(at, "config", "gc.reflogExpireUnreachable", "now")
        }
        kgit(ours) { it.housekeeping.expireReflogs() }
        git(theirs, "reflog", "expire", "--all")
        assertEquals(3, kgit(ours) { it.stash.list() }.size)
        assertEquals(git(theirs, "stash", "list"), git(ours, "stash", "list"))
        for (at in listOf(ours, theirs)) git(at, "config", "gc.refs/stash.reflogExpire", "150.days")
        kgit(ours) { it.housekeeping.expireReflogs() }
        git(theirs, "reflog", "expire", "--all")
        assertEquals(git(theirs, "stash", "list"), git(ours, "stash", "list"))
        assertEquals(2, kgit(ours) { it.stash.list() }.size)
        // What the stashes left hold is kept by housekeeping.
        kgit(ours) { it.housekeeping.run(pruneOlderThan = kotlin.time.Duration.ZERO) }
        assertIs<StashApplied.Applied>(kgit(ours) { it.stash.apply(1) })
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun a_file_added_with_intent_is_never_lost() = runTest {
        // git add -N, then a change elsewhere: git refuses to stash, and leaves everything as it was.
        val (ours, theirs) = twins { at ->
            at.write("new.txt", "new\n")
            git(at, "add", "-N", "new.txt")
            at.write("g.txt", "g changed\n")
        }
        val (code, _) = run(theirs, "stash")
        assertTrue(code != 0, "git refuses")
        assertFailsWith<GitException> { kgit(ours) { it.stash.push(person = person) } }
        assertEquals("new\n", File(ours, "new.txt").readText())
        same(ours, theirs)
    }
}
