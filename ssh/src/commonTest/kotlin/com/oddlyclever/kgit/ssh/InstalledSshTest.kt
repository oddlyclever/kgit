package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSshRequest
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Push
import com.oddlyclever.kgit.PushStatus
import com.oddlyclever.kgit.Repository
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** kgit through the `ssh` installed here, to a real `sshd`; see [TestServer]. Every test sees that no program is left. */
class InstalledSshTest {
    private val watched = Watched()
    private val person = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_700_000_000), 0)

    private fun tested(check: suspend CoroutineScope.(server: TestServer, ssh: InstalledSsh) -> Unit) = runTest(timeout = 3.minutes) {
        val server = testServer() ?: return@runTest println("Passed over: KGIT_SSH_TEST names no server")
        // In real time, not the test's own.
        withContext(Dispatchers.Default) { check(server, InstalledSsh(null, listOf("-F", server.settings), watched)) }
        watched.assertNoneLeft()
    }

    private suspend fun cloned(url: String, ssh: InstalledSsh, storage: MemoryStorage = MemoryStorage()): Repository =
        Repository.clone(url, "/clone", network(ssh), storage, CloneOptions(checkout = true))

    private suspend fun Repository.text(name: String): String = files.read(resolve("HEAD"), name).bytes.decodeToString()

    /** Clones from [host], pushes a branch from there, and fetches it into another clone. */
    private suspend fun everything(host: String, server: TestServer, ssh: InstalledSsh) {
        val url = "$host:${server.repositories}/notes.git"
        val theirs = cloned(url, ssh)
        val storage = MemoryStorage()
        val ours = cloned(url, ssh, storage)
        assertEquals("note 3\n", ours.text("note3.txt"))
        // Larger than a pipe or a socket holds.
        val large = Random(1).nextBytes(3 * 1024 * 1024)
        storage.put("/clone/large.bin", large)
        ours.index.stage("large.bin")
        val commit = ours.commits.create("From $host", person, person).id
        val branch = "from-$host-${Random.nextLong().toULong().toString(36)}"
        assertEquals(PushStatus.Created, ours.push(Push("main", "refs/heads/$branch")).references.single().status, host)
        theirs.fetch()
        assertEquals(commit, theirs.resolve("origin/$branch"), host)
        assertTrue(large.contentEquals(theirs.files.read(commit, "large.bin").bytes), host)
        ours.close()
        theirs.close()
    }

    @Test
    fun clones_pushes_and_fetches() = tested { server, ssh -> everything("known", server, ssh) }

    @Test
    fun a_server_that_offers_no_newer_protocol() = tested { server, ssh -> everything("old", server, ssh) }

    /** Its error stream says more than a pipe holds before git's command starts. */
    @Test
    fun a_server_that_says_a_lot() = tested { server, ssh -> everything("loud", server, ssh) }

    /** The settings have `ssh` start a program of its own, which ends with it. */
    @Test
    fun a_host_reached_through_another() = tested { server, ssh -> everything("far", server, ssh) }

    /** Its key has a passphrase. Windows has one agent for the whole account, which a test should not add a key to. */
    @Test
    fun a_key_an_agent_holds() = tested { server, ssh -> everything(if (watched.isWindows) "known" else "agent", server, ssh) }

    @Test
    fun a_path_a_shell_would_run() = tested { server, ssh ->
        cloned("ssh://known${server.repositories}/it's%20\$(a)%20note.git", ssh).run {
            assertEquals("note 1\n", text("note1.txt"))
            close()
        }
    }

    @Test
    fun many_at_once() = tested { server, ssh ->
        List(24) { async { cloned("known:${server.repositories}/notes.git", ssh).run { text("note1.txt").also { close() } } } }.awaitAll()
            .forEach { assertEquals("note 1\n", it) }
        watched.assertNoneLeft(24)
    }

    /** With the person's own settings, keys and known hosts, and only when KGIT_SSH_URL names a repository of theirs to read. */
    @Test
    fun the_persons_own() = runTest(timeout = 1.minutes) {
        val url = watched.variable("KGIT_SSH_URL") ?: return@runTest
        withContext(Dispatchers.Default) {
            val repository = Repository.clone(url, "/clone", network(InstalledSsh(null, emptyList(), watched)), MemoryStorage())
            println("Cloned ${repository.resolve("HEAD")} from $url")
            repository.close()
        }
        watched.assertNoneLeft()
    }

    private suspend fun failure(host: String, server: TestServer, ssh: InstalledSsh): GitException {
        val since = TimeSource.Monotonic.markNow()
        return assertFailsWith<GitException>(host) { cloned("$host:${server.repositories}/notes.git", ssh) }.also {
            assertTrue(since.elapsedNow() < 20.seconds, "$host took ${since.elapsedNow()}")
            assertContains(it.message!!, host)
        }
    }

    private fun stopsAt(host: String, problem: SshProblem, failure: GitFailure) = tested { server, ssh ->
        val thrown = failure(host, server, ssh)
        assertEquals(failure, thrown.failure, thrown.message)
        assertEquals(problem, (thrown.cause as? SshException)?.problem, thrown.message)
    }

    @Test
    fun a_host_not_known() = stopsAt("unknown", SshProblem.UnknownHost, GitFailure.Refused)

    @Test
    fun a_host_key_that_changed() = stopsAt("changed", SshProblem.ChangedHostKey, GitFailure.Refused)

    @Test
    fun a_key_the_server_does_not_know() = stopsAt("stranger", SshProblem.RefusedKey, GitFailure.Credentials)

    @Test
    fun a_key_whose_passphrase_nobody_gives() = stopsAt("locked", SshProblem.RefusedKey, GitFailure.Credentials)

    @Test
    fun a_host_that_is_not_there() = tested { server, ssh ->
        val thrown = failure("nobody", server, ssh)
        assertEquals(GitFailure.Network, thrown.failure)
        assertContains(thrown.message!!, "port 1")
    }

    @Test
    fun a_command_the_server_ends() = tested { server, ssh ->
        val thrown = failure("failing", server, ssh)
        assertEquals(GitFailure.Refused, thrown.failure)
        assertContains(thrown.message!!, "it is closed today")
    }

    @Test
    fun a_repository_that_is_not_there() = tested { server, ssh ->
        val thrown = assertFailsWith<GitException> { cloned("known:${server.repositories}/none.git", ssh) }
        assertEquals(GitFailure.Refused, thrown.failure)
        assertContains(thrown.message!!, "does not appear to be a git repository")
    }

    /** The server never answers. */
    @Test
    fun cancelled() = tested { server, ssh ->
        val since = TimeSource.Monotonic.markNow()
        assertFailsWith<TimeoutCancellationException> { withTimeout(2.seconds) { cloned("silent:${server.repositories}/notes.git", ssh) } }
        assertTrue(since.elapsedNow() < 6.seconds, "Cancelling took ${since.elapsedNow()}")
    }

    @Test
    fun no_program() = runTest {
        for (ssh in listOf(InstalledSsh(if (desktop().isWindows) "C:\\none\\ssh.exe" else "/none/ssh"), InstalledSsh("ssh"))) {
            val thrown = assertFailsWith<GitException> { cloned("known:/notes.git", ssh) }
            assertEquals(GitFailure.Unsupported, thrown.failure)
            assertEquals(SshProblem.NoProgram, (thrown.cause as SshException).problem)
        }
    }

    private val request = GitSshRequest("host", null, null, "command", emptyMap())

    /** This process's own, what is asked for set in it, and without what makes Windows' ssh hang. */
    @Test
    fun the_environment_it_is_given() = runTest(timeout = 1.minutes) {
        withContext(Dispatchers.Default) {
            val shell = if (watched.isWindows) watched.variable("SystemRoot") + "\\System32\\cmd.exe" else "/bin/sh"
            val before = if (watched.isWindows) listOf("/c", "set", "&", "rem") else listOf("-c", "env")
            val connection = InstalledSsh(shell, before, watched).connect(GitSshRequest("host", null, null, "command", mapOf("GIT_PROTOCOL" to "version=2")))
            val bytes = ByteArray(1024)
            var said = ByteArray(0)
            while (true) said += bytes.copyOf(connection.read(bytes, 0, bytes.size).takeIf { it >= 0 } ?: break)
            connection.close()
            val lines = said.decodeToString().lines().map(String::trim)
            assertEquals(1, lines.count { it.startsWith("GIT_PROTOCOL=") })
            assertContains(lines, "GIT_PROTOCOL=version=2")
            assertTrue(lines.any { it.equals("PATH=${watched.variable("PATH")}", ignoreCase = true) }, "$lines")
            assertTrue(lines.none { isLeftByWindowsSsh(it.substringBefore('=')) })
        }
        watched.assertNoneLeft()
    }

    /** A program that ends at once, or [stays], and leaves another holding its streams open. */
    private fun leaving(stays: Boolean): InstalledSsh = if (watched.isWindows) {
        val shell = watched.variable("SystemRoot") + "\\System32\\cmd.exe"
        InstalledSsh(shell, listOf("/c") + (if (stays) emptyList() else listOf("start", "/b")) + listOf("ping", "-n", "15", "127.0.0.1", "&", "rem"), watched)
    } else {
        InstalledSsh("/bin/sh", listOf("-c", if (stays) "sleep 15; :" else "sleep 15 & exit 0"), watched)
    }

    @Test
    fun something_it_started_holds_its_streams() = runTest(timeout = 1.minutes) {
        withContext(Dispatchers.Default) {
            val since = TimeSource.Monotonic.markNow()
            val connection = leaving(stays = false).connect(request)
            assertEquals(0, connection.end().status)
            connection.close()
            assertTrue(since.elapsedNow() < 8.seconds, "It took ${since.elapsedNow()}")
        }
        watched.assertNoneLeft()
    }

    /** More than its input holds, to a program that reads none of it. */
    @Test
    fun a_write_that_is_never_read() = runTest(timeout = 1.minutes) {
        withContext(Dispatchers.Default) {
            val since = TimeSource.Monotonic.markNow()
            val connection = leaving(stays = true).connect(request)
            val bytes = ByteArray(4 * 1024 * 1024)
            assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { connection.write(bytes, 0, bytes.size) } }
            connection.close()
            assertTrue(since.elapsedNow() < 8.seconds, "It took ${since.elapsedNow()}")
        }
        watched.assertNoneLeft()
    }
}
