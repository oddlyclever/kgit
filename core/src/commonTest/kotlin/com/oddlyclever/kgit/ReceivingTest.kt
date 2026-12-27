package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.fixtures.packedFar
import com.oddlyclever.kgit.fixtures.packedOld
import com.oddlyclever.kgit.internal.ReceivedPack
import com.oddlyclever.kgit.internal.Source
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Packs as they arrive from a server: stored as they are, and indexed as git indexes them. */
class ReceivingTest {

    /** [bytes] in pieces of random sizes, so that every boundary inside a pack is met somewhere. */
    private fun arriving(bytes: ByteArray, seed: Int = 1): Source {
        val random = Random(seed)
        var at = 0
        return Source { into, from, to ->
            if (at == bytes.size) return@Source -1
            val count = minOf(to - from, bytes.size - at, 1 + random.nextInt(if (random.nextBoolean()) 7 else 3000))
            bytes.copyInto(into, from, at, at + count)
            at += count
            count
        }
    }

    private fun packOf(files: List<Pair<String, ByteArray?>>): Pair<String, ByteArray> =
        files.single { it.first.endsWith(".pack") }.let { (path, bytes) -> path to bytes!! }

    private suspend fun stored(storage: GitStorage, path: String): ByteArray = storage.open(path)!!.let { file -> file.read(0, file.size.toInt()).also { file.close() } }

    @Test
    fun a_pack_gets_the_index_git_wrote_for_it() = runTest {
        // The far fixture's index was written as if its objects were past 2 GiB, which a real one cannot be; the plain one is git's.
        val (path, bytes) = packOf(packed.files)
        val expected = packed.files.single { it.first.endsWith(".idx") }.second!!
        for (seed in 1..5) {
            val storage = MemoryStorage()
            val received = ReceivedPack.receive(arriving(bytes, seed), storage, "/objects/pack", GitLimits(), null)
            val name = received.install(promisor = false)
            assertEquals(Paths.name(path).removeSuffix(".pack"), Paths.name(name))
            assertContentEquals(bytes, stored(storage, "$name.pack"))
            assertContentEquals(expected, stored(storage, "$name.idx"))
            // A reverse index beside it, as git's `index-pack` writes, and no temporary file left behind.
            assertEquals(setOf("${Paths.name(name)}.pack", "${Paths.name(name)}.idx", "${Paths.name(name)}.rev"), storage.list("/objects/pack").toSet())
        }
    }

    @Test
    fun deltas_that_name_their_base_by_id_are_resolved() = runTest {
        for (fixture in listOf(packedOld, packedFar)) {
            val (_, bytes) = packOf(fixture.files)
            val storage = MemoryStorage()
            val received = ReceivedPack.receive(arriving(bytes), storage, "/objects/pack", GitLimits(), null)
            val name = received.install(promisor = true)
            assertTrue(storage.realPath("$name.promisor") != null)
            // Every object the fixture's repository holds is read back from the pack kgit indexed.
            val repository = fixture.inMemory()
            val gitDirectory = fixture.files.first { it.first.endsWith("objects/pack") }.first.removeSuffix("objects/pack").removeSuffix("/")
            for (entry in repository.list("$gitDirectory/objects/pack")) if (entry.endsWith(".idx") || entry.endsWith(".pack")) repository.remove("$gitDirectory/objects/pack/$entry")
            repository.makeDirectory("$gitDirectory/objects/pack")
            for (file in storage.list("/objects/pack")) repository.put("$gitDirectory/objects/pack/$file", stored(storage, "/objects/pack/$file"))
            val opened = Repository.open(gitDirectory.ifEmpty { "/" }, repository)
            val references = opened.references.all()
            assertTrue(references.isNotEmpty())
            for (reference in references) {
                val target = opened.objects.peel(reference.id)
                if (target is Commit) opened.history.from(target.id).collect { commit -> opened.files.list(commit.id) }
            }
        }
    }

    @Test
    fun progress_is_told_as_objects_arrive() = runTest {
        val (_, bytes) = packOf(packed.files)
        val seen = mutableListOf<TransferProgress>()
        ReceivedPack.receive(arriving(bytes), MemoryStorage(), "/p", GitLimits(), seen::add).discard()
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.zipWithNext().all { (a, b) -> a.objectsReceived <= b.objectsReceived && a.deltasResolved <= b.deltasResolved })
        val last = seen.last()
        assertEquals(last.objects, last.objectsReceived)
        assertEquals(last.deltas, last.deltasResolved)
    }

    @Test
    fun a_pack_that_is_wrong_is_refused_and_leaves_nothing() = runTest {
        val (_, bytes) = packOf(packed.files)
        suspend fun refused(bytes: ByteArray, limits: GitLimits = GitLimits()): GitException {
            val storage = MemoryStorage()
            val thrown = assertFailsWith<GitException> { ReceivedPack.receive(arriving(bytes), storage, "/p", limits, null) }
            assertEquals(emptyList(), storage.list("/p"))
            return thrown
        }
        assertEquals(GitFailure.Damaged, refused(bytes.copyOf(bytes.size - 30)).failure)
        assertEquals(GitFailure.Damaged, refused(bytes.copyOf().also { it[bytes.size - 25] = (it[bytes.size - 25] + 1).toByte() }).failure)
        assertEquals(GitFailure.Damaged, refused(byteArrayOf(1, 2, 3)).failure)
        assertEquals(GitFailure.Damaged, refused("PACK".encodeToByteArray() + byteArrayOf(0, 0, 0, 2, 0, 0, 0, 1)).failure)
        // A count far past what arrives is refused before anything is made for it.
        assertEquals(GitFailure.TooLarge, refused(bytes.copyOf().also { it[8] = 0x7f }).failure)
        assertEquals(GitFailure.TooLarge, refused(bytes, GitLimits(maxObjectBytes = 16)).failure)
        assertEquals(GitFailure.TooLarge, refused(bytes, GitLimits(maxObjectCount = 3)).failure)
    }

    private object Paths {
        fun name(path: String) = path.substringAfterLast('/')
    }
}
