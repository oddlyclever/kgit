package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Linked worktrees against git: kgit and git each doing the same in a copy of the same repository leave the same entries,
 * files and reflogs; each lists, opens and removes what the other added; and both refuse the same things.
 */
class WorktreeByGitTest {
    private val root = Files.createTempDirectory("kgit-worktrees").toRealPath().toFile()
    private val clock = 1_701_000_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock +0000"
            environment()["GIT_COMMITTER_DATE"] = "$clock +0000"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trimEnd()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), 0)

    /** A repository with files in directories, a second branch and a remote branch, in [side]/main. */
    private fun repository(side: String): File {
        val at = File(root, "$side/main").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        for (path in listOf("top.txt", "a/1.txt", "a/b/2.txt", "c/3.txt")) at.write(path, "$path\n")
        at.write(".gitignore", "*.log\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        git(at, "branch", "other")
        git(at, "config", "remote.origin.url", "https://example.com/acme.git")
        git(at, "config", "remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*")
        git(at, "update-ref", "refs/remotes/origin/far", "HEAD")
        return at
    }

    /** Both sides, each at its main working tree. */
    private fun twins(): Pair<File, File> = repository("git") to repository("kgit")

    /** Every file in the working tree but git's own, by path. */
    private fun files(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile && it.name != ".git" }
        .associate { it.relativeTo(at).path to it.readText() }

    /** Everything in each worktree entry, its paths made the same for both sides. */
    private fun entries(main: File): Map<String, String> {
        val side = main.parentFile.path
        return File(main, ".git/worktrees").walkTopDown().filter { it.isFile && it.name != "index" }
            .associate { it.relativeTo(main).path to it.readText().replace(side, "<side>") }
    }

    /** `git worktree list --porcelain`, its paths made the same for both sides. */
    private fun listed(main: File): String = git(main, "worktree", "list", "--porcelain").replace(main.parentFile.path, "<side>")

    @Test
    fun worktrees_added_as_git_adds_them() = runTest {
        val (g, k) = twins()
        val repository = Repository.open(k.path)
        val cases = listOf(
            listOf("-b", "task", "../task") to suspend { repository.worktrees.add("../task", newBranch = "task", person = committer) },
            listOf("../other") to suspend { repository.worktrees.add("../other", person = committer) },
            listOf("../fresh") to suspend { repository.worktrees.add("../fresh", person = committer) },
            listOf("--detach", "../loose", "main") to suspend { repository.worktrees.add("../loose", commitish = "main", detach = true, person = committer) },
            listOf("../far-away", "far") to suspend { repository.worktrees.add("../far-away", commitish = "far", person = committer) },
            listOf("--lock", "--reason", "on a stick", "../locked") to suspend { repository.worktrees.add("../locked", lock = "on a stick", person = committer) },
            listOf("--detach", "../sub/task") to suspend { repository.worktrees.add("../sub/task", detach = true, person = committer) },
            listOf("--detach", "../my tree") to suspend { repository.worktrees.add("../my tree", detach = true, person = committer) },
            listOf("--detach", "../.hidden") to suspend { repository.worktrees.add("../.hidden", detach = true, person = committer) },
            listOf("--detach", "../x.lock") to suspend { repository.worktrees.add("../x.lock", detach = true, person = committer) },
        )
        for ((arguments, add) in cases) {
            git(g, "worktree", "add", "-q", *arguments.toTypedArray())
            add()
        }
        assertEquals(listed(g), listed(k))
        assertEquals(entries(g), entries(k))
        assertEquals(git(g, "config", "--list", "--local"), git(k, "config", "--list", "--local"))
        for (name in listOf("task", "other", "fresh", "loose", "far-away", "locked", "sub/task", "my tree", ".hidden", "x.lock")) {
            val there = File(k.parentFile, name)
            assertEquals(files(File(g.parentFile, name)), files(there), name)
            assertEquals("", git(there, "status", "--porcelain"), name)
            assertEquals(File(g.parentFile, "$name/.git").readText().replace(g.parentFile.path, "<side>"), File(there, ".git").readText().replace(k.parentFile.path, "<side>"))
        }
        // git works in one kgit added.
        val task = File(k.parentFile, "task")
        task.write("a/new.txt", "new\n")
        git(task, "add", "-A")
        git(task, "commit", "-q", "-m", "in the worktree")
        assertEquals(git(task, "rev-parse", "HEAD"), git(k, "rev-parse", "task"))
    }

    @Test
    fun relative_paths_as_git_writes_them() = runTest {
        val (g, k) = twins()
        for (at in listOf(g, k)) git(at, "config", "worktree.useRelativePaths", "true")
        git(g, "worktree", "add", "-q", "-b", "task", "../task")
        Repository.open(k.path).worktrees.add("../task", newBranch = "task", person = committer)
        assertEquals(entries(g), entries(k))
        assertEquals(File(g.parentFile, "task/.git").readText(), File(k.parentFile, "task/.git").readText())
        assertEquals(git(g, "config", "--list", "--local"), git(k, "config", "--list", "--local"))
        assertEquals("", git(File(k.parentFile, "task"), "status", "--porcelain"))
    }

    @Test
    fun a_sparse_checkout_carried_to_the_new_worktree() = runTest {
        val (g, k) = twins()
        for (at in listOf(g, k)) git(at, "sparse-checkout", "set", "a/b")
        git(g, "worktree", "add", "-q", "-b", "task", "../task")
        Repository.open(k.path).worktrees.add("../task", newBranch = "task", person = committer)
        assertEquals(entries(g), entries(k))
        assertEquals(files(File(g.parentFile, "task")), files(File(k.parentFile, "task")))
        assertEquals(git(File(g.parentFile, "task"), "ls-files", "-t"), git(File(k.parentFile, "task"), "ls-files", "-t"))
    }

    @Test
    fun kgit_works_with_worktrees_git_added() = runTest {
        val k = repository("kgit")
        git(k, "worktree", "add", "-q", "-b", "task", "../task")
        git(k, "worktree", "add", "-q", "--detach", "../loose")
        git(k, "worktree", "lock", "--reason", "busy", "../loose")
        val repository = Repository.open(k.path)
        val all = repository.worktrees.list()
        assertEquals(listOf(k.path, File(k.parentFile, "loose").path, File(k.parentFile, "task").path), all.map { it.path })
        assertEquals("refs/heads/task", (all[2].head as Head.Branch).name)
        assertTrue(all[1].head is Head.Detached)
        assertEquals("busy", all[1].lockReason)

        val task = Repository.open(File(k.parentFile, "task").path)
        File(k.parentFile, "task").write("a/new.txt", "new\n")
        task.index.stage("a/new.txt")
        val made = task.commits.create("in the worktree", committer, committer).id
        assertEquals(made.toString(), git(k, "rev-parse", "task"))

        repository.worktrees.unlock("loose")
        repository.worktrees.remove(File(k.parentFile, "loose").path)
        repository.worktrees.remove(File(k.parentFile, "task").path)
        assertEquals("worktree ${k.path}\nHEAD ${git(k, "rev-parse", "HEAD")}\nbranch refs/heads/main", git(k, "worktree", "list", "--porcelain"))
        assertEquals(made.toString(), git(k, "rev-parse", "task"))
        assertFalse(File(k, ".git/worktrees").exists())
    }

    @Test
    fun refusing_what_git_refuses() = runTest {
        val (g, k) = twins()
        val repository = Repository.open(k.path)
        for (at in listOf(g, k)) File(at.parentFile, "full").also { it.mkdirs() }.write("x.txt", "x\n")
        for (at in listOf(g, k)) File(at.parentFile, "empty").mkdirs()

        // A path with something in it, even with force; an empty folder is fine.
        assertTrue(run(g, "worktree", "add", "-f", "../full").first != 0)
        assertFailsWith<GitException> { repository.worktrees.add("../full", force = true) }
        git(g, "worktree", "add", "-q", "../empty", "other")
        repository.worktrees.add("../empty", commitish = "other", person = committer)

        // A branch checked out elsewhere, unless forced: main's own, and the one just checked out.
        for (branch in listOf("main", "other")) {
            assertTrue(run(g, "worktree", "add", "../again-$branch", branch).first != 0)
            val refused = assertFailsWith<GitException> { repository.worktrees.add("../again-$branch", commitish = branch) }
            assertEquals(GitFailure.Refused, refused.failure)
            assertFalse(File(k.parentFile, "again-$branch").exists())
        }
        git(g, "worktree", "add", "-q", "-f", "../again-other", "other")
        repository.worktrees.add("../again-other", commitish = "other", force = true, person = committer)
        // A new branch that is there already.
        assertTrue(run(g, "worktree", "add", "-b", "other", "../dup").first != 0)
        assertFailsWith<GitException> { repository.worktrees.add("../dup", newBranch = "other") }
        assertEquals(listed(g), listed(k))

        // A path registered to a worktree whose folder is gone, unless forced.
        for (at in listOf(g, k)) File(at.parentFile, "empty").deleteRecursively()
        assertTrue(run(g, "worktree", "add", "--detach", "../empty").first != 0)
        assertFailsWith<GitException> { repository.worktrees.add("../empty", detach = true) }
        git(g, "worktree", "add", "-q", "-f", "--detach", "../empty")
        repository.worktrees.add("../empty", detach = true, force = true, person = committer)
        assertEquals(listed(g), listed(k))
    }

    /** [path]'s reflog under [main]'s `.git`, the times taken out, since kgit records the time it ran. */
    private fun reflog(main: File, path: String): String = File(main, ".git/$path").readText().replace(Regex("""> \d+ [+-]\d{4}"""), "> <time>")

    @Test
    fun branches_other_worktrees_use_as_git_treats_them() = runTest {
        val (g, k) = twins()
        for (at in listOf(g, k)) {
            git(at, "config", "user.name", "C. Committer")
            git(at, "config", "user.email", "committer@example.com")
            git(at, "worktree", "add", "-q", "-b", "task", "../task")
            git(at, "worktree", "add", "-q", "--detach", "../rebasing")
            // A rebase of other stopped in that worktree, as git leaves one.
            val state = File(at, ".git/worktrees/rebasing/rebase-merge").also { it.mkdirs() }
            state.write("head-name", "refs/heads/other\n")
            state.write("onto", git(at, "rev-parse", "HEAD") + "\n")
            state.write("orig-head", git(at, "rev-parse", "other") + "\n")
            state.write("interactive", "")
        }
        val repository = Repository.open(k.path)
        val inTask = Repository.open(File(k.parentFile, "task").path)
        val start = git(k, "rev-parse", "HEAD")

        // Deleting or forcing a branch another worktree has checked out, or is rebasing, even with force.
        for (branch in listOf("task", "other")) {
            assertTrue(run(g, "branch", "-d", branch).first != 0)
            assertTrue(run(g, "branch", "-D", branch).first != 0)
            assertTrue(run(g, "branch", "-f", branch, "HEAD").first != 0)
            for (force in listOf(false, true)) {
                assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.branches.delete(branch, force) }.failure)
            }
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.branches.create(branch, ObjectId.parse(start), force = true) }.failure)
        }
        // The main worktree's branch, from the linked one.
        assertTrue(run(File(g.parentFile, "task"), "branch", "-f", "main", "HEAD").first != 0)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { inTask.branches.create("main", ObjectId.parse(start), force = true) }.failure)
        assertTrue(run(File(g.parentFile, "task"), "branch", "-D", "main").first != 0)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { inTask.branches.delete("main", force = true) }.failure)
        // Renaming one being rebased, or onto one checked out elsewhere.
        assertTrue(run(g, "branch", "-m", "other", "elsewhere").first != 0)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.branches.rename("other", "elsewhere") }.failure)
        git(g, "branch", "spare")
        repository.branches.create("spare")
        assertTrue(run(g, "branch", "-M", "spare", "task").first != 0)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.branches.rename("spare", "task", force = true) }.failure)
        assertEquals(git(g, "for-each-ref"), git(k, "for-each-ref"))

        // Renaming another worktree's branch moves its HEAD, and the main one's from a linked worktree.
        git(g, "branch", "-m", "task", "done")
        repository.branches.rename("task", "done")
        git(File(g.parentFile, "task"), "branch", "-m", "main", "trunk")
        inTask.branches.rename("main", "trunk")
        assertEquals(git(g, "for-each-ref"), git(k, "for-each-ref"))
        assertEquals(listed(g), listed(k))
        for (log in listOf("worktrees/task/logs/HEAD", "logs/HEAD", "logs/refs/heads/done", "logs/refs/heads/trunk")) {
            assertEquals(reflog(g, log), reflog(k, log), log)
        }
        assertEquals("ref: refs/heads/done", File(k, ".git/worktrees/task/HEAD").readText().trim())
        assertEquals("ref: refs/heads/trunk", File(k, ".git/HEAD").readText().trim())
    }

    @Test
    fun removing_and_pruning_as_git_does() = runTest {
        val (g, k) = twins()
        val repository = Repository.open(k.path)
        for (name in listOf("changed", "untracked", "ignored", "locked", "gone", "gone-locked", "clean")) {
            git(g, "worktree", "add", "-q", "-b", name, "../$name")
            repository.worktrees.add("../$name", newBranch = name, person = committer)
        }
        for (at in listOf(g, k)) {
            File(at.parentFile, "changed").write("top.txt", "changed\n")
            File(at.parentFile, "untracked").write("new.txt", "new\n")
            File(at.parentFile, "ignored").write("build.log", "ignored\n")
            File(at.parentFile, "gone").deleteRecursively()
            File(at.parentFile, "gone-locked").deleteRecursively()
        }
        git(g, "worktree", "lock", "--reason", "busy", "../locked")
        repository.worktrees.lock("../locked", "busy")
        git(g, "worktree", "lock", "../gone-locked")
        repository.worktrees.lock("gone-locked")
        assertEquals(listed(g), listed(k))

        for (name in listOf("changed", "untracked")) {
            assertTrue(run(g, "worktree", "remove", "../$name").first != 0)
            val refused = assertFailsWith<GitException> { repository.worktrees.remove("../$name") }
            assertEquals(GitFailure.Conflict, refused.failure)
        }
        assertTrue(run(g, "worktree", "remove", "-f", "../locked").first != 0)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.worktrees.remove("../locked", discardChanges = true) }.failure)
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.worktrees.remove(k.path) }.failure)

        git(g, "worktree", "remove", "../ignored")
        repository.worktrees.remove("../ignored")
        git(g, "worktree", "remove", "../clean")
        repository.worktrees.remove("../clean")
        git(g, "worktree", "remove", "-f", "../changed")
        repository.worktrees.remove("../changed", discardChanges = true)
        git(g, "worktree", "remove", "-f", "-f", "../locked")
        repository.worktrees.remove("../locked", evenIfLocked = true)
        assertEquals(listed(g), listed(k))

        git(g, "worktree", "prune")
        assertEquals(listOf("gone"), repository.worktrees.prune())
        assertEquals(listed(g), listed(k))
        assertEquals(entries(g), entries(k))
        // Every branch is still there.
        assertEquals(git(g, "branch", "--format=%(refname)"), git(k, "branch", "--format=%(refname)"))
        assertEquals("", git(k, "worktree", "prune", "-n", "-v"))
    }
}
