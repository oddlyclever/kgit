package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * The reflog entries a switch leaves, against git making the same switches in a copy of the same repository at the same
 * times: `HEAD`'s and a new branch's, line for line, and `@{-1}` and `git checkout -` going back to the same place.
 */
class CheckoutReflogByGitTest {
    private val root = Files.createTempDirectory("kgit-checkout-reflog").toRealPath().toFile()
    private var clock = 1_700_700_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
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

    /** Two copies of a repository with branches, a tag and a remote branch no local one follows yet. */
    private fun twins(): Pair<File, File> {
        val made = listOf("git", "kgit").map { side ->
            clock = 1_700_700_000L
            val at = File(root, side).also { it.mkdirs() }
            git(at, "init", "-q", "-b", "main")
            File(at, "a.txt").writeText("a\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "one")
            clock += 60
            File(at, "a.txt").writeText("b\n")
            git(at, "commit", "-q", "-am", "two")
            git(at, "branch", "side", "HEAD~1")
            git(at, "tag", "-a", "v1", "-m", "first", "HEAD~1")
            git(at, "update-ref", "refs/remotes/origin/topic", "HEAD~1")
            git(at, "config", "remote.origin.url", "https://example.com/acme/notes.git")
            git(at, "config", "remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*")
            at
        }
        return made[0] to made[1]
    }

    private val switches = listOf("side", "v1", "main", "main", "topic", "main~1", "side")

    @Test
    fun switchesAreRecordedAsGitRecordsThem() = runTest {
        val (theirs, ours) = twins()
        val repository = Repository.open(ours.path)
        try {
            for (target in switches) {
                clock += 60
                git(theirs, "checkout", "-q", target)
                repository.checkout.switchTo(target, person = person)
            }
            assertEquals(File(theirs, ".git/logs/HEAD").readText(), File(ours, ".git/logs/HEAD").readText())
            assertEquals(File(theirs, ".git/logs/refs/heads/topic").readText(), File(ours, ".git/logs/refs/heads/topic").readText())
            assertEquals(git(theirs, "rev-parse", "@{-1}"), repository.resolve("@{-1}").toString())
            assertEquals(git(theirs, "rev-parse", "@{-3}"), repository.resolve("@{-3}").toString())
        } finally {
            repository.close()
        }
        git(ours, "checkout", "-q", "-")
        git(theirs, "checkout", "-q", "-")
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
    }

    @Test
    fun theConfiguredIdentityIsRecordedWhenNoneIsGiven() = runTest {
        val (_, ours) = twins()
        git(ours, "config", "user.name", "Configured Person")
        git(ours, "config", "user.email", "configured@example.com")
        val before = File(ours, ".git/logs/HEAD").readLines().size
        val repository = Repository.open(ours.path)
        try {
            repository.checkout.switchTo("side")
        } finally {
            repository.close()
        }
        val line = File(ours, ".git/logs/HEAD").readLines().drop(before).single()
        assertTrue(line.contains(" Configured Person <configured@example.com> "), line)
        assertTrue(line.endsWith("\tcheckout: moving from main to side"), line)
        assertEquals("main", git(ours, "rev-parse", "--abbrev-ref", "@{-1}"))
    }

    @Test
    fun withNoIdentityTheSwitchIsMadeAndNothingRecorded() = runTest {
        val (_, ours) = twins()
        val before = File(ours, ".git/logs/HEAD").readText()
        val repository = Repository.open(ours.path)
        try {
            val head = repository.checkout.switchTo("side")
            assertEquals("refs/heads/side", (head as Head.Branch).name)
        } finally {
            repository.close()
        }
        assertEquals(before, File(ours, ".git/logs/HEAD").readText())
    }
}
