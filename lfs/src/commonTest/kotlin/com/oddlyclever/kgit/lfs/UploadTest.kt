package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.Push
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest

/** Uploading what a push needs before it is made, to servers that go by a script. */
class UploadTest {
    private val progress = ArrayList<LfsProgress>()

    private suspend fun work(host: Host, config: String = "") = Work(MemoryStorage(), "/work", Host.ORIGIN + Host.HASTY + config, host.network(), Lfs(onProgress = progress::add)).start()

    private fun bytes(seed: Int, size: Int = 200_000) = Random(seed).nextBytes(size)

    private suspend fun Work.commit(vararg files: Pair<String, ByteArray>) {
        for ((path, bytes) in files) put(path, bytes)
        repository.index.stage("")
        repository.commits.create("Files", me, me)
    }

    private fun Host.pushes() = seen.count { it.startsWith("POST") && it.endsWith("git-receive-pack") }

    @Test
    fun what_the_server_lacks_goes_up_first() = runTest {
        val host = Host()
        work(host).run {
            val one = bytes(1, 1_500_000)
            val two = bytes(2)
            val had = host.add(bytes(3))
            commit("one.bin" to one, "three.bin" to bytes(3), "notes.txt" to "notes\n".encodeToByteArray())
            commit("one.bin" to two, "copy.bin" to one)
            repository.push()
            assertContentEquals(one, host.files[pointerTo(one).oid])
            assertContentEquals(two, host.files[pointerTo(two).oid])
            assertEquals(setOf(pointerTo(one).oid, pointerTo(two).oid), host.verified.toSet())
            assertEquals(3, host.batches.single().size)
            assertTrue(host.seen.none { it.startsWith("PUT") && it.endsWith(had.oid) })
            assertEquals("refs/heads/main", host.refs.single())
            assertEquals("POST git.example.com/acme/art.git/git-receive-pack", host.seen.last())
            assertEquals(repository.resolve("main").toString(), host.main)
            assertEquals("3 of 3 files, 1900000 of 1900000 bytes", progress.last().toString())
            assertEquals(LfsDirection.Upload, progress.last().direction)

            // Nothing new of LFS's: its server is not asked.
            host.batches.clear()
            commit("notes.txt" to "more\n".encodeToByteArray())
            repository.push()
            assertEquals(emptyList(), host.batches.toList())
            assertEquals(2, host.pushes())
            // Nor for deleting a branch, or when there is nothing to push.
            repository.push()
            assertEquals(2, host.pushes())
        }
    }

    @Test
    fun nothing_is_pushed_without_its_files() = runTest {
        val host = Host()
        work(host).run {
            val one = bytes(1)
            val two = bytes(2)
            commit("a/one.bin" to one, "two.bin" to two)
            suspend fun failing(failure: GitFailure, vararg said: String) {
                val thrown = assertFailsWith<GitException> { repository.push() }
                assertEquals(failure, thrown.failure, thrown.message)
                for (part in said) assertTrue(part in thrown.message!!, thrown.message)
                assertEquals(0, host.pushes())
                assertNull(host.main)
            }
            // Refused by the store.
            host.instead[pointerTo(one).oid] = { respond("{\"message\": \"over quota\"}", HttpStatusCode.InsufficientStorage) }
            failing(GitFailure.Refused, "a/one.bin: the server answered 507: over quota")
            host.instead.clear()
            // Damaged here: it is never sent.
            storage.remove("$top/${kept(pointerTo(one))}")
            put(kept(pointerTo(one)), one.copyOf().also { it[7]++ })
            failing(GitFailure.Damaged, "a/one.bin: it is damaged on this device")
            assertNull(host.files[pointerTo(one).oid])
            // On neither side.
            storage.remove("$top/${kept(pointerTo(one))}")
            failing(GitFailure.NotFound, "a/one.bin: it is on neither this device nor the server")
            // The batch itself refused.
            host.batch = { respond("", HttpStatusCode.ServiceUnavailable) }
            failing(GitFailure.Refused, "the server answered 503")
            host.batch = null
            // On the server, though not here.
            host.add(one)
            repository.push()
            assertEquals(1, host.pushes())
        }
    }

    @Test
    fun a_file_nowhere_is_passed_over_where_the_settings_allow_it() = runTest {
        val host = Host()
        work(host, "[lfs]\n\tallowincompletepush = true\n").run {
            val one = bytes(1)
            commit("one.bin" to one, "two.bin" to bytes(2))
            storage.remove("$top/${kept(pointerTo(one))}")
            // But not one that could not be sent.
            host.instead[pointerTo(bytes(2)).oid] = { respond("", HttpStatusCode.InternalServerError) }
            assertFailsWith<GitException> { repository.push() }
            assertEquals(0, host.pushes())
            host.instead.clear()
            repository.push()
            assertEquals(1, host.pushes())
            assertEquals(setOf(pointerTo(bytes(2)).oid), host.files.keys.toSet())
        }
    }

    @Test
    fun cancelled_nothing_is_pushed() = runTest {
        val host = Host()
        work(host).run {
            commit("one.bin" to bytes(1))
            val gate = Host.Gate()
            host.instead[pointerTo(bytes(1)).oid] = {
                gate.reached.complete(Unit)
                awaitCancellation()
            }
            val pushing = async { repository.push() }
            gate.reached.await()
            pushing.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { pushing.await() }
            assertEquals(0, host.pushes())
        }
    }

    @Test
    fun several_references_and_a_server_of_its_own() = runTest {
        val host = Host()
        work(host, "[lfs]\n\turl = https://git.example.com/downloads/\n\tpushurl = https://git.example.com/uploads/\n").run {
            commit("one.bin" to bytes(1))
            repository.push(Push("main", "refs/heads/main"), Push("main", "refs/heads/other"))
            assertEquals(listOf(null), host.refs.toList())
            assertTrue("POST git.example.com/uploads/objects/batch" in host.seen, "${host.seen}")
        }
    }
}
