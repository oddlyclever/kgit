package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSsh
import com.oddlyclever.kgit.GitSshConnection
import com.oddlyclever.kgit.GitSshEnd
import com.oddlyclever.kgit.GitSshRequest
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.MemoryStorage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Where the LFS server is, from settings and from each form of a remote's address, and signing in over SSH. */
class ServerAddressTest {
    private suspend fun address(config: String, direction: LfsDirection = LfsDirection.Download, shared: String? = null, branch: String? = "refs/heads/main"): String =
        Work(MemoryStorage(), "/work", config, Host().network()).start().repository.filtered.let { filtered ->
            val settings = LfsSettings.of(filtered, shared?.encodeToByteArray())
            filtered.requests { LfsServer.of(it, settings, direction, settings.remote(branch), branch).address }
        }

    @Test
    fun from_the_remotes_address() = runTest {
        // What git-lfs says of each.
        for ((remote, server) in listOf(
            "https://example.com/a/b" to "https://example.com/a/b.git/info/lfs",
            "https://example.com/a/b.git" to "https://example.com/a/b.git/info/lfs",
            "https://example.com/a/b.git/" to "https://example.com/a/b.git/info/lfs",
            "https://me@example.com:8443/a/b.git" to "https://me@example.com:8443/a/b.git/info/lfs",
            "git@example.com:a/b.git" to "https://example.com/a/b.git/info/lfs",
            "git@example.com:/a/b.git" to "https://example.com//a/b.git/info/lfs",
            "ssh://git@example.com:2222/a/b.git" to "https://example.com/a/b.git/info/lfs",
            "ssh://git@example.com/a/b" to "https://example.com/a/b.git/info/lfs",
            "git@example.com:~me/b.git" to "https://example.com/~me/b.git/info/lfs",
            "ssh://example.com/~me/b.git" to "https://example.com/~me/b.git/info/lfs",
            "git+ssh://git@example.com/a/b.git" to "https://example.com/a/b.git/info/lfs",
            "git://example.com/a/b.git" to "https://example.com/a/b.git/info/lfs",
        )) assertEquals(server, address("[remote \"origin\"]\n\turl = $remote\n"), remote)
    }

    @Test
    fun from_settings() = runTest {
        val origin = "[remote \"origin\"]\n\turl = https://example.com/a/b.git\n"
        val up = LfsDirection.Upload
        assertEquals("https://lfs.example.com/x", address("$origin\tlfsurl = https://lfs.example.com/x/\n"))
        assertEquals("https://lfs.example.com/all", address("$origin\tlfsurl = https://lfs.example.com/x\n[lfs]\n\turl = https://lfs.example.com/all\n"))
        assertEquals("https://lfs.example.com/p", address("$origin\tlfsurl = https://lfs.example.com/x\n\tlfspushurl = https://lfs.example.com/p\n", up))
        assertEquals("https://lfs.example.com/pp", address("$origin[lfs]\n\turl = https://lfs.example.com/all\n\tpushurl = https://lfs.example.com/pp\n", up))
        assertEquals("https://example.com/push.git/info/lfs", address("$origin\tpushurl = https://example.com/push.git\n", up))
        assertEquals("https://example.com/x/y", address("$origin[lfs]\n\turl = ssh://git@example.com/x/y\n"))
        // .lfsconfig, under the repository's own, and only what git-lfs takes from it.
        val shared = "[lfs]\n\turl = https://shared.example.com/s\n"
        assertEquals("https://shared.example.com/s", address(origin, shared = shared))
        assertEquals("https://lfs.example.com/all", address("$origin[lfs]\n\turl = https://lfs.example.com/all\n", shared = shared))
        assertEquals("https://shared.example.com/r", address(origin, shared = "[remote \"origin\"]\n\tlfsurl = https://shared.example.com/r\n"))
        assertEquals("https://example.com/a/b.git/info/lfs", address(origin, shared = "[remote \"origin\"]\n\turl = https://shared.example.com/r\n"))
    }

    @Test
    fun which_remote() = runTest {
        val origin = "[remote \"origin\"]\n\turl = https://example.com/origin.git\n"
        val other = "[remote \"other\"]\n\turl = https://example.com/other.git\n"
        assertEquals("https://example.com/origin.git/info/lfs", address(other + origin))
        assertEquals("https://example.com/other.git/info/lfs", address(other))
        assertEquals("https://example.com/other.git/info/lfs", address("$origin$other[branch \"main\"]\n\tremote = other\n"))
        assertEquals("https://example.com/origin.git/info/lfs", address("$origin$other[branch \"main\"]\n\tremote = other\n", branch = null))
        assertEquals("https://example.com/other.git/info/lfs", address("$origin$other[remote]\n\tlfsdefault = other\n"))
    }

    /** An SSH server with one command, which answers as [answer] does. */
    private class Ssh(val answer: () -> Triple<Int?, String, String>) : GitSsh {
        val commands = ArrayList<String>()
        var closed = 0

        override suspend fun connect(request: GitSshRequest): GitSshConnection {
            commands += "${request.user}@${request.host}:${request.port} ${request.command}"
            assertEquals(emptyMap(), request.environment)
            val (status, output, error) = answer()
            val bytes = output.encodeToByteArray()
            var at = 0
            return object : GitSshConnection {
                override suspend fun read(into: ByteArray, from: Int, to: Int): Int {
                    if (at == bytes.size) return -1
                    val count = minOf(7, bytes.size - at, to - from)
                    bytes.copyInto(into, from, at, at + count)
                    at += count
                    return count
                }
                override suspend fun write(bytes: ByteArray, from: Int, to: Int) = error("Nothing is written")
                override suspend fun end() = GitSshEnd(status, error)
                override suspend fun close() { closed++ }
            }
        }
    }

    /** Checks out a file whose contents are on [host], reached at [url], and gives what went wrong. */
    private suspend fun checkedOut(host: Host, url: String, files: Int = 1): String? {
        val problems = ArrayList<LfsProblem>()
        return Work(MemoryStorage(), "/work", "[remote \"origin\"]\n\turl = $url\n", host.network(), Lfs(onProblem = problems::add)).start().run {
            val before = (repository.references.head() as Head.Branch).id
            val all = (0 until files).associate { "$it.bin" to Random(it).nextBytes(5000) }
            for ((path, bytes) in all) {
                put(path, bytes)
                host.add(bytes)
            }
            repository.index.stage("")
            repository.commits.create("One", me, me)
            repository.checkout.switchTo("$before")
            for (bytes in all.values) storage.remove("$top/${kept(pointerTo(bytes))}")
            repository.checkout.switchTo("main")
            if (problems.isEmpty()) for ((path, bytes) in all) assertContentEquals(bytes, read(path))
            problems.firstOrNull()?.error?.let { "${it.failure}: ${it.message}" }
        }
    }

    @Test
    fun signed_in_over_ssh() = runTest {
        var expires = 3600
        val ssh = Ssh { Triple(0, "{\"href\": \"https://git.example.com/lfs/art/\", \"header\": {\"Authorization\": \"RemoteAuth abc\"}, \"expires_in\": $expires}", "") }
        val host = Host(ssh).apply { authorization = "RemoteAuth abc" }
        assertEquals(null, checkedOut(host, "ssh://git@example.com:2222/acme/art.git", files = 150))
        // Once for both batches, and the application's credentials are not asked for.
        assertEquals(listOf("git@example.com:2222 git-lfs-authenticate /acme/art.git download"), ssh.commands)
        assertEquals(1, ssh.closed)
        assertEquals(2, host.seen.count { it == "POST git.example.com/lfs/art/objects/batch" })
        assertEquals(emptyList(), host.asked)
        // Again for the second, once the first is nearly over.
        expires = 5
        ssh.commands.clear()
        assertEquals(null, checkedOut(Host(ssh).apply { authorization = "RemoteAuth abc" }, "git@example.com:acme/my art's.git", files = 150))
        assertEquals(List(2) { "git@example.com:null git-lfs-authenticate 'acme/my art'\\''s.git' download" }, ssh.commands)
        // What it gives is refused: no other credentials are tried.
        val wrong = Host(ssh)
        assertTrue(checkedOut(wrong, "git@example.com:acme/art.git")!!.startsWith("Credentials"))
        assertEquals(emptyList(), wrong.asked)
    }

    @Test
    fun an_ssh_server_that_cannot_or_will_not() = runTest {
        // Without the command, the server's own address over HTTPS, with the application's credentials.
        val none = Host(Ssh { Triple(127, "", "sh: git-lfs-authenticate: not found") })
        assertEquals(null, checkedOut(none, "git@git.example.com:acme/art.git"))
        assertEquals(listOf("git.example.com"), none.asked)
        assertEquals("Refused: The server at example.com refused to sign in for large files: no such repository", checkedOut(Host(Ssh { Triple(1, "", "no such\nrepository") }), "git@example.com:a.git"))
        assertEquals("Network: The connection to example.com failed: lost", checkedOut(Host(Ssh { Triple(255, "", "lost") }), "git@example.com:a.git"))
        assertEquals("Network: example.com could not be reached: no key", checkedOut(Host(Ssh { error("no key") }), "git@example.com:a.git"))
        assertEquals("Credentials: refused key", checkedOut(Host(Ssh { throw GitException(GitFailure.Credentials, "refused key") }), "git@example.com:a.git"))
        assertTrue(checkedOut(Host(Ssh { Triple(0, "Welcome!", "") }), "git@example.com:a.git")!!.startsWith("Damaged"))
        assertTrue(checkedOut(Host(Ssh { Triple(0, "x".repeat(2 * 1024 * 1024), "") }), "git@example.com:a.git")!!.startsWith("Refused"))
        // Where it leads is held to the rules all the same.
        assertTrue("plain HTTP" in checkedOut(Host(Ssh { Triple(0, "{\"href\": \"http://git.example.com/lfs\"}", "") }), "git@example.com:a.git")!!)
    }
}
