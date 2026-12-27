package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.Blob
import com.oddlyclever.kgit.Change
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.StashApplied
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

internal val me = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_700_500_000), 0)

/** A new repository in [storage] at [top], whose `.bin` files are under Git LFS. */
internal class Work(val storage: WritableGitStorage, val top: String, private val config: String = "", private val network: GitNetwork? = null, private val lfs: Lfs = Lfs()) {
    lateinit var repository: Repository

    suspend fun start(): Work {
        for (directory in listOf("objects", "refs/heads")) storage.makeDirectory("$top/.git/$directory")
        put(".git/HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        put(".git/config", "[core]\n\trepositoryformatversion = 0\n\tbare = false\n$config".encodeToByteArray())
        repository = open()
        write(".gitattributes", "*.bin filter=lfs diff=lfs merge=lfs -text\n")
        repository.index.stage(".gitattributes")
        repository.commits.create("Attributes", me, me)
        return this
    }

    /** With less room for an object than the large files here take. */
    suspend fun open(vararg filters: Lfs = arrayOf(lfs)) = Repository.open(top, storage, GitLimits(maxObjectBytes = 1024 * 1024), network, filters = filters.toList())

    suspend fun put(path: String, bytes: ByteArray) {
        storage.makeDirectory("$top/$path".substringBeforeLast('/'))
        storage.remove("$top/$path")
        storage.create("$top/$path").apply { write(bytes); close() }
    }

    suspend fun write(path: String, text: String) = put(path, text.encodeToByteArray())

    suspend fun read(path: String): ByteArray? = storage.open("$top/$path")?.let { file -> file.read(0, file.size.toInt()).also { file.close() } }

    suspend fun staged(path: String): String {
        val entry = repository.index.entries().single { it.path == path && it.stage == 0 }
        return (repository.objects.read(entry.id) as Blob).bytes.decodeToString()
    }

    fun kept(pointer: LfsPointer, folder: String = "lfs") = ".git/$folder/objects/${pointer.oid.take(2)}/${pointer.oid.substring(2, 4)}/${pointer.oid}"

    suspend fun leftovers(): List<String> = storage.list("$top/.git/lfs/tmp") + storage.list("$top/.git/lfs/incomplete") + storage.list(top).filter { it.startsWith(".kgit-") }

    suspend fun status(): String = repository.index.status().toString()
}

internal fun pointerTo(bytes: ByteArray) = LfsPointer(Sha256().apply { update(bytes) }.hex(), bytes.size.toLong())

/** What an application does with large files from day to day, in [storage] at [top], which is a new folder. */
internal suspend fun everyday(storage: WritableGitStorage, top: String) = Work(storage, top).start().run {
    val one = Random(1).nextBytes(3 * 1024 * 1024 + 17)
    val two = Random(2).nextBytes(2 * 1024 * 1024)
    val first = pointerTo(one)
    val second = pointerTo(two)

    // Staged as a pointer, and kept.
    put("art/large.bin", one)
    write("notes.txt", "notes\n")
    repository.index.stage("")
    assertEquals(first.text, staged("art/large.bin"))
    assertContentEquals(one, read(kept(first)))
    assertEquals("notes\n", staged("notes.txt"))
    val a = repository.commits.create("One", me, me).id
    assertTrue(repository.index.status().isClean, status())

    // Changed: status and the difference say so, and keep nothing.
    put("art/large.bin", two)
    assertEquals(Change.Modified, repository.index.status().files.single().unstaged)
    val lines = repository.differences.lines(repository.differences.unstaged().single()).hunks.single().lines
    assertTrue(lines.any { it.text == "oid sha256:${second.oid}" }, "$lines")
    assertNull(read(kept(second)))
    repository.index.stage("art")
    val b = repository.commits.create("Two", me, me).id

    // Checked out as itself, back and forth.
    repository.checkout.switchTo("$a")
    assertContentEquals(one, read("art/large.bin"))
    assertTrue(repository.index.status().isClean, status())
    repository.checkout.switchTo("$b")
    assertContentEquals(two, read("art/large.bin"))

    // Set aside and brought back.
    val three = Random(3).nextBytes(1500)
    put("art/large.bin", three)
    put("new.bin", one)
    val stash = repository.stash.push(untracked = true, person = me)!!
    assertContentEquals(two, read("art/large.bin"))
    assertNull(read("new.bin"))
    assertEquals(pointerTo(three).text, repository.files.read(stash.id, "art/large.bin").text())
    assertEquals(StashApplied.Applied, repository.stash.pop())
    assertContentEquals(three, read("art/large.bin"))
    assertContentEquals(one, read("new.bin"))
    storage.remove("$top/new.bin")

    // One change chosen of those there are.
    val stashed = repository.stash.push(chosen = repository.stash.choices(listOf("art/large.bin")), person = me)!!
    assertEquals(pointerTo(three).text, repository.files.read(stashed.id, "art/large.bin").text())
    assertContentEquals(two, read("art/large.bin"))
    repository.stash.drop()
    storage.remove("$top/art/large.bin")
    repository.stash.push(chosen = repository.stash.choices(listOf("art/large.bin")), person = me)!!
    assertContentEquals(two, read("art/large.bin"), "a deletion taken back")
    repository.stash.drop()

    // Not on the device: its pointer, which is no change, until it is there again.
    storage.remove("$top/${kept(first)}")
    repository.checkout.switchTo("$a")
    assertEquals(first.text, read("art/large.bin")!!.decodeToString())
    assertTrue(repository.index.status().isClean, status())
    val missing = Lfs().pointers(repository).single()
    assertEquals("art/large.bin", missing.path)
    assertEquals(first, missing.pointer)
    assertEquals(false, missing.isOnDevice)
    repository.index.stage("")
    assertTrue(repository.index.status().isClean, status())

    // Damaged there: never put in the working tree.
    for (damaged in listOf(one.copyOf().also { it[one.size - 1]++ }, one.copyOf(1000), ByteArray(0))) {
        put(kept(first), damaged)
        repository.checkout.restore("art/large.bin")
        assertEquals(first.text, read("art/large.bin")!!.decodeToString(), "${damaged.size} bytes")
    }
    put(kept(first), one)
    assertTrue(Lfs().pointers(repository).single().isOnDevice)
    repository.checkout.restore("art/large.bin")
    assertContentEquals(one, read("art/large.bin"))
    assertEquals(emptyList(), Lfs().pointers(repository))
    assertEquals(emptyList(), leftovers())

    // Opened without LFS the same file is refused, and opened with it again it is not.
    val without = open(filters = emptyArray())
    put("art/large.bin", three)
    assertEquals(GitFailure.Unsupported, assertFailsWith<GitException> { without.index.stage("") }.failure)
    without.close()
    repository.index.stage("")
    assertEquals(pointerTo(three).text, staged("art/large.bin"))
    repository.close()
}
