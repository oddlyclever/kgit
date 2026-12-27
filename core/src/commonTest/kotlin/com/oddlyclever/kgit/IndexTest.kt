package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.working
import com.oddlyclever.kgit.internal.Deflater
import com.oddlyclever.kgit.internal.Inflater
import com.oddlyclever.kgit.internal.Wildmatch
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** The index and the status of a working tree git left part way through some work, on every target and in memory. */
class IndexTest {
    private fun inRepository(root: String) = if (root.isEmpty()) "/" else root

    @Test
    fun status_is_what_git_said() = runTest {
        working.everywhere { storage, root ->
            val repository = Repository.open(inRepository(root), storage)
            assertEquals(working.answer("status"), repository.index.status(StatusOptions(ignored = true)).toString())
            assertFalse(repository.index.status().isClean)
            repository.close()
        }
    }

    @Test
    fun entries_are_what_git_listed_in_every_version() = runTest {
        working.everywhere { storage, root ->
            val expected = working.answer("entries").lines().filter(String::isNotBlank).map { it.replace('\t', ' ') }
            for (version in listOf(null, "v3", "v4")) {
                if (version != null) {
                    val writable = storage as WritableGitStorage
                    writable.remove("${inRepository(root).trimEnd('/')}/.git/index")
                    writable.create("${inRepository(root).trimEnd('/')}/.git/index").apply { write(Base64.decode(working.answer(version))); close() }
                }
                val repository = Repository.open(inRepository(root), storage)
                assertEquals(expected, repository.index.entries().map { "${mode(it.mode)} ${it.id} ${it.stage} ${it.path}" }, "index $version")
                assertTrue(repository.index.entries().single { it.path == "later.txt" }.intentToAdd)
                assertEquals(working.answer("status"), repository.index.status(StatusOptions(ignored = true)).toString(), "index $version")
                repository.close()
            }
        }
    }

    @Test
    fun staging_and_unstaging() = runTest {
        working.everywhere { storage, root ->
            val repository = Repository.open(inRepository(root), storage)
            repository.index.stage("docs/b.txt", "gone.txt", "src/main.c")
            repository.index.unstage("README.md")
            val status = repository.index.status().toString().lines()
            assertTrue("A. docs/b.txt" in status, "$status")
            assertTrue("D. gone.txt" in status, "$status")
            assertTrue("M. src/main.c" in status, "$status")
            assertTrue(".M README.md" in status, "$status")
            assertFalse(status.any { it.endsWith(" docs/b.txt") && it.startsWith("??") })
            // A conflict is resolved by staging what is there.
            repository.index.stage("clash.txt")
            assertTrue("M. clash.txt" in repository.index.status().toString().lines())
            assertTrue(repository.index.status().conflicted.isEmpty())
            repository.close()
        }
    }

    @Test
    fun what_is_compressed_inflates_to_itself() {
        val random = Random(3)
        for (input in listOf(ByteArray(0), "a".encodeToByteArray(), "abcabcabcabc".repeat(5000).encodeToByteArray(), random.nextBytes(70_000))) {
            val compressed = Deflater.zlib(input)
            val inflater = Inflater(input.size + 1)
            inflater.feed(compressed, 0, compressed.size)
            assertTrue(inflater.finished)
            assertContentEquals(input, inflater.output.copyOf(inflater.size))
        }
    }

    @Test
    fun patterns_match_as_git_matches_them() {
        fun m(pattern: String, text: String) = Wildmatch.matches(pattern.encodeToByteArray(), text.encodeToByteArray(), pathname = true)
        assertTrue(m("*.log", "a.log"))
        assertFalse(m("*.log", "dir/a.log"))
        assertTrue(m("**/a.log", "dir/sub/a.log"))
        assertTrue(m("**/a.log", "a.log"))
        assertTrue(m("dir/**", "dir/a/b"))
        assertTrue(m("a/**/b", "a/b"))
        assertTrue(m("a/**/b", "a/x/y/b"))
        assertFalse(m("a/*/b", "a/x/y/b"))
        assertTrue(m("[a-c]x", "bx"))
        assertFalse(m("[!a-c]x", "bx"))
        assertTrue(m("[[:digit:]]*", "7up"))
        assertTrue(m("\\*", "*"))
        assertFalse(m("?", "/"))
        assertTrue(m("[]]", "]"))
    }

    private fun mode(mode: FileMode) = when (mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "040000"
    }
}
