package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/** Committing, branches and tags, against git doing the same in a copy of the same repository, with the same people and times. */
class CommitByGitTest {
    private val root = Files.createTempDirectory("kgit-commit").toRealPath().toFile()
    private var clock = 1_700_100_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, time: Long = clock): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$time +0130"
            environment()["GIT_COMMITTER_DATE"] = "$time -0500"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trim()
    }

    private val author get() = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(clock), 90)
    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun twins(): Pair<File, File> {
        val ours = File(root, "ours")
        ours.mkdirs()
        git(ours, "init", "-q", "-b", "main")
        git(ours, "config", "user.name", "C. Committer")
        git(ours, "config", "user.email", "committer@example.com")
        val theirs = File(root, "theirs")
        ProcessBuilder("cp", "-a", ours.path, theirs.path).start().waitFor()
        return ours to theirs
    }

    private fun same(ours: File, theirs: File) {
        assertEquals(git(theirs, "cat-file", "-p", "HEAD"), git(ours, "cat-file", "-p", "HEAD"))
        assertEquals(git(theirs, "for-each-ref", "--format=%(refname) %(objectname)"), git(ours, "for-each-ref", "--format=%(refname) %(objectname)"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        assertEquals(git(theirs, "reflog", "--format=%H %gs"), git(ours, "reflog", "--format=%H %gs"))
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    private suspend fun kgit(at: File, block: suspend (Repository) -> Unit) = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    @Test
    fun commits_have_git_s_ids() = runTest {
        val (ours, theirs) = twins()
        for (at in listOf(ours, theirs)) {
            at.write("README.md", "# one\n")
            at.write("src/a.txt", "a\n")
            at.write("src/deep/b.txt", "b\n")
            at.write("src-x", "sorts after src/ in a tree\n")
            File(at, "run.sh").also { it.writeText("echo\n"); it.setExecutable(true) }
            Files.createSymbolicLink(File(at, "link").toPath(), File("README.md").toPath())
            git(at, "add", "-A")
        }
        kgit(ours) { it.commits.create("First\n\nWith a body.", author, committer) }
        git(theirs, "commit", "-q", "-m", "First\n\nWith a body.")
        same(ours, theirs)

        clock += 3600
        for (at in listOf(ours, theirs)) {
            at.write("src/a.txt", "a, changed\n")
            File(at, "src/deep/b.txt").delete()
            git(at, "add", "-A")
        }
        kgit(ours) { it.commits.create("Second", author, committer) }
        git(theirs, "commit", "-q", "-m", "Second")
        same(ours, theirs)

        clock += 3600
        kgit(ours) { it.commits.create("Second, amended", committer = committer, amend = true) }
        git(theirs, "commit", "-q", "--amend", "-m", "Second, amended")
        same(ours, theirs)

        // Nothing staged: refused, as git refuses it; unless asked.
        kgit(ours) { r -> assertEquals(GitFailure.Refused, assertFailsWith<GitException> { r.commits.create("Nothing", author) }.failure) }
        clock += 3600
        kgit(ours) { it.commits.create("Nothing, on purpose", author, committer, allowEmpty = true) }
        git(theirs, "commit", "-q", "--allow-empty", "-m", "Nothing, on purpose")
        same(ours, theirs)

        // Detached.
        for (at in listOf(ours, theirs)) git(at, "checkout", "-q", "--detach", "HEAD~1")
        clock += 3600
        for (at in listOf(ours, theirs)) {
            at.write("detached.txt", "d\n")
            git(at, "add", "detached.txt")
        }
        kgit(ours) { it.commits.create("Detached", author, committer) }
        git(theirs, "commit", "-q", "-m", "Detached")
        same(ours, theirs)
    }

    @Test
    fun branches_and_tags_as_git_makes_them() = runTest {
        val (ours, theirs) = twins()
        for (at in listOf(ours, theirs)) {
            at.write("a.txt", "a\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "One")
            git(at, "config", "branch.main.remote", "origin")
            git(at, "config", "branch.main.merge", "refs/heads/main")
        }
        val head = git(ours, "rev-parse", "HEAD")
        kgit(ours) { r ->
            r.branches.create("topic")
            r.branches.create("feature/x", ObjectId.parse(head))
            r.tags.create("light", ObjectId.parse(head))
            r.tags.create("v1.0", ObjectId.parse(head), "Version 1.0\n", committer)
        }
        git(theirs, "branch", "topic")
        git(theirs, "branch", "feature/x", head)
        git(theirs, "tag", "light", head)
        git(theirs, "tag", "-a", "v1.0", "-m", "Version 1.0", head)
        assertEquals(git(theirs, "for-each-ref", "--format=%(refname) %(objectname)"), git(ours, "for-each-ref", "--format=%(refname) %(objectname)"))
        assertEquals(git(theirs, "reflog", "show", "topic", "--format=%gs"), git(ours, "reflog", "show", "topic", "--format=%gs"))

        kgit(ours) { r ->
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { r.branches.create("topic") }.failure)
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { r.branches.delete("main") }.failure)
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { r.branches.create("bad..name") }.failure)
            r.branches.rename("main", "trunk")
            r.tags.delete("light")
        }
        git(theirs, "branch", "-m", "main", "trunk")
        git(theirs, "tag", "-d", "light")
        assertEquals(git(theirs, "for-each-ref", "--format=%(refname) %(objectname)"), git(ours, "for-each-ref", "--format=%(refname) %(objectname)"))
        assertEquals(git(theirs, "symbolic-ref", "HEAD"), git(ours, "symbolic-ref", "HEAD"))
        assertEquals(git(theirs, "config", "--get-regexp", "^branch\\."), git(ours, "config", "--get-regexp", "^branch\\."))

        // A branch with commits HEAD does not have is not deleted unless forced.
        for (at in listOf(ours, theirs)) {
            git(at, "checkout", "-q", "topic")
            at.write("b.txt", "b\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "On topic")
            git(at, "checkout", "-q", "trunk")
        }
        kgit(ours) { r ->
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { r.branches.delete("topic") }.failure)
            r.branches.delete("topic", force = true)
            r.branches.delete("feature/x")
        }
        git(theirs, "branch", "-D", "topic")
        git(theirs, "branch", "-d", "feature/x")
        assertEquals(git(theirs, "for-each-ref", "--format=%(refname) %(objectname)"), git(ours, "for-each-ref", "--format=%(refname) %(objectname)"))
        assertTrue(!File(ours, ".git/logs/refs/heads/topic").exists())
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun a_branch_moved_meanwhile_is_left_as_it_is() = runTest {
        val (ours, _) = twins()
        ours.write("a.txt", "a\n")
        git(ours, "add", "-A")
        git(ours, "commit", "-q", "-m", "One")
        val one = git(ours, "rev-parse", "HEAD")
        val updates = com.oddlyclever.kgit.internal.RefUpdates(diskStorage(), "${ours.path}/.git", "${ours.path}/.git", GitLimits(), true)
        // Expected at a commit it is no longer at.
        val stale = ObjectId.parse("1".repeat(40))
        assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { updates.update("refs/heads/main", stale, ObjectId.parse(one), null) }.failure)
        assertEquals(one, git(ours, "rev-parse", "main"))
        assertTrue(!File(ours, ".git/refs/heads/main.lock").exists())
    }
}
