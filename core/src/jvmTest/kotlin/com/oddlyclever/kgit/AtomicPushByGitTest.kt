package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.Repositories
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Atomic pushes and push options against git's own server, each beside git doing the same into another copy of the same
 * repository: what the server ends with, what it was told, and what each reference's outcome was.
 */
class AtomicPushByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val directory = Files.createTempDirectory("kgit-atomic").toRealPath().toFile()
    private val storage = diskStorage()

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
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
            environment()["GIT_AUTHOR_DATE"] = "@1700000000 +0000"
            environment()["GIT_COMMITTER_DATE"] = "@1700000000 +0000"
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

    private fun bare(name: String) = File(server.root, name)

    /** A copy of the served history, cloned by git into [name] with a new commit on main and a branch the hook refuses. */
    private fun twin(name: String, copy: String): File {
        val at = File(directory, name)
        git(directory, "clone", "-q", "${server.url}/git/$copy", at.path)
        File(at, "atomic.txt").writeText("one\n")
        git(at, "add", "atomic.txt")
        git(at, "commit", "-q", "-m", "for an atomic push")
        git(at, "branch", "refused-topic")
        return at
    }

    private fun serverRefs(copy: String) = git(bare(copy), "for-each-ref", "--format=%(refname) %(objectname)")

    private val runTimeout = 5.minutes

    @Test
    fun the_server_refusing_one_refuses_all() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        val theirs = server.copy("history.git")
        Repositories.hook(bare(ours))
        Repositories.hook(bare(theirs))
        val before = serverRefs(ours)
        twin("git", theirs)
        val (code, _) = run(File(directory, "git"), "push", "--atomic", "origin", "main", "refused-topic")
        check(code != 0)
        val path = twin("kgit", ours)
        val repository = Repository.open(path.path, storage, network = served.network())
        val result = repository.push(Push.branch("main"), Push.branch("refused-topic"), atomic = true)
        repository.close()
        assertEquals(listOf(PushStatus.RefusedByServer, PushStatus.RefusedByServer), result.references.map { it.status }, "$result")
        assertEquals(before, serverRefs(ours))
        assertEquals(serverRefs(theirs), serverRefs(ours))
    }

    @Test
    fun one_refused_here_sends_none() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        val before = serverRefs(ours)
        val path = twin("kgit", ours)
        // A tag the server has already, which moves only when forced, refused before anything is sent.
        git(path, "tag", "-f", "v1.0", "main")
        val repository = Repository.open(path.path, storage, network = served.network())
        val result = repository.push(Push.branch("main"), Push.tag("v1.0"), atomic = true)
        repository.close()
        assertEquals(listOf(PushStatus.AtomicPushFailed, PushStatus.AlreadyExists), result.references.map { it.status }, "$result")
        assertEquals("atomic push failed", result.references[0].reason)
        assertEquals(before, serverRefs(ours))
    }

    @Test
    fun without_atomic_the_rest_go() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        Repositories.hook(bare(ours))
        val path = twin("kgit", ours)
        val repository = Repository.open(path.path, storage, network = served.network())
        val result = repository.push(Push.branch("main"), Push.branch("refused-topic"))
        repository.close()
        assertEquals(listOf(PushStatus.FastForward, PushStatus.RefusedByServer), result.references.map { it.status })
    }

    /** A `pre-receive` hook that writes down the push options it was given, as a host reads them. */
    private fun recordOptions(copy: String): File {
        val seen = File(bare(copy), "options-seen")
        val hook = File(bare(copy), "hooks/pre-receive")
        hook.parentFile.mkdirs()
        hook.writeText(
            "#!/bin/sh\ni=0\n: > \"${seen.path}\"\nwhile [ \$i -lt \"\${GIT_PUSH_OPTION_COUNT:-0}\" ]; do\n" +
                "  eval \"echo \\\"\\\$GIT_PUSH_OPTION_\$i\\\"\" >> \"${seen.path}\"\n  i=\$((i + 1))\ndone\nexit 0\n",
        )
        check(hook.setExecutable(true))
        git(bare(copy), "config", "receive.advertisePushOptions", "true")
        return seen
    }

    @Test
    fun push_options_reach_the_server_as_gits_do() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        val theirs = server.copy("history.git")
        val oursSeen = recordOptions(ours)
        val theirsSeen = recordOptions(theirs)
        twin("git", theirs)
        git(File(directory, "git"), "push", "-q", "-o", "ci.skip", "-o", "merge_request.create", "origin", "main")
        val path = twin("kgit", ours)
        val repository = Repository.open(path.path, storage, network = served.network())
        val result = repository.push(Push.branch("main"), pushOptions = listOf("ci.skip", "merge_request.create"))
        repository.close()
        assertEquals(PushStatus.FastForward, result.references.single().status)
        assertEquals(theirsSeen.readText(), oursSeen.readText())
        assertEquals("ci.skip\nmerge_request.create\n", oursSeen.readText())
    }

    @Test
    fun push_options_from_the_configuration() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        val seen = recordOptions(ours)
        val path = twin("kgit", ours)
        // An empty value clears those before it, as git reads push.pushOption.
        git(path, "config", "--add", "push.pushOption", "dropped")
        git(path, "config", "--add", "push.pushOption", "")
        git(path, "config", "--add", "push.pushOption", "kept")
        val repository = Repository.open(path.path, storage, network = served.network())
        repository.push(Push.branch("main"))
        repository.close()
        assertEquals("kept\n", seen.readText())
    }

    @Test
    fun a_server_that_cannot_is_refused_before_anything_is_sent() = runTest(timeout = runTimeout) {
        val ours = server.copy("history.git")
        val before = serverRefs(ours)
        val path = twin("kgit", ours)
        val repository = Repository.open(path.path, storage, network = served.network())
        // git's server offers no push options unless told to.
        val options = assertFailsWith<GitException> { repository.push(Push.branch("main"), pushOptions = listOf("ci.skip")) }
        assertEquals(GitFailure.Unsupported, options.failure)
        git(bare(ours), "config", "receive.advertiseAtomic", "false")
        val atomic = assertFailsWith<GitException> { repository.push(Push.branch("main"), atomic = true) }
        assertEquals(GitFailure.Unsupported, atomic.failure)
        repository.close()
        assertEquals(before, serverRefs(ours))
        // git refuses both as well.
        twin("git", ours)
        check(run(File(directory, "git"), "push", "-o", "ci.skip", "origin", "main").first != 0)
        check(run(File(directory, "git"), "push", "--atomic", "origin", "main").first != 0)
        assertEquals(before, serverRefs(ours))
    }
}
