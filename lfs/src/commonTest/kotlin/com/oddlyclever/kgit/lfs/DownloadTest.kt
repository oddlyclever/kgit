package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.MergeOptions
import com.oddlyclever.kgit.ObjectId
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

/** Downloading what a checkout needs, from servers that go by a script. */
class DownloadTest {
    private val problems = ArrayList<LfsProblem>()
    private val progress = ArrayList<LfsProgress>()

    private suspend fun work(host: Host, config: String = Host.ORIGIN, download: LfsDownload = LfsDownload.OnCheckout) =
        Work(MemoryStorage(), "/work", config, host.network(), Lfs(download, problems::add, progress::add)).start()

    /** Commits [files], and leaves the working tree and the store without what they hold. Gives the commit before, and this. */
    private suspend fun Work.commit(files: Map<String, ByteArray>): Pair<ObjectId, ObjectId> {
        val before = (repository.references.head() as Head.Branch).id
        for ((path, bytes) in files) put(path, bytes)
        repository.index.stage("")
        val after = repository.commits.create("Files", me, me).id
        repository.checkout.switchTo("$before")
        for (bytes in files.values) storage.remove("$top/${kept(pointerTo(bytes))}")
        return before to after
    }

    private fun bytes(seed: Int, size: Int = 200_000) = Random(seed).nextBytes(size)

    @Test
    fun a_checkout_brings_the_files_it_needs() = runTest {
        val host = Host()
        work(host).run {
            val one = bytes(1, 1_500_000)
            val two = bytes(2)
            for (bytes in listOf(one, two)) host.add(bytes)
            val (before, after) = commit(mapOf("a/one.bin" to one, "two.bin" to two, "a/same.bin" to one, "plain.txt" to "plain\n".encodeToByteArray(), "empty.bin" to ByteArray(0)))
            repository.checkout.switchTo("$after")
            assertContentEquals(one, read("a/one.bin"))
            assertContentEquals(one, read("a/same.bin"))
            assertContentEquals(two, read("two.bin"))
            assertTrue(repository.index.status().isClean, status())
            assertEquals(emptyList(), problems)
            assertEquals(emptyList(), leftovers())
            // Asked about together, each once, after being asked who was there once.
            assertEquals(listOf(listOf(pointerTo(one).oid, pointerTo(two).oid)), host.batches.map { it })
            assertEquals(4, host.seen.size, "${host.seen}")
            assertEquals(listOf("git.example.com"), host.asked)
            val last = progress.last()
            assertEquals("2 of 2 files, 1700000 of 1700000 bytes", last.toString())
            assertEquals(LfsDirection.Download, last.direction)
            assertTrue(progress.any { it.bytes in 1 until 1_700_000 })
            assertEquals(progress.map { it.bytes }.sorted(), progress.map { it.bytes })
            // Here now, so nothing is asked again.
            host.seen.clear()
            repository.checkout.switchTo("$before")
            repository.checkout.switchTo("$after")
            repository.checkout.restore("")
            assertEquals(emptyList(), host.seen)
        }
    }

    @Test
    fun restoring_merging_and_stashing_bring_them_too() = runTest {
        val host = Host()
        work(host).run {
            val one = bytes(1)
            val two = bytes(2)
            for (bytes in listOf(one, two)) host.add(bytes)
            val (before, after) = commit(mapOf("one.bin" to one))
            repository.checkout.restore(listOf("one.bin"), from = after)
            assertContentEquals(one, read("one.bin"))
            repository.checkout.switchTo("$before", discardChanges = true)
            storage.remove("$top/${kept(pointerTo(one))}")
            repository.checkout.switchTo("main")
            assertContentEquals(one, read("one.bin"))

            // A merge that moves forward, and one that combines.
            repository.branches.create("side", before)
            repository.checkout.switchTo("side")
            storage.remove("$top/${kept(pointerTo(one))}")
            write("notes.txt", "side\n")
            repository.index.stage("notes.txt")
            repository.commits.create("Side", me, me)
            repository.merges.merge("main", MergeOptions(committer = me))
            assertContentEquals(one, read("one.bin"))

            put("one.bin", two)
            repository.stash.push(person = me)
            storage.remove("$top/${kept(pointerTo(two))}")
            repository.stash.pop()
            assertContentEquals(two, read("one.bin"))
            assertEquals(emptyList(), problems)
        }
    }

    @Test
    fun left_until_asked_for() = runTest {
        val host = Host()
        work(host, download = LfsDownload.WhenAsked).run {
            val files = listOf("a/one.bin", "a/two.bin", "b.bin").withIndex().associate { (i, path) -> path to bytes(i) }
            files.values.forEach { host.add(it) }
            val (_, after) = commit(files)
            repository.checkout.switchTo("$after")
            assertEquals(emptyList(), host.seen)
            val lfs = Lfs()
            assertEquals(files.keys.sorted(), lfs.pointers(repository).map { it.path })
            assertEquals(listOf("a/one.bin", "a/two.bin"), lfs.fetch(repository, listOf("a/"), progress::add).files)
            assertContentEquals(files["a/two.bin"], read("a/two.bin"))
            assertEquals(2, progress.last().files)
            assertEquals(listOf("b.bin"), lfs.pointers(repository).map { it.path })
            // One changed since, to a pointer nobody staged, is not touched.
            write("b.bin", pointerTo(bytes(9)).text)
            assertEquals(emptyList(), lfs.fetch(repository).files)
            write("b.bin", pointerTo(files.getValue("b.bin")).text)
            assertEquals(listOf("b.bin"), lfs.fetch(repository).files)
            assertTrue(repository.index.status().isClean, status())
            assertEquals(emptyList(), lfs.fetch(repository).files)
        }
    }

    @Test
    fun patterns_say_which() = runTest {
        for (shared in listOf(false, true)) {
            val host = Host()
            val settings = "[lfs]\n\tfetchinclude = \"media , *.big.bin\"\n\tfetchexclude = /media/old\n"
            work(host, Host.ORIGIN + if (shared) "" else settings).run {
                val files = listOf("a.bin", "a.big.bin", "media/b.bin", "media/old/c.bin", "x/media/old/d.bin").withIndex().associate { (i, path) -> path to bytes(i, 3000) }
                files.values.forEach { host.add(it) }
                // In a file that comes with the commit checked out, and is not there before.
                val (_, after) = commit(files + if (shared) mapOf(".lfsconfig" to settings.encodeToByteArray()) else emptyMap())
                repository.checkout.switchTo("$after")
                val lfs = Lfs()
                assertEquals(listOf("a.bin", "media/old/c.bin"), lfs.pointers(repository).map { it.path }, "shared $shared")
                assertEquals(emptyList(), problems)
                assertEquals(emptyList(), lfs.fetch(repository).files)
                // Asked for by name, whatever they say.
                assertEquals(listOf("media/old/c.bin"), lfs.fetch(repository, listOf("media")).files)
            }
        }
    }

    @Test
    fun what_goes_wrong_with_one_file_is_told_and_stops_no_other() = runTest {
        val host = Host()
        work(host, Host.ORIGIN + Host.HASTY).run {
            val names = listOf("good", "missing", "changed", "long", "short", "refused", "broken", "gone")
            val files = names.withIndex().associate { (i, name) -> "$name.bin" to bytes(i, 100_000 + i) }
            val (_, after) = commit(files)
            fun oid(name: String) = pointerTo(files.getValue("$name.bin")).oid
            for ((path, bytes) in files) if (path != "missing.bin") host.add(bytes)
            host.instead[oid("changed")] = { respond(files.getValue("changed.bin").copyOf().also { it[5]++ }) }
            host.instead[oid("long")] = { respond(files.getValue("long.bin") + 1) }
            host.instead[oid("short")] = { respond(files.getValue("short.bin").copyOf(1000)) }
            host.instead[oid("refused")] = { respond("{\"message\": \"over\\nquota\"}", HttpStatusCode.Forbidden) }
            host.instead[oid("broken")] = {
                val channel = ByteChannel()
                channel.writeFully(ByteArray(10))
                channel.flush()
                channel.cancel(IllegalStateException("reset"))
                respond(channel)
            }
            host.instead[oid("gone")] = { respond("", HttpStatusCode.NotFound) }
            repository.checkout.switchTo("$after")
            assertContentEquals(files["good.bin"], read("good.bin"))
            val said = problems.associate { it.path to it.error }
            assertEquals(names.drop(1).map { "$it.bin" }.toSet(), said.keys)
            assertEquals("the server says: Object does not exist", said.getValue("missing.bin").message)
            assertEquals(GitFailure.NotFound, said.getValue("missing.bin").failure)
            assertEquals(GitFailure.Damaged, said.getValue("changed.bin").failure)
            assertEquals("the server sent more than the 100003 bytes it has", said.getValue("long.bin").message)
            assertEquals("the server sent 1000 bytes of its 100004", said.getValue("short.bin").message)
            assertEquals("the server answered 403: over quota", said.getValue("refused.bin").message)
            assertEquals(GitFailure.Network, said.getValue("broken.bin").failure)
            assertEquals("the server answered 404", said.getValue("gone.bin").message)
            for (name in names.drop(1)) {
                assertEquals(pointerTo(files.getValue("$name.bin")).text, read("$name.bin")!!.decodeToString())
                assertNull(storage.kind("$top/${kept(pointerTo(files.getValue("$name.bin")))}"))
            }
            // What came of the one sent short is kept for the next time, and of no other.
            assertEquals(listOf("short"), leftovers().map { left -> names.single { left.startsWith(oid(it)) } })
            assertTrue(repository.index.status().isClean, status())
            assertEquals(1, progress.last().files)
            assertEquals(100_000, progress.last().bytes)
            // Had later, once they are.
            host.instead.clear()
            host.add(files.getValue("missing.bin"))
            assertEquals(7, Lfs().fetch(repository).files.size)
        }
    }

    @Test
    fun with_no_server_a_checkout_leaves_pointers_and_a_fetch_says_why() = runTest {
        val bytes = bytes(1)
        suspend fun failing(host: Host, config: String, failure: GitFailure, said: String) = work(host, config).run {
            problems.clear()
            val (_, after) = commit(mapOf("one.bin" to bytes, "two.bin" to bytes(2)))
            repository.checkout.switchTo("$after")
            assertEquals(pointerTo(bytes).text, read("one.bin")!!.decodeToString())
            assertEquals(listOf("one.bin", "two.bin"), problems.map { it.path }.sorted(), said)
            val thrown = assertFailsWith<GitException>(said) { Lfs().fetch(repository) }
            assertEquals(failure, thrown.failure, thrown.message)
            assertTrue(said in thrown.message!!, thrown.message)
            assertEquals(emptyList(), leftovers())
        }
        failing(Host(credentials = null), Host.ORIGIN, GitFailure.Credentials, "none were given")
        failing(Host().apply { authorization = "Basic other" }, Host.ORIGIN, GitFailure.Credentials, "refused the credentials")
        failing(Host(), "", GitFailure.NotFound, "has no address")
        failing(Host(), "[remote \"origin\"]\n\turl = /srv/art.git\n", GitFailure.Unsupported, "over HTTPS")
        failing(Host(), "[remote \"origin\"]\n\turl = http://git.example.com/art.git\n", GitFailure.Unsupported, "plain HTTP")
        failing(Host(), "[remote \"origin\"]\n\turl = git@git.example.com:acme/art.git\n", GitFailure.Unsupported, "GitSsh")
        failing(Host().apply { batch = { respond("{\"message\": \"no LFS here\"}", HttpStatusCode.NotFound) } }, Host.ORIGIN, GitFailure.Refused, "the server answered 404: no LFS here")
        failing(Host().apply { batch = { respond("<html>") } }, Host.ORIGIN, GitFailure.Damaged, "cannot be read")
        failing(Host().apply { batch = { respond("{\"transfer\": \"tus\", \"objects\": []}") } }, Host.ORIGIN, GitFailure.Unsupported, "\"tus\"")
        failing(Host().apply { batch = { throw IllegalStateException("no route") } }, Host.ORIGIN, GitFailure.Network, "no route")
    }

    @Test
    fun where_files_are_is_held_to_the_same_rules() = runTest {
        val bytes = bytes(1)
        suspend fun told(host: Host): String = work(host, Host.ORIGIN + Host.HASTY).run {
            problems.clear()
            host.add(bytes)
            val (_, after) = commit(mapOf("one.bin" to bytes))
            repository.checkout.switchTo("$after")
            problems.singleOrNull()?.error?.message ?: "had".also { assertContentEquals(bytes, read("one.bin")) }
        }
        val oid = pointerTo(bytes).oid
        assertTrue("plain HTTP" in told(Host().apply { store = "http://store.example.com" }))
        assertTrue("not" in told(Host().apply { store = "file:///etc" }))
        assertTrue("plain HTTP" in told(Host().apply { instead[oid] = { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "http://store.example.com/x")) } }))
        // Sent on to another host, nothing given for this one goes along; that one wants credentials of its own.
        val moved = Host().apply { instead[oid] = { respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://git.example.com/elsewhere")) } }
        assertEquals("the server answered 404: nothing here", told(moved))
        assertEquals(listOf("git.example.com"), moved.asked)
        // Nor does a signed address appear in what is said.
        assertTrue("sig" !in told(Host().apply { instead[oid] = { throw IllegalStateException("down") } }))
    }

    @Test
    fun cancelled_part_way_nothing_has_changed() = runTest {
        val host = Host()
        work(host).run {
            val one = bytes(1)
            val two = bytes(2)
            val (before, after) = commit(mapOf("one.bin" to one, "two.bin" to two, "notes.txt" to "notes\n".encodeToByteArray()))
            host.add(one)
            host.add(two)
            val gate = Host.Gate()
            host.instead[pointerTo(two).oid] = {
                val channel = ByteChannel()
                channel.writeFully(two, 0, 1000)
                channel.flush()
                gate.reached.complete(Unit)
                respond(channel)
            }
            val switching = async { repository.checkout.switchTo("$after") }
            gate.reached.await()
            switching.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { switching.await() }
            assertEquals(before, (repository.references.head() as Head.Detached).id)
            assertTrue(repository.index.status().isClean, status())
            assertNull(read("notes.txt"))
            host.instead.clear()
            repository.checkout.switchTo("$after")
            assertContentEquals(two, read("two.bin"))
            assertEquals(emptyList(), leftovers())
        }
    }

    @Test
    fun many_files_are_asked_about_a_hundred_at_a_time() = runTest {
        val host = Host()
        work(host).run {
            val files = (0 until 230).associate { "$it.bin" to bytes(it, 50) }
            files.values.forEach { host.add(it) }
            val (_, after) = commit(files)
            repository.checkout.switchTo("$after")
            assertEquals(listOf(100, 100, 30), host.batches.map { it.size })
            assertEquals(emptyList(), Lfs().pointers(repository))
            // The branch checked out goes with the question; a detached HEAD has none.
            assertEquals(listOf(null, null, null), host.refs.toList())
        }
    }

    @Test
    fun a_file_stored_by_an_extension_is_not_asked_for() = runTest {
        val host = Host()
        work(host).run {
            val pointer = pointerTo(bytes(1))
            write("one.bin", pointer.text.replace("oid", "ext-0-foo sha256:${"cd".repeat(32)}\noid"))
            repository.index.stage("one.bin")
            storage.remove("$top/one.bin")
            repository.checkout.restore("one.bin")
            assertEquals(emptyList(), host.seen)
            assertEquals(emptyList(), Lfs().fetch(repository).files)
            val entry = repository.index.entries().single { it.path == "one.bin" }
            assertContentEquals((repository.objects.read(entry.id) as Blob).bytes, read("one.bin"))
        }
    }
}
