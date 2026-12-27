package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Pulls
import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Pulling from git's own server, and against `git pull` pulling the same branch into a clone of the same repository,
 * with the same commit made in each first: the same merge commit, the same conflicts, the same reflogs.
 */
class PullByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val pulls = Pulls(served)
    private val directory = Files.createTempDirectory("kgit-pulls").toRealPath().toFile()
    private val storage = diskStorage()
    private val time = 1_700_300_000L

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, check: Boolean = true): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "C. Committer"
            environment()["GIT_AUTHOR_EMAIL"] = "committer@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$time +0000"
            environment()["GIT_COMMITTER_DATE"] = "$time +0000"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        if (check) check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" } else process.waitFor()
        return output.trim()
    }

    private fun run(check: suspend (String) -> Unit) = runTest(timeout = 5.minutes) { check(directory.path + "/clones") }

    @Test
    fun forward_and_merged() = run { path ->
        pulls.forwardAndMerged(storage, path)
        for (clone in File(path).listFiles()!!) git(clone, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun into_a_conflict() = run { path ->
        pulls.conflicted(storage, path)
        assertEquals("", git(File(path), "status", "--porcelain"))
    }

    /** kgit and git each clone a copy, make the same commit, and pull after the server moved on. */
    private suspend fun twins(file: String, text: String, check: (File, File) -> Unit) {
        val copy = served.copy("history.git")
        val url = served.url("git", copy)
        val ours = File(directory, "kgit-$file")
        val theirs = File(directory, "git-$file")
        val me = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(time))
        val repository = Repository.clone(url, ours.path, served.network(), storage, CloneOptions(checkout = true))
        git(directory, "clone", "-q", url, theirs.name)
        git(theirs, "config", "user.name", "C. Committer")
        git(theirs, "config", "user.email", "committer@example.com")
        git(ours, "config", "user.name", "C. Committer")
        git(ours, "config", "user.email", "committer@example.com")
        for (at in listOf(ours, theirs)) File(at, file).writeText(text)
        repository.index.stage(file)
        repository.commits.create("Mine", author = me)
        git(theirs, "add", file)
        git(theirs, "commit", "-q", "-m", "Mine")
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        served.change(copy, 1)
        repository.pull(options = MergeOptions(committer = me))
        repository.close()
        git(theirs, "pull", "-q", "--no-rebase", "--no-edit", check = false)
        check(ours, theirs)
    }

    private fun files(at: File) = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }.associate { it.relativeTo(at).path to it.readText() }

    @Test
    fun a_merge_commit_as_git_pull_makes_it() = runTest(timeout = 5.minutes) {
        twins("mine.txt", "mine\n") { ours, theirs ->
            assertEquals(git(theirs, "cat-file", "-p", "HEAD"), git(ours, "cat-file", "-p", "HEAD"))
            // git's reflog line names the options it was run with; kgit's is a plain `git pull`'s.
            assertEquals(git(theirs, "reflog", "-2", "--format=%H %gs", "main").replace("pull -q --no-rebase --no-edit:", "pull:"), git(ours, "reflog", "-2", "--format=%H %gs", "main"))
            assertEquals(files(theirs), files(ours))
            git(ours, "fsck", "--strict", "--no-dangling")
        }
    }

    @Test
    fun a_conflict_as_git_pull_leaves_it() = runTest(timeout = 5.minutes) {
        twins("new.txt", "mine\n") { ours, theirs ->
            assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
            assertEquals(files(theirs), files(ours))
            assertEquals(File(theirs, ".git/MERGE_HEAD").readText(), File(ours, ".git/MERGE_HEAD").readText())
            assertEquals(File(theirs, ".git/MERGE_MSG").readText(), File(ours, ".git/MERGE_MSG").readText())
            assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
        }
    }

    /** As [twins], but pulling with [rebase], or with `pull.rebase` set when [configured]. */
    private suspend fun rebasingTwins(rebase: PullRebase?, configured: Boolean, check: (File, File) -> Unit) {
        val copy = served.copy("history.git")
        val url = served.url("git", copy)
        val ours = File(directory, "kgit-rebase-$configured")
        val theirs = File(directory, "git-rebase-$configured")
        val me = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(time))
        val repository = Repository.clone(url, ours.path, served.network(), storage, CloneOptions(checkout = true, person = me))
        git(directory, "clone", "-q", url, theirs.name)
        for (at in listOf(ours, theirs)) {
            git(at, "config", "user.name", "C. Committer")
            git(at, "config", "user.email", "committer@example.com")
            if (configured) git(at, "config", "pull.rebase", "true")
            File(at, "mine.txt").writeText("mine\n")
        }
        repository.index.stage("mine.txt")
        repository.commits.create("Mine", author = me)
        git(theirs, "add", "mine.txt")
        git(theirs, "commit", "-q", "-m", "Mine")
        served.change(copy, 1)
        val result = repository.pull(options = MergeOptions(committer = me), rebase = rebase)
        repository.close()
        assertIs<RebaseResult.Finished>(result.rebase, "$result")
        if (configured) git(theirs, "pull", "-q") else git(theirs, "pull", "-q", "--rebase")
        check(ours, theirs)
    }

    @Test
    fun a_rebase_as_git_pull_rebase_makes_it() = runTest(timeout = 5.minutes) {
        for ((rebase, configured) in listOf(PullRebase.Rebase to false, null to true)) {
            rebasingTwins(rebase, configured) { ours, theirs ->
                assertEquals(git(theirs, "log", "--format=%H %T %P %s", "-3"), git(ours, "log", "--format=%H %T %P %s", "-3"))
                // git's reflog lines name the options it was run with, the clone's own included.
                val gitLog = git(theirs, "reflog", "--format=%H %gs").replace("pull -q --rebase", "pull --rebase").replace("pull -q", "pull")
                assertEquals(gitLog, git(ours, "reflog", "--format=%H %gs"))
                assertEquals(git(theirs, "reflog", "show", "main", "--format=%H %gs").replace("pull -q --rebase", "pull --rebase").replace("pull -q", "pull"), git(ours, "reflog", "show", "main", "--format=%H %gs"))
                assertEquals(files(theirs), files(ours))
                git(ours, "fsck", "--strict", "--no-dangling")
            }
        }
    }
}
