package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.test.runTest

/** Housekeeping on every target and in memory: what is packed reads as it did, and what nothing reaches goes when told. */
class HousekeepingTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    /** Every object the references reach, each with its kind and size. */
    private suspend fun everything(repository: Repository): Map<ObjectId, String> {
        val found = HashMap<ObjectId, String>()
        val waiting = ArrayDeque(repository.references.all().map { it.id })
        while (waiting.isNotEmpty()) {
            val id = waiting.removeLast()
            if (id in found) continue
            when (val o = repository.objects.read(id)) {
                is Commit -> {
                    found[id] = "commit"
                    waiting += o.tree
                    waiting += o.parents
                }
                is Tag -> {
                    found[id] = "tag"
                    waiting += o.target
                }
                is Tree -> {
                    found[id] = "tree ${o.entries.size}"
                    o.entries.filter { it.mode != FileMode.Submodule }.forEach { waiting += it.id }
                }
                is Blob -> found[id] = "blob ${o.bytes.size}"
            }
        }
        return found
    }

    @Test
    fun a_commit_graph_of_every_commit_the_references_reach() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            val commits = everything(repository).filterValues { it == "commit" }.keys
            val result = repository.housekeeping.run()
            repository.close()
            assertTrue(result.commitGraphWritten, "$result")
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val graph = storage.open("$top/.git/objects/info/commit-graph")!!.let { file -> file.read(0, file.size.toInt()).also { file.close() } }
            assertEquals("CGPH", graph.decodeToString(0, 4))
            // The fanout's last count is how many commits it names.
            val named = (8 + (graph[6].toInt() + 1) * 12).let { start ->
                val at = start + 255 * 4
                ((graph[at].toInt() and 0xff) shl 24) or ((graph[at + 1].toInt() and 0xff) shl 16) or ((graph[at + 2].toInt() and 0xff) shl 8) or (graph[at + 3].toInt() and 0xff)
            }
            assertEquals(commits.size, named)
        }
    }

    @Test
    fun a_second_housekeeping_keeps_the_deltas_the_first_stored() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            val before = everything(repository)
            val first = repository.housekeeping.run()
            repository.close()

            // The second copies what the first stored, and reads as before; the third finds every delta afresh.
            val again = Repository.open(at(root), storage)
            val second = again.housekeeping.run()
            assertEquals(first.deltas, second.deltas, "$second")
            assertEquals(first.bytesAfter, second.bytesAfter, "$second")
            assertEquals(before, everything(again))
            val afresh = again.housekeeping.run(reuseDeltas = false)
            assertEquals(before.size, afresh.objectsPacked)
            again.close()
            val reopened = Repository.open(at(root), storage)
            assertEquals(before, everything(reopened))
            reopened.close()
        }
    }

    @Test
    fun packed_objects_read_as_they_did() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            val before = everything(repository)
            val references = repository.references.all().map { "${it.name} ${it.id}" }
            val unreached = repository.objects.insert(ObjectKind.Blob, "nothing reaches this\n".encodeToByteArray())

            val result = repository.housekeeping.run()
            assertEquals(before.size, result.objectsPacked, "$result")
            assertTrue(result.deltas > 0, "$result")
            assertTrue(result.bytesAfter < result.bytesBefore, "$result")
            repository.close()

            val reopened = Repository.open(at(root), storage)
            assertEquals(before, everything(reopened))
            assertEquals(references, reopened.references.all().map { "${it.name} ${it.id}" })
            assertTrue(reopened.objects.contains(unreached), "a new object nothing reaches stays")
            assertFalse(reopened.housekeeping.isNeeded())

            reopened.housekeeping.run(pruneOlderThan = Duration.ZERO)
            assertFalse(reopened.objects.contains(unreached), "and goes when nothing may wait")
            assertEquals(before, everything(reopened))
            reopened.close()
        }
    }
}
