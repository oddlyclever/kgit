package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.Bits
import com.oddlyclever.kgit.internal.PackBitmap
import com.oddlyclever.kgit.internal.Positions
import com.oddlyclever.kgit.internal.nameHash
import com.oddlyclever.kgit.internal.positions
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.replace
import com.oddlyclever.kgit.internal.toSend
import com.oddlyclever.kgit.internal.walkReachable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Bitmap indexes on every target and in memory: written by housekeeping, read back, and counted with. */
class BitmapsTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    private val none = object : Positions {
        override val count = 0
        override fun positionOf(id: ObjectId) = -1
        override fun addReachable(position: Int, into: Bits) = false
    }

    private suspend fun reached(repository: Repository, bitmap: PackBitmap?, starts: List<ObjectId>): Set<ObjectId> {
        val found = walkReachable(repository.objects, bitmap?.positions() ?: none, starts, emptySet(), missingAllowed = false)
        return buildSet {
            found.bits.forEach { add(bitmap!!.idAt(it)) }
            addAll(found.outside.keys)
        }
    }

    @Test
    fun housekeeping_writes_a_bitmap_that_counts_as_a_walk_does() = runTest {
        everyday.everywhere { storage, root ->
            val writable = storage as WritableGitStorage
            val config = "${at(root).trimEnd('/')}/.git/config"
            val text = storage.readWhole(config, GitLimits())!!.decodeToString()
            writable.replace(config, "$text[repack]\n\twriteBitmaps = true\n".encodeToByteArray())

            val repository = Repository.open(at(root), storage)
            val result = repository.housekeeping.run()
            assertTrue(result.bitmapWritten, "$result")
            repository.close()

            val reopened = Repository.open(at(root), storage)
            val (_, bitmap) = assertNotNull(reopened.objects.bitmap())
            assertTrue(bitmap.commitsWithBitmaps > 0)
            val tips = reopened.references.all().map { it.id }
            val walked = reached(reopened, null, tips)
            assertEquals(walked, reached(reopened, bitmap, tips))
            assertEquals(walked.size, bitmap.count)
            for (tip in tips) assertEquals(reached(reopened, null, listOf(tip)), reached(reopened, bitmap, listOf(tip)), "$tip")

            // Every kind as the objects say, and the hash of each tree's and file's path.
            for (id in walked) {
                val position = bitmap.positionOf(id)
                assertEquals(id, bitmap.idAt(position))
                val kind = when (reopened.objects.read(id)) {
                    is Commit -> ObjectKind.Commit
                    is Tree -> ObjectKind.Tree
                    is Blob -> ObjectKind.Blob
                    is Tag -> ObjectKind.Tag
                }
                assertEquals(kind, bitmap.kindAt(position))
            }
            val head = reopened.objects.read(reopened.resolve("HEAD")) as Commit
            val top = reopened.objects.read(head.tree) as Tree
            for (entry in top.entries.filter { it.mode != FileMode.Directory && it.mode != FileMode.Submodule }) {
                assertEquals(nameHash(entry.name), bitmap.nameHashAt(bitmap.positionOf(entry.id)), entry.name)
            }

            // A push counted with it sends what the newest commit reaches and its parent does not.
            if (head.parents.isNotEmpty()) {
                val parent = head.parents.first()
                val sent = toSend(reopened.objects, listOf(head.id), listOf(parent), emptySet()).map { it.id }.toSet()
                assertEquals(reached(reopened, null, listOf(head.id)) - reached(reopened, null, listOf(parent)), sent)
            }
            reopened.close()
        }
    }

    @Test
    fun a_damaged_bitmap_is_not_used() = runTest {
        everyday.everywhere { storage, root ->
            val writable = storage as WritableGitStorage
            val config = "${at(root).trimEnd('/')}/.git/config"
            val text = storage.readWhole(config, GitLimits())!!.decodeToString()
            writable.replace(config, "$text[repack]\n\twriteBitmaps = true\n".encodeToByteArray())
            Repository.open(at(root), storage).let { it.housekeeping.run(); it.close() }
            val pack = storage.list("${at(root).trimEnd('/')}/.git/objects/pack").single { it.endsWith(".bitmap") }
            val path = "${at(root).trimEnd('/')}/.git/objects/pack/$pack"
            val good = storage.readWhole(path, GitLimits())!!
            writable.replace(path, good.copyOf().also { it[good.size / 2] = (it[good.size / 2].toInt() xor 1).toByte() })
            val repository = Repository.open(at(root), storage)
            assertNull(repository.objects.bitmap())
            // And counting a push still works, without it.
            val head = repository.objects.read(repository.resolve("HEAD")) as Commit
            assertTrue(toSend(repository.objects, listOf(head.id), emptyList(), emptySet()).isNotEmpty())
            repository.close()
        }
    }
}
