package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Place
import com.oddlyclever.kgit.fixtures.withPlace
import com.oddlyclever.kgit.internal.Paths
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** What every storage promises, asked of memory and of the platform's own. */
class StorageTest {

    private class Memory : Place {
        override val storage = MemoryStorage()
        override val root = ""
        override suspend fun makeDirectory(path: String) = storage.putDirectory("/$path")
        override suspend fun write(path: String, bytes: ByteArray) = storage.put("/$path", bytes)
    }

    private fun everywhere(check: suspend (Place) -> Unit) = runTest {
        check(Memory())
        withPlace(check)
    }

    @Test
    fun what_is_there_and_what_is_not() = everywhere { place ->
        place.makeDirectory("a")
        place.makeDirectory("a/empty")
        place.write("a/file é.txt", byteArrayOf(1))
        val (storage, root) = place.storage to place.root
        assertEquals(StorageKind.Directory, storage.kind("$root/a"))
        assertEquals(StorageKind.File, storage.kind("$root/a/file é.txt"))
        assertEquals(setOf("empty", "file é.txt"), storage.list("$root/a").toSet())
        assertEquals(emptyList(), storage.list("$root/a/empty"))
        assertEquals("$root/a/file é.txt", storage.realPath("$root/./a/empty/../file é.txt"))
        assertEquals("$root/a", storage.realPath("$root/a/"))
        for (path in listOf("$root/b", "$root/a/b", "$root/b/c", "$root/a/file é.txt/b")) {
            assertNull(storage.kind(path), path)
            assertNull(storage.realPath(path), path)
            assertNull(storage.open(path), path)
            assertEquals(emptyList(), storage.list(path), path)
        }
        assertNull(storage.open("$root/a"), "a directory opened as a file")
        assertEquals(emptyList(), storage.list("$root/a/file é.txt"))
    }

    @Test
    fun any_part_of_a_file() = everywhere { place ->
        val bytes = ByteArray(100_000) { (it * 31 + (it shr 8)).toByte() }
        place.write("file", bytes)
        place.write("empty", ByteArray(0))
        val file = assertNotNull(place.storage.open("${place.root}/file"))
        assertEquals(100_000, file.size)
        for ((from, count) in listOf(0 to 100_000, 0 to 1, 1 to 2, 99_999 to 1, 12_345 to 54_321, 50_000 to 0)) {
            assertContentEquals(bytes.copyOfRange(from, from + count), file.read(from.toLong(), count), "$count from $from")
        }
        assertContentEquals(bytes.copyOfRange(99_990, 100_000), file.read(99_990, 500), "past the end")
        assertEquals(0, file.read(100_000, 10).size)
        assertEquals(0, file.read(5_000_000_000, 10).size)
        file.close()
        file.close()
        assertNotNull(place.storage.open("${place.root}/empty")).let {
            assertEquals(0, it.size)
            assertEquals(0, it.read(0, 10).size)
            it.close()
        }
    }

    @Test
    fun links_are_told_apart_and_followed_only_when_opened() = runTest {
        withPlace { place ->
            place.makeDirectory("directory")
            place.write("directory/file", byteArrayOf(1, 2))
            if (!place.link("to-file", "${place.root}/directory/file")) return@withPlace
            place.link("to-directory", "${place.root}/directory")
            place.link("to-nothing", "${place.root}/none")
            place.link("to-itself", "${place.root}/to-itself")
            val (storage, root) = place.storage to place.root
            for (name in listOf("to-file", "to-directory", "to-nothing", "to-itself")) assertEquals(StorageKind.SymbolicLink, storage.kind("$root/$name"), name)
            assertEquals("$root/directory/file", storage.realPath("$root/to-directory/file"))
            assertEquals(StorageKind.File, storage.kind("$root/to-directory/file"))
            assertNull(storage.realPath("$root/to-nothing"))
            assertEquals(2, assertNotNull(storage.open("$root/to-file")).also { it.close() }.size)
            assertNull(storage.open("$root/to-nothing"))
            assertEquals(listOf("file"), storage.list("$root/to-directory"))
        }
    }

    @Test
    fun memory_keeps_files_and_directories_apart() {
        val storage = MemoryStorage()
        storage.put("a/b", ByteArray(1))
        assertFailsWith<IllegalArgumentException> { storage.put("/a", ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { storage.put("a/b/c", ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { storage.putDirectory("a/b") }
    }

    @Test
    fun paths_as_text() {
        assertEquals(listOf("/a", "/", null), listOf("/a/b", "/a", "/").map(Paths::parent))
        assertEquals(listOf("C:/a", "C:/", null), listOf("C:/a/b", "C:/a", "C:/").map(Paths::parent))
        assertEquals("/c", Paths.normal("/a/./b/../../../c/"))
        assertEquals(listOf("/a/b", "/b", "C:/b", "/b"), listOf(Paths.resolve("/a", "b"), Paths.resolve("/a", "/b"), Paths.resolve("/a", "C:/b"), Paths.resolve("/", "b")))
        for (path in listOf("C:/r/.git/refs/heads/CON", "nul", "a/com1.txt", "a/Aux /b", "LPT9", "com\u00b9")) assertTrue(Paths.namesWindowsDevice(path), path)
        for (path in listOf("C:/r/.git/refs/heads/console", "com", "com10", "a.con", "auxiliary")) assertFalse(Paths.namesWindowsDevice(path), path)
    }

    @Test
    fun writing_as_git_writes() = everywhere { place ->
        val storage = place.storage as WritableGitStorage
        val root = place.root
        storage.makeDirectory("$root/w/deep/er")
        storage.makeDirectory("$root/w/deep/er")
        assertEquals(StorageKind.Directory, storage.kind("$root/w/deep/er"))

        val lock = storage.create("$root/w/name.lock")
        lock.write("hello, ".encodeToByteArray())
        lock.write("xxworld".encodeToByteArray(), 2, 7)
        lock.close()
        lock.close()
        // A lock file is a lock: a second one cannot be made where the first is.
        val refused = assertFailsWith<GitException> { storage.create("$root/w/name.lock") }
        assertEquals(GitFailure.Storage, refused.failure)

        storage.move("$root/w/name.lock", "$root/w/name")
        assertNull(storage.kind("$root/w/name.lock"))
        assertEquals("hello, world", storage.open("$root/w/name")!!.let { file -> file.read(0, 100).decodeToString().also { file.close() } })

        // Moving over a file replaces it, while a reader that had it open keeps what it read.
        val reader = storage.open("$root/w/name")!!
        storage.create("$root/w/other").apply { write(byteArrayOf(7, 8, 9)); close() }
        storage.move("$root/w/other", "$root/w/name")
        assertContentEquals(byteArrayOf(7, 8, 9), storage.open("$root/w/name")!!.let { file -> file.read(0, 10).also { file.close() } })
        reader.close()

        storage.create("$root/w/empty").close()
        assertEquals(0L, storage.open("$root/w/empty")!!.let { file -> file.size.also { file.close() } })

        storage.remove("$root/w/name")
        storage.remove("$root/w/name")
        storage.remove("$root/w/empty")
        assertNull(storage.kind("$root/w/name"))
        assertFailsWith<GitException> { storage.remove("$root/w/deep") }
        storage.remove("$root/w/deep/er")
        storage.remove("$root/w/deep")
        assertEquals(emptyList(), storage.list("$root/w"))
        assertFailsWith<GitException> { storage.create("$root/w/not/there") }
    }
}
