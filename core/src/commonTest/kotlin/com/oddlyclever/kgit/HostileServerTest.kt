package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.internal.PacketWriter
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** A server is anyone's: what it sends that is wrong, too much or not git's ends in kgit's own error, and leaves nothing. */
class HostileServerTest {
    private val url = "https://git.example.com/acme/notes.git"
    private val pack = packed.files.single { it.first.endsWith(".pack") }.second!!
    private val main = "4e857257e06a85c14c5534b0e261706a9d3f3f91"

    private fun lines(vararg lines: String?, flush: Boolean = true): ByteArray = PacketWriter().apply {
        for (line in lines) if (line == null) delimiter() else line(line)
        if (flush) flush()
    }.bytes()

    private val advertisement = lines("version 2", "agent=git/2.50", "ls-refs=unborn", "fetch=shallow filter", "object-format=sha1")
    private val listing = lines("$main HEAD symref-target:refs/heads/main", "$main refs/heads/main")

    /** The pack in band 1, in pieces as a server sends it. */
    private fun answer(pack: ByteArray, sections: List<String> = listOf("packfile"), extra: ByteArray? = null): ByteArray = PacketWriter().apply {
        for (section in sections) line(section)
        var at = 0
        while (at < pack.size) {
            val count = minOf(1000, pack.size - at)
            data(byteArrayOf(1) + pack.copyOfRange(at, at + count))
            at += count
        }
        extra?.let { data(it) }
        flush()
    }.bytes()

    private fun server(
        advertised: ByteArray = advertisement,
        listed: ByteArray = listing,
        fetched: ByteArray = answer(pack),
        type: String = "application/x-git-upload-pack-advertisement",
        handle: (suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData?)? = null,
    ) = HttpClient(MockEngine { request ->
        handle?.invoke(this, request)?.let { return@MockEngine it }
        val path = request.url.encodedPath
        when {
            path.endsWith("/info/refs") -> respond(advertised, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, type))
            path.endsWith("/git-upload-pack") -> {
                val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                val result = if ("command=ls-refs" in body) listed else fetched
                respond(result, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/x-git-upload-pack-result"))
            }
            else -> respond("", HttpStatusCode.NotFound)
        }
    })

    private suspend fun refused(client: HttpClient, limits: GitLimits = GitLimits(), options: CloneOptions = CloneOptions(), network: GitNetwork = GitNetwork(client)): GitException {
        val storage = MemoryStorage()
        val thrown = assertFailsWith<GitException> { Repository.clone(url, "/clone", network, storage, options, limits) }
        assertNull(storage.kind("/clone"), "A refused clone left something behind")
        return thrown
    }

    @Test
    fun the_scripted_server_is_cloned_from() = runTest {
        val repository = Repository.clone(url, "/clone", GitNetwork(server()), MemoryStorage())
        assertEquals(main, repository.resolve("origin/main").toString())
        assertEquals(main, repository.resolve("HEAD").toString())
    }

    /** A server of version 0: its references, the first with what it can do, and [more] lines after them. */
    private fun older(
        capabilities: String = "multi_ack side-band-64k ofs-delta shallow filter symref=HEAD:refs/heads/main agent=git/2.50",
        vararg more: String,
        first: String? = "$main HEAD",
        versionOne: Boolean = false,
    ): ByteArray = PacketWriter().apply {
        line("# service=git-upload-pack")
        flush()
        if (versionOne) line("version 1")
        if (first != null) data("$first\u0000$capabilities\n".encodeToByteArray())
        data("$main refs/heads/main\n".encodeToByteArray())
        for (line in more) data("$line\n".encodeToByteArray())
        flush()
    }.bytes()

    /** Version 0's answer: one `ACK` or `NAK`, and the pack in band 1, or as it is without a band. */
    private fun olderAnswer(pack: ByteArray, first: String = "NAK", banded: Boolean = true, before: List<String> = emptyList()): ByteArray {
        val head = PacketWriter().apply {
            for (line in before) line(line)
            line(first)
        }.bytes()
        if (!banded) return head + pack
        return head + answer(pack, sections = emptyList())
    }

    @Test
    fun version_0_where_version_2_is_not() = runTest {
        val asked = mutableListOf<String>()
        val record: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData? = { request ->
            if (request.url.encodedPath.endsWith("/git-upload-pack")) asked += (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            null
        }
        val repository = Repository.clone(url, "/clone", GitNetwork(server(advertised = older(), fetched = olderAnswer(pack), handle = record)), MemoryStorage())
        assertEquals(main, repository.resolve("origin/main").toString())
        assertEquals(main, repository.resolve("HEAD").toString())
        // One request, in version 0: what is wanted with what is asked of the server, a flush, and done.
        assertEquals(1, asked.size)
        assertContains(asked.single(), "want $main side-band-64k ofs-delta")
        assertFalse("command=" in asked.single())
        assertTrue(asked.single().endsWith("0000" + "0009done\n"))
        // Without a side band, the pack follows the NAK as it is; and version 1 says so first.
        Repository.clone(url, "/raw", GitNetwork(server(advertised = older("ofs-delta"), fetched = olderAnswer(pack, banded = false))), MemoryStorage()).close()
        Repository.clone(url, "/one", GitNetwork(server(advertised = older(versionOne = true), fetched = olderAnswer(pack))), MemoryStorage()).close()
    }

    @Test
    fun what_version_0_refuses() = runTest {
        // A first line that does not say what the server can do.
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(first = null))).failure)
        // Partial and shallow clones of a server that does not offer them.
        refused(server(advertised = older("side-band-64k")), options = CloneOptions(contents = Contents.WhenOpened)).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "partial clones")
        }
        refused(server(advertised = older("side-band-64k")), options = CloneOptions(depth = Depth.Commits(1))).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "shallow clones")
        }
        // Answers that are not version 0's: no ACK or NAK, where history stops when not asked, a pack not asked for.
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(), fetched = answer(pack))).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(), fetched = olderAnswer(pack, before = listOf("shallow $main")))).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(), fetched = olderAnswer(pack.copyOf(pack.size - 100)))).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(), fetched = olderAnswer(pack, banded = false).let { it.copyOf(it.size - 30) })).failure)
        refused(server(advertised = older(), fetched = olderAnswer(pack.copyOf(2000)).let { it.copyOf(it.size - 4) } + PacketWriter().apply { data(byteArrayOf(3) + "out of memory".encodeToByteArray()) }.bytes())).let {
            assertEquals(GitFailure.Refused, it.failure)
            assertContains(it.message!!, "out of memory")
        }
        // Too many references, or too much said it can do.
        assertEquals(GitFailure.TooLarge, refused(server(advertised = older()), GitLimits(maxReferences = 1)).failure)
        assertEquals(GitFailure.TooLarge, refused(server(advertised = older(Array(2000) { "capability-$it" }.joinToString(" ")))).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(more = arrayOf("not-an-id refs/heads/other")))).failure)
        refused(server(advertised = older("object-format=sha256 side-band-64k"))).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "sha256")
        }
    }

    @Test
    fun repeating_one_line_does_not_escape_the_limits() = runTest {
        val few = GitLimits(maxReferences = 10)
        val shallowly = CloneOptions(depth = Depth.Commits(1))
        // Version 0: the same shallow line, the same peeled tag, the same capability, again and again.
        assertEquals(GitFailure.TooLarge, refused(server(advertised = older(), fetched = olderAnswer(pack, before = List(50) { "shallow $main" })), few, shallowly).failure)
        assertEquals(GitFailure.TooLarge, refused(server(advertised = older(more = Array(50) { "$main refs/tags/t^{}" })), few).failure)
        assertEquals(GitFailure.TooLarge, refused(server(advertised = older(Array(2000) { "side-band-64k" }.joinToString(" ")))).failure)
        // Version 2: the same capability, and the same line where history stops.
        assertEquals(GitFailure.TooLarge, refused(server(advertised = lines("version 2", *Array(2000) { "agent=git/2.50" }, "ls-refs=unborn", "fetch=shallow filter"))).failure)
        val cut = PacketWriter().apply {
            line("shallow-info")
            repeat(50) { line("shallow $main") }
            delimiter()
        }.bytes() + answer(pack)
        assertEquals(GitFailure.TooLarge, refused(server(fetched = cut), few, shallowly).failure)
    }

    @Test
    fun version_0_s_shallow_section_ends_at_its_flush() = runTest {
        // Lines where history stops, a flush, and more of them: past the flush, version 0 says ACK or NAK, nothing else.
        val interleaved = PacketWriter().apply {
            line("shallow $main")
            flush()
            line("shallow $main")
            flush()
        }.bytes() + olderAnswer(pack)
        assertEquals(GitFailure.Damaged, refused(server(advertised = older(), fetched = interleaved), options = CloneOptions(depth = Depth.Commits(1))).failure)
    }

    @Test
    fun version_0_is_asked_for_without_saying_version_2() = runTest {
        // Having found the server speaks version 0, kgit asks in it, as git does, with no Git-Protocol header naming 2.
        val said = mutableListOf<String?>()
        val record: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData? = { request ->
            if (request.url.encodedPath.endsWith("/git-upload-pack")) said += request.headers["Git-Protocol"]
            null
        }
        Repository.clone(url, "/clone", GitNetwork(server(advertised = older(), fetched = olderAnswer(pack), handle = record)), MemoryStorage()).close()
        assertEquals(listOf<String?>(null), said)
    }

    @Test
    fun every_reference_when_no_prefix_is_given_in_either_version() = runTest {
        for (advertised in listOf(older(), advertisement)) {
            val names = com.oddlyclever.kgit.internal.Connection.with(GitNetwork(server(advertised = advertised)), url, GitLimits()) { it.references(emptyList()) }.map { it.name }
            assertContains(names, "refs/heads/main")
        }
    }

    @Test
    fun what_is_not_git() = runTest {
        assertEquals(GitFailure.Unsupported, refused(server(type = "text/plain")).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = "zzzz".encodeToByteArray())).failure)
        assertEquals(GitFailure.Damaged, refused(server(advertised = lines("version 2", flush = false))).failure)
        refused(server(advertised = lines("ERR the repository is gone"))).let {
            assertEquals(GitFailure.Refused, it.failure)
            assertContains(it.message!!, "the repository is gone")
        }
        // Partial clones asked of a server that does not say it can leave contents out.
        val without = lines("version 2", "ls-refs", "fetch=shallow")
        refused(server(advertised = without), options = CloneOptions(contents = Contents.WhenOpened)).let {
            assertEquals(GitFailure.Unsupported, it.failure)
            assertContains(it.message!!, "partial clones")
        }
    }

    @Test
    fun too_much() = runTest {
        assertEquals(GitFailure.TooLarge, refused(server(), GitLimits(maxReferences = 1)).failure)
        assertEquals(GitFailure.TooLarge, refused(server(), GitLimits(maxObjectCount = 2)).failure)
        assertEquals(GitFailure.TooLarge, refused(server(), GitLimits(maxObjectBytes = 10)).failure)
        // A line longer than git's protocol allows, refused before it is read.
        assertEquals(GitFailure.Damaged, refused(server(listed = "fff5".encodeToByteArray() + ByteArray(0xfff1))).failure)
        val many = lines("version 2", *Array(2000) { "capability-$it" })
        assertEquals(GitFailure.TooLarge, refused(server(advertised = many)).failure)
    }

    @Test
    fun what_does_not_match() = runTest {
        // A pack without what was asked for.
        val other = "1111111111111111111111111111111111111111"
        refused(server(listed = lines("$other HEAD symref-target:refs/heads/main", "$other refs/heads/main"))).let {
            assertEquals(GitFailure.Damaged, it.failure)
            assertContains(it.message!!, other)
        }
        // Cut short, changed on the way, or not a pack at all.
        assertEquals(GitFailure.Damaged, refused(server(fetched = answer(pack.copyOf(pack.size - 100)))).failure)
        assertEquals(GitFailure.Damaged, refused(server(fetched = answer(pack.copyOf().also { it[pack.size - 25] = (it[pack.size - 25] + 1).toByte() }))).failure)
        assertEquals(GitFailure.Damaged, refused(server(fetched = answer("not a pack at all".encodeToByteArray()))).failure)
        assertEquals(GitFailure.Damaged, refused(server(fetched = lines("acknowledgments", "NAK"))).failure)
        assertEquals(GitFailure.Damaged, refused(server(listed = lines("not-an-id refs/heads/main"))).failure)
        // The server's own error, partway.
        refused(server(fetched = answer(pack.copyOf(2000), extra = byteArrayOf(3) + "out of memory".encodeToByteArray()))).let {
            assertEquals(GitFailure.Refused, it.failure)
            assertContains(it.message!!, "out of memory")
        }
    }

    @Test
    fun names_that_would_leave_the_repository_are_passed_over() = runTest {
        val listed = lines("$main HEAD symref-target:refs/heads/main", "$main refs/heads/main", "$main refs/heads/../../../escape", "$main refs/heads/a/.hidden")
        val storage = MemoryStorage()
        val repository = Repository.clone(url, "/clone", GitNetwork(server(listed = listed)), storage)
        assertEquals(listOf("refs/heads/main", "refs/remotes/origin/HEAD", "refs/remotes/origin/main"), repository.references.all().map { it.name })
        assertNull(storage.kind("/escape"))
    }

    @Test
    fun credentials_stay_with_their_host() = runTest {
        val seen = mutableListOf<Pair<String, String?>>()
        val client = server { request ->
            seen += request.url.host to request.headers[HttpHeaders.Authorization]
            when {
                request.url.host == "git.example.com" && request.headers[HttpHeaders.Authorization] == null ->
                    respond("", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.WWWAuthenticate, "Basic realm=\"git\""))
                request.url.host == "git.example.com" ->
                    respond("", HttpStatusCode.MovedPermanently, headersOf(HttpHeaders.Location, "https://elsewhere.example.com/acme/notes.git/info/refs?service=git-upload-pack"))
                else -> null
            }
        }
        val asked = mutableListOf<String>()
        val network = GitNetwork(client) { host -> asked += host; if (host == "git.example.com") GitCredentials("someone", "hunter2") else null }
        Repository.clone(url, "/clone", network, MemoryStorage())
        assertEquals(listOf("git.example.com"), asked)
        assertTrue(seen.any { it.first == "git.example.com" && it.second != null })
        assertTrue(seen.filter { it.first == "elsewhere.example.com" }.let { it.isNotEmpty() && it.all { (_, credentials) -> credentials == null } })

        // Refused credentials: an error that does not hold them.
        val refusing = server { respond("", HttpStatusCode.Unauthorized) }
        val thrown = refused(refusing, network = GitNetwork(refusing) { GitCredentials("someone", "hunter2") })
        assertEquals(GitFailure.Credentials, thrown.failure)
        assertFalse("hunter2" in thrown.toString())
        assertEquals(GitFailure.Credentials, refused(refusing).failure)

        // A redirect from HTTPS to plain HTTP elsewhere is not followed.
        val downgrading = server { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "http://elsewhere.example.com/notes.git/info/refs?service=git-upload-pack")) }
        assertTrue(refused(downgrading).failure in setOf(GitFailure.Refused, GitFailure.Unsupported))
    }

    /**
     * A connection lost part-way, at any point and however the engine tells of it, is the network's failure: never the
     * end of what the server had to send, which would have a short answer taken for a whole one.
     */
    @Test
    fun an_answer_cut_off_is_the_networks_failure() = runTest {
        val whole = answer(pack)
        for (sent in listOf(0, 1, 4, whole.size / 2, whole.size - 1, whole.size)) {
            val client = server { request ->
                val fetching = request.url.encodedPath.endsWith("/git-upload-pack") &&
                    "command=fetch" in (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                if (!fetching) return@server null
                val channel = ByteChannel()
                channel.writeFully(whole.copyOf(sent))
                channel.flush()
                channel.cancel(IllegalStateException("reset"))
                respond(channel, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/x-git-upload-pack-result"))
            }
            assertEquals(GitFailure.Network, refused(client).failure, "The answer cut off after $sent of its ${whole.size} bytes")
        }
    }
}
