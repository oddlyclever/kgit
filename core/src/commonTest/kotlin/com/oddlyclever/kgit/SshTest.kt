package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.internal.PacketWriter
import com.oddlyclever.kgit.internal.readWhole
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest

/** Over SSH, against a scripted server: what the provider is asked, and what each way it can end becomes. */
class SshTest {
    private val url = "git@example.com:acme/notes.git"
    private val pack = packed.files.single { it.first.endsWith(".pack") }.second!!
    private val main = "4e857257e06a85c14c5534b0e261706a9d3f3f91"
    private val client = HttpClient(MockEngine { error("Nothing here is asked over HTTP") })

    private fun packets(write: PacketWriter.() -> Unit) = PacketWriter().apply(write).bytes()

    private val newer = packets { for (line in listOf("version 2", "agent=git/2.50", "ls-refs=unborn", "fetch=shallow filter", "object-format=sha1")) line(line); flush() }
    private val listing = packets { line("$main HEAD symref-target:refs/heads/main"); line("$main refs/heads/main"); flush() }
    private val older = packets {
        data("$main HEAD\u0000multi_ack side-band-64k ofs-delta shallow filter symref=HEAD:refs/heads/main agent=git/2.50\n".encodeToByteArray())
        line("$main refs/heads/main")
        flush()
    }

    private fun banded(first: String) = packets {
        line(first)
        for (at in pack.indices step 1000) data(byteArrayOf(1) + pack.copyOfRange(at, minOf(at + 1000, pack.size)))
        flush()
    }

    /** Says [first], then answers each message that ends as git's do with the next of [answers], a few bytes at a time. */
    private inner class Scripted(first: ByteArray, private val answers: List<ByteArray>, private val end: GitSshEnd, private val endsAfter: Boolean = true) : GitSshConnection {
        private val said = Channel<ByteArray>(Channel.UNLIMITED).also { if (first.isNotEmpty()) it.trySend(first) }
        private var current = ByteArray(0)
        private var answered = 0
        var heard = ""
        var closed = 0

        init {
            if (answers.isEmpty() && endsAfter) said.close()
        }

        override suspend fun read(into: ByteArray, from: Int, to: Int): Int {
            if (current.isEmpty()) current = said.receiveCatching().getOrNull() ?: return -1
            val count = minOf(to - from, current.size, 700)
            current.copyInto(into, from, 0, count)
            current = current.copyOfRange(count, current.size)
            return count
        }

        override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
            check(closed == 0)
            heard += bytes.decodeToString(from, to)
            if (answered < answers.size && (heard.endsWith("0000") || heard.endsWith("done\n"))) {
                said.trySend(answers[answered++])
                if (answered == answers.size && endsAfter) said.close()
            }
        }

        override suspend fun end() = end

        override suspend fun close() {
            closed++
        }
    }

    private val asked = mutableListOf<GitSshRequest>()

    private fun network(connection: GitSshConnection) = GitNetwork(client, ssh = { asked += it; connection }) { error("No credentials are asked for over SSH") }

    private suspend fun refused(connection: GitSshConnection? = null, network: GitNetwork = network(connection!!), address: String = url): GitException {
        val storage = MemoryStorage()
        val thrown = assertFailsWith<GitException> { Repository.clone(address, "/clone", network, storage) }
        assertNull(storage.kind("/clone"), "A refused clone left something behind")
        if (connection is Scripted) assertEquals(1, connection.closed)
        return thrown
    }

    @Test
    fun a_clone_in_version_2() = runTest {
        val connection = Scripted(newer, listOf(listing, banded("packfile")), GitSshEnd(0, ""), endsAfter = false)
        val storage = MemoryStorage()
        val repository = Repository.clone(url, "/clone", network(connection), storage)
        assertEquals(main, repository.resolve("HEAD").toString())
        assertContains(storage.readWhole("/clone/.git/config", GitLimits())!!.decodeToString(), "url = $url\n")
        val request = asked.single()
        assertEquals("git|example.com|null", "${request.user}|${request.host}|${request.port}")
        assertEquals("git-upload-pack 'acme/notes.git'", request.command)
        assertEquals(mapOf("GIT_PROTOCOL" to "version=2"), request.environment)
        // One conversation, and the server told there is nothing more.
        assertTrue(connection.heard.endsWith("0009done\n" + "0000" + "0000"), connection.heard)
        assertEquals(1, connection.closed)
    }

    @Test
    fun a_clone_in_version_0() = runTest {
        val connection = Scripted(older, listOf(banded("NAK")), GitSshEnd(0, ""))
        val repository = Repository.clone("ssh://example.com:2222/~/notes.git", "/clone", network(connection), MemoryStorage())
        assertEquals(main, repository.resolve("origin/main").toString())
        assertEquals("null|example.com|2222", asked.single().let { "${it.user}|${it.host}|${it.port}" })
        assertEquals("git-upload-pack '~/notes.git'", asked.single().command)
        assertFalse("command=" in connection.heard)
        assertTrue(connection.heard.endsWith("0009done\n"), connection.heard)
    }

    @Test
    fun a_command_that_ends_says_why() = runTest {
        // The server's own refusal, as a host gives for a repository that is not there.
        refused(Scripted(ByteArray(0), emptyList(), GitSshEnd(1, "ERROR: Repository not found.\r\n\u001b[2Jfatal\u202e"))).let {
            assertEquals(GitFailure.Refused, it.failure)
            assertContains(it.message!!, "ERROR: Repository not found. [2Jfatal")
            assertFalse(it.message!!.any { c -> c.isISOControl() || c == '\u202e' })
        }
        // The connection's, and one with no status at all, cut off in the pack.
        assertEquals(GitFailure.Network, refused(Scripted(ByteArray(0), emptyList(), GitSshEnd(255, "Connection timed out"))).failure)
        val cut = banded("packfile").let { it.copyOf(it.size / 2) }
        assertEquals(GitFailure.Network, refused(Scripted(newer, listOf(listing, cut), GitSshEnd(null, ""))).failure)
        // Only the end of what it said is kept.
        refused(Scripted(ByteArray(0), emptyList(), GitSshEnd(128, "x".repeat(100_000) + " the reason"))).let {
            assertTrue(it.message!!.length < 1000)
            assertContains(it.message!!, "the reason")
        }
        // Something that is not git, which ended well.
        assertEquals(GitFailure.Damaged, refused(Scripted("Welcome!\n".encodeToByteArray(), emptyList(), GitSshEnd(0, ""))).failure)
    }

    @Test
    fun what_the_provider_throws() = runTest {
        val key = GitException(GitFailure.Credentials, "The key was refused")
        assertEquals("The key was refused", refused(network = GitNetwork(client, ssh = { throw key })).message)
        refused(network = GitNetwork(client, ssh = { throw IllegalStateException("no route") })).let {
            assertEquals(GitFailure.Network, it.failure)
            assertContains(it.message!!, "example.com could not be reached: no route")
        }
        // Its own reason, too, where the server has gone before it was written to.
        val gone = object : GitSshConnection {
            var first = true
            override suspend fun read(into: ByteArray, from: Int, to: Int): Int = if (first) newer.size.also { newer.copyInto(into, from); first = false } else -1
            override suspend fun write(bytes: ByteArray, from: Int, to: Int) = throw IllegalStateException("broken pipe")
            override suspend fun end() = GitSshEnd(128, "fatal: out of memory")
            override suspend fun close() {}
        }
        refused(gone).let {
            assertEquals(GitFailure.Refused, it.failure)
            assertContains(it.message!!, "fatal: out of memory")
        }
    }

    @Test
    fun without_a_provider_the_refusal_says_what_is_missing() = runTest {
        refused(network = GitNetwork(client)).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "GitSsh")
        }
    }

    @Test
    fun an_option_never_reaches_the_provider() = runTest {
        val network = GitNetwork(client, ssh = { error("asked for $it") })
        for (address in listOf("ssh://-oProxyCommand=touch%20owned/a", "-x@example.com:a", "example.com:-a", "example.com:a\u0000b")) {
            assertEquals(GitFailure.Refused, refused(network = network, address = address).failure, address)
        }
    }

    /** A web server cannot send kgit to an SSH server, with a key it holds for that. */
    @Test
    fun a_redirect_to_ssh_is_refused() = runTest {
        val sending = HttpClient(MockEngine { respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "ssh://git@example.com/a/info/refs")) })
        val thrown = refused(network = GitNetwork(sending, ssh = { error("asked for $it") }), address = "https://example.com/a")
        assertEquals(GitFailure.Unsupported, thrown.failure)
    }

    @Test
    fun cancelling_closes_the_connection() = runTest {
        val reading = CompletableDeferred<Unit>()
        var closed = 0
        val silent = object : GitSshConnection {
            override suspend fun read(into: ByteArray, from: Int, to: Int): Int {
                reading.complete(Unit)
                awaitCancellation()
            }
            override suspend fun write(bytes: ByteArray, from: Int, to: Int) {}
            override suspend fun end() = awaitCancellation()
            override suspend fun close() {
                closed++
            }
        }
        val storage = MemoryStorage()
        val cloning = async { Repository.clone(url, "/clone", network(silent), storage) }
        reading.await()
        cloning.cancel()
        cloning.join()
        assertEquals(1, closed)
        assertNull(storage.kind("/clone"))
    }
}
