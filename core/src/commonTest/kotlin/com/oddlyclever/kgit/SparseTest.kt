package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.IndexFile
import com.oddlyclever.kgit.internal.RawEntry
import com.oddlyclever.kgit.internal.SparseRules
import com.oddlyclever.kgit.internal.SplitLink
import com.oddlyclever.kgit.internal.readWhole
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Sparse checkout on every target and in memory: what the patterns keep, a checkout made sparse and whole again, a
 * sparse index written and read back whole, and a split index's entries put together.
 */
class SparseTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    @Test
    fun cone_and_pattern_rules_keep_what_git_keeps() {
        val cone = SparseRules.cone(listOf("a/b", "d", "a/b/c"))
        assertEquals(listOf("a/b", "d"), cone.directories())
        assertEquals("/*\n!/*/\n/a/\n!/a/*/\n/a/b/\n/d/\n", SparseRules.coneText(listOf("a/b", "d")))
        for (kept in listOf("top.txt", "a/1.txt", "a/b/2.txt", "a/b/c/3.txt", "d/4.txt", "d/e/5.txt")) assertTrue(cone.includes(kept), kept)
        for (out in listOf("c/3.txt", "a/x/1.txt", "e/f.txt")) assertFalse(cone.includes(out), out)
        assertTrue(cone.outsideCone("c"))
        assertFalse(cone.outsideCone("a"))
        assertFalse(cone.outsideCone("a/b/c"))

        // The same file read back is in cone form.
        val read = SparseRules.read(SparseRules.coneText(listOf("a/b", "d")), cone = true, ignoreCase = false)
        assertTrue(read.cone)
        assertEquals(listOf("a/b", "d"), read.directories())

        val patterns = SparseRules.read("/*.txt\na/\n!a/b/\n", cone = false, ignoreCase = false)
        assertTrue(patterns.includes("top.txt"))
        assertTrue(patterns.includes("a/1.txt"))
        assertFalse(patterns.includes("a/b/2.txt"))
        assertFalse(patterns.includes("d/4.txt"))
        // A file asked to be read in cone mode that is not in cone form is read as patterns, as git falls back.
        assertFalse(SparseRules.read("/*.txt\n", cone = true, ignoreCase = false).cone)
    }

    @Test
    fun a_checkout_made_sparse_and_whole_again() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            repository.checkout.switchTo("main")
            val top = at(root).trimEnd('/')
            val all = repository.index.entries().map { it.path }
            val directories = all.filter { '/' in it }.map { it.substringBefore('/') }.distinct().sorted()
            if (directories.size < 2) return@everywhere
            val kept = directories.first()

            val result = repository.sparseCheckout.set(listOf(kept))
            assertEquals(emptyList(), result.left)
            assertEquals(listOf(kept), repository.sparseCheckout.list())
            for (entry in repository.index.entries()) {
                val shouldBe = '/' !in entry.path || entry.path.startsWith("$kept/")
                assertEquals(!shouldBe, entry.skipWorktree, "${entry.path} kept=$kept mode=${entry.mode} dirs=$directories")
                assertEquals(shouldBe, storage.stat("$top/${entry.path}") != null, entry.path)
            }
            assertTrue(repository.index.status().files.isEmpty())

            // Kept in the index as single directory entries, and read back whole.
            repository.sparseCheckout.set(listOf(kept), sparseIndex = true)
            val raw = IndexFile.read(storage.readWhole("$top/.git/index", GitLimits())!!, GitLimits())
            assertTrue(raw.sparse)
            assertTrue(raw.entries.any { it.isSparseDirectory })
            assertEquals(all, repository.index.entries().map { it.path })

            repository.sparseCheckout.disable()
            assertFalse(repository.sparseCheckout.isEnabled())
            for (entry in repository.index.entries()) {
                assertFalse(entry.skipWorktree, entry.path)
                assertTrue(storage.stat("$top/${entry.path}") != null, entry.path)
            }
            assertTrue(repository.index.status().files.isEmpty())
            repository.close()
        }
    }

    @Test
    fun a_split_index_is_written_and_read_back() {
        val id = ObjectId.parse("0123456789abcdef0123456789abcdef01234567")
        fun entry(path: String, size: Int = 1) = RawEntry(path.encodeToByteArray(), RawEntry.modeOf(FileMode.File), id, 0, size = size)
        val shared = IndexFile(2, listOf(entry("a"), entry("b"), entry("c")))
        val written = shared.write()
        assertEquals(shared.checksum(written), ObjectId.fromBytes(written, written.size - ObjectId.SIZE))
        // b replaced, with no path, c deleted, d added.
        val own = IndexFile(2, listOf(entry("b", size = 2).copy(path = ByteArray(0)), entry("d")), link = SplitLink(shared.checksum(written), setOf(2), listOf(1)))
        val read = IndexFile.read(own.write(), GitLimits())
        assertEquals(listOf(1), read.link!!.replaced)
        assertEquals(setOf(2), read.link!!.deleted)
        assertContentEquals(ByteArray(0), read.entries[0].path)
        assertEquals(2, read.entries[0].size)
        assertNull(IndexFile.read(written, GitLimits()).link)
    }
}
