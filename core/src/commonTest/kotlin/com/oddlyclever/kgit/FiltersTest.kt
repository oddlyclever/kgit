package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.LfsPointer
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/** Files `.gitattributes` puts under a filter, which kgit does not run and so does not store, on every target. */
class FiltersTest {
    private val me = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_700_500_000), 0)
    private val pointer = "version https://git-lfs.github.com/spec/v1\noid sha256:${"4d7a2146".repeat(8)}\nsize 12345\n"

    private class Work(val repository: Repository, private val storage: WritableGitStorage, private val top: String) {
        suspend fun write(path: String, text: String) = storage.replace("$top/$path", text.encodeToByteArray())
        suspend fun remove(path: String) = storage.remove("$top/$path")
        suspend fun read(path: String) = storage.open("$top/$path")?.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
        suspend fun entry(path: String) = repository.index.entries().singleOrNull { it.path == path }
        suspend fun stored(path: String) = (repository.objects.read(entry(path)!!.id) as Blob).bytes.decodeToString()
        suspend fun refused(call: suspend () -> Unit): String {
            val before = repository.index.entries().map { "${it.path} ${it.id}" }
            val failure = assertFailsWith<GitException> { call() }
            assertEquals(GitFailure.Unsupported, failure.failure, failure.message)
            assertEquals(before, repository.index.entries().map { "${it.path} ${it.id}" }, "the index changed")
            return failure.message!!
        }
    }

    private fun work(check: suspend Work.() -> Unit) = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            Work(repository, storage as WritableGitStorage, top).apply {
                write(".gitattributes", "*.bin filter=lfs diff=lfs merge=lfs -text\n*.key filter=crypt\n")
                repository.index.stage(".gitattributes")
                repository.commits.create("Filters", me, me)
                check()
            }
            repository.close()
        }
    }

    @Test
    fun a_file_under_a_filter_is_not_staged() = work {
        write("large.bin", "not a pointer\n")
        write("secret.key", "do not tell\n")
        write("plain.txt", "plain\n")
        val said = refused { repository.index.stage("") }
        assertTrue("large.bin (filter=lfs)" in said && "secret.key (filter=crypt)" in said, said)
        assertFalse("plain.txt" in said, said)
        refused { repository.index.stage("plain.txt", "large.bin") }
        refused { repository.index.stage("secret.key") }
        // What was refused was not written among the objects either.
        val blob = repository.objects.idOf(ObjectKind.Blob, "do not tell\n".encodeToByteArray())
        assertFalse(repository.objects.contains(blob))
        repository.index.stage("plain.txt")
        assertEquals("plain\n", stored("plain.txt"))
    }

    @Test
    fun a_pointer_is_staged_and_so_is_a_removal() = work {
        write("large.bin", pointer)
        write("empty.bin", "")
        repository.index.stage("")
        assertEquals(pointer, stored("large.bin"))
        assertEquals("", stored("empty.bin"))
        repository.commits.create("Pointer", me, me)
        // The same text is no pointer to another filter.
        write("large.key", pointer)
        refused { repository.index.stage("large.key") }

        // The file itself in place of the pointer, and then gone.
        write("large.bin", "the large file\n")
        refused { repository.index.stage("large.bin") }
        assertEquals(pointer, stored("large.bin"))
        repository.checkout.restore("large.bin")
        repository.index.stage("large.bin")
        assertEquals(pointer, stored("large.bin"))
    }

    @Test
    fun the_application_can_do_without_a_filter() = work {
        write("large.bin", "large\n")
        write("secret.key", "secret\n")
        repository.skippedFilters = setOf("lfs")
        refused { repository.index.stage("") }
        repository.index.stage("large.bin")
        assertEquals("large\n", stored("large.bin"))
        repository.commits.create("Large", me, me)

        // Taken back: what is stored already is staged as before, and a change to it is not.
        repository.skippedFilters = emptySet()
        write("large.bin", "large\n")
        repository.index.stage("large.bin")
        assertEquals("large\n", stored("large.bin"))
        write("large.bin", "larger\n")
        refused { repository.index.stage("large.bin") }
    }

    @Test
    fun a_file_under_a_filter_is_not_stashed() = work {
        write("large.bin", pointer)
        write("notes.txt", "one\n")
        repository.index.stage("large.bin", "notes.txt")
        repository.commits.create("Pointer", me, me)
        write("large.bin", "the large file\n")
        write("notes.txt", "two\n")
        write("new.key", "secret\n")
        assertTrue("large.bin (filter=lfs)" in refused { repository.stash.push(person = me) })
        refused { repository.stash.push(untracked = true, paths = listOf("new.key"), person = me) }
        val lines = repository.stash.choices(listOf("large.bin"))
        refused { repository.stash.push(chosen = lines, person = me) }
        assertEquals("the large file\n", read("large.bin"))
        assertEquals("two\n", read("notes.txt"))
        assertTrue(repository.stash.list().isEmpty())

        repository.stash.push(paths = listOf("notes.txt"), person = me)!!
        assertEquals("one\n", read("notes.txt"))
        assertEquals("the large file\n", read("large.bin"))
        repository.skippedFilters = setOf("lfs", "crypt")
        val stash = repository.stash.push(untracked = true, person = me)!!
        assertContentEquals("the large file\n".encodeToByteArray(), repository.files.read(stash.id, "large.bin").bytes)
        assertEquals(pointer, read("large.bin"))
    }

    @Test
    fun attributes_deleted_and_not_staged_still_count() = work {
        write("other.bin", "other\n")
        remove(".gitattributes")
        refused { repository.index.stage("other.bin") }
        refused { repository.index.stage("") }
        // Once the removal is staged there is no filter any more.
        repository.index.stage(".gitattributes")
        repository.index.stage("other.bin")
        assertEquals("other\n", stored("other.bin"))
    }

    @Test
    fun what_a_pointer_is() {
        fun pointer(text: String) = LfsPointer.isStoredAsItIs(text.encodeToByteArray())
        val oid = "oid sha256:${"0123456789abcdef".repeat(4)}"
        val version = "version https://git-lfs.github.com/spec/v1"
        assertTrue(pointer(""))
        assertTrue(pointer("$version\n$oid\nsize 0\n"))
        assertTrue(pointer("$version\next-0-foo sha256:${"0".repeat(64)}\n$oid\nsize 10\n"))
        // git-lfs is no stricter than this, and stores each unchanged.
        assertTrue(pointer("$version\n$oid\nsize 10"))
        assertTrue(pointer("$version\r\n$oid\r\nsize 10\r\n"))
        assertTrue(pointer("$version\n$oid\nsize 010\n\n"))
        assertTrue(pointer("version http://git-media.io/v/2\n$oid\nsize 10\n"))
        assertFalse(pointer("$version\n$oid\nsize -10\n"))
        assertFalse(pointer("$version\n${oid.uppercase()}\nsize 10\n"))
        assertFalse(pointer("$version\nsize 10\n$oid\n"))
        assertFalse(pointer("$version\n$oid\nsize 10\nand more\n"))
        assertFalse(pointer("$version\n${oid.dropLast(1)}\nsize 10\n"))
        assertFalse(pointer("$version\nnote\n$oid\nsize 10\n"))
        assertFalse(pointer("version https://example.com/spec/v1\n$oid\nsize 10\n"))
        assertFalse(pointer("$oid\nsize 10\n"))
    }
}
