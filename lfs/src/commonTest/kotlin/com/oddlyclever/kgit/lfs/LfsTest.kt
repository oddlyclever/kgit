package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Git LFS in memory, on every target. */
class LfsTest {
    @Test
    fun day_to_day() = runTest { everyday(MemoryStorage(), "/work") }

    @Test
    fun what_a_pointer_is() {
        val oid = "0123456789abcdef".repeat(4)
        val version = "version https://git-lfs.github.com/spec/v1"
        fun parsed(text: String) = LfsPointer.parse(text.encodeToByteArray())
        val pointer = LfsPointer(oid, 12)
        assertEquals("$version\noid sha256:$oid\nsize 12\n", pointer.text)
        // As git-lfs takes them.
        for (text in listOf(
            pointer.text, pointer.text.trimEnd(), pointer.text + "\n", pointer.text.replace("\n", "\r\n"), pointer.text.replace("size 12", "size 012"),
            pointer.text.replace("https://git-lfs.github.com/spec/v1", "http://git-media.io/v/2"),
            "$version\next-0-foo sha256:$oid\noid sha256:$oid\nsize 12\n",
        )) assertEquals(pointer, parsed(text), text)
        for (text in listOf(
            "", "hello\n", "$version\nsize 12\noid sha256:$oid\n", "$version\noid sha256:$oid\nsize -1\n", "$version\noid sha256:$oid\nsize 12\nmore\n",
            "$version\noid sha256:${oid.uppercase()}\nsize 12\n", "$version\noid sha256:${oid.drop(1)}\nsize 12\n", "$version\noid sha256:$oid\n",
            "version https://example.com/v1\noid sha256:$oid\nsize 12\n", "$version\noid sha256:$oid\nsize 99999999999999999999\n",
            pointer.text + " ".repeat(1024),
        )) assertNull(parsed(text), text)
        assertFailsWith<IllegalArgumentException> { LfsPointer("../../etc", 1) }
        assertFailsWith<IllegalArgumentException> { LfsPointer(oid, -1) }
    }

    @Test
    fun what_is_a_pointer_already_is_stored_as_it_is() = runTest {
        Work(MemoryStorage(), "/work").start().run {
            val pointer = LfsPointer("ab".repeat(32), 100)
            val extended = pointer.text.replace("oid", "ext-0-foo sha256:${"cd".repeat(32)}\noid")
            write("pointer.bin", pointer.text)
            write("extended.bin", extended)
            write("empty.bin", "")
            repository.index.stage("")
            assertEquals(pointer.text, staged("pointer.bin"))
            assertEquals("", staged("empty.bin"))
            assertEquals(extended, staged("extended.bin"))
            assertNull(storage.kind("$top/.git/lfs"))
            // What an extension changed stays a pointer, even where a file of its name is there.
            repository.checkout.restore("")
            assertEquals(extended, read("extended.bin")!!.decodeToString())
            assertContentEquals(ByteArray(0), read("empty.bin"))
            assertEquals(listOf("extended.bin", "pointer.bin"), Lfs().pointers(repository).map { it.path })
        }
    }

    @Test
    fun a_file_committed_without_lfs_is_checked_out_as_it_is() = runTest {
        Work(MemoryStorage(), "/work").start().run {
            write("plain.bin", "stored whole\n")
            val without = open(filters = emptyArray())
            without.skippedFilters = setOf("lfs")
            without.index.stage("plain.bin")
            storage.remove("$top/plain.bin")
            repository.checkout.restore("plain.bin")
            assertEquals("stored whole\n", read("plain.bin")!!.decodeToString())
            assertEquals(emptyList(), Lfs().pointers(repository))
        }
    }

    @Test
    fun the_folder_lfs_storage_names() = runTest {
        for ((setting, folder) in listOf("media" to "/work/.git/media", "/elsewhere/lfs/" to "/elsewhere/lfs", "" to "/work/.git/lfs")) {
            Work(MemoryStorage(), "/work", "[lfs]\n\tstorage = \"$setting\"\n").start().run {
                val bytes = Random(4).nextBytes(5000)
                put("large.bin", bytes)
                repository.index.stage("large.bin")
                val pointer = pointerTo(bytes)
                assertNotNull(storage.kind("$folder/objects/${pointer.oid.take(2)}/${pointer.oid.substring(2, 4)}/${pointer.oid}"), "$setting: $folder")
                storage.remove("$top/large.bin")
                repository.checkout.restore("large.bin")
                assertContentEquals(bytes, read("large.bin"))
            }
        }
    }

    @Test
    fun a_failure_part_way_leaves_nothing_behind() = runTest {
        val memory = MemoryStorage()
        val bytes = Random(5).nextBytes(900_000)
        val large = 300_000
        // Storage that is full once more than [large] bytes go into one file.
        var full = false
        val storage = object : WritableGitStorage by memory {
            override suspend fun create(path: String): GitOutput {
                val output = memory.create(path)
                var written = 0
                return object : GitOutput by output {
                    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
                        written += to - from
                        if (full && written > large) throw GitException(GitFailure.Storage, "full")
                        output.write(bytes, from, to)
                    }
                }
            }
        }
        Work(storage, "/work").start().run {
            put("large.bin", bytes)
            full = true
            assertEquals("full", assertFailsWith<GitException> { repository.index.stage("large.bin") }.message)
            assertEquals(emptyList(), leftovers())
            assertNull(storage.kind("$top/${kept(pointerTo(bytes))}"))
            full = false
            repository.index.stage("large.bin")
            write("large.bin", "small\n")
            full = true
            assertFailsWith<GitException> { repository.checkout.restore("large.bin") }
            assertEquals("small\n", read("large.bin")!!.decodeToString())
            assertEquals(emptyList(), leftovers())
        }
    }

    @Test
    fun two_filters_of_one_name_are_refused() = runTest {
        Work(MemoryStorage(), "/work").start().run {
            assertFailsWith<IllegalArgumentException> { Repository.open(top, storage, filters = listOf(Lfs(), Lfs())) }
            assertTrue(repository.filters.single() is Lfs)
        }
    }
}
