package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.Repositories
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * A [GitFilter] in the place of a program, against git running the program: one that stores every letter as the one
 * thirteen places on, so that nothing stored reads like what is checked out.
 */
class GivenFiltersByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val root = Files.createTempDirectory("kgit-given-filters").toRealPath().toFile()
    private val me = Person("C", "c@example.com", Instant.fromEpochSeconds(1_700_500_000), 0)
    private val program = arrayOf("-c", "filter.rot.clean=tr a-z n-za-m", "-c", "filter.rot.smudge=tr a-z n-za-m", "-c", "filter.rot.required=true")

    @AfterTest
    fun after() {
        server.close()
        root.deleteRecursively()
    }

    private object Rot : GitFilter {
        override val name = "rot"

        private fun turned(bytes: ByteArray) = ByteArray(bytes.size) { i ->
            val c = bytes[i].toInt().toChar()
            if (c in 'a'..'z') ('a' + (c - 'a' + 13) % 26).code.toByte() else bytes[i]
        }

        override suspend fun clean(repository: FilteredRepository, path: String, file: GitFile, keep: Boolean) = turned(file.read(0, file.size.toInt()))

        override suspend fun smudge(repository: FilteredRepository, path: String, stored: ByteArray, into: GitOutput): Boolean {
            // Some of it written before it gives up: none of that may be left.
            if (stored.decodeToString().startsWith("#")) return false.also { into.write("half".encodeToByteArray()) }
            into.write(turned(stored))
            return true
        }
    }

    private fun git(at: File, vararg arguments: String) = Repositories.git(at, *program, *arguments)

    private fun File.text(path: String) = File(this, path).readText()

    /** Both call the tree unchanged, with every file read again. */
    private suspend fun clean(at: File) {
        at.walk().onEnter { it.name != ".git" }.filter { it.isFile && it.name != ".git" }.forEach { it.setLastModified(1_600_000_000_000) }
        Repository.open(at.path, filters = listOf(Rot)).let { assertEquals("", it.index.status().toString(), "kgit's status of $at"); it.close() }
        assertEquals("", git(at, "status", "--porcelain").trim(), "git's status of $at")
    }

    @Test
    fun cloned_with_its_submodules_and_worked_in() = runTest(timeout = 2.minutes) {
        val folder = server.root
        val attributes = "*.txt filter=rot\nwin.txt eol=crlf\n".toByteArray()
        for (name in listOf("rot-library.git", "rot-app.git")) Repositories.git(folder, "init", "-q", "--bare", "-b", "main", name)
        val library = File(folder, "rot-library.git")
        val app = File(folder, "rot-app.git")
        val inside = Repositories.commit(library, "main", mapOf(".gitattributes" to attributes, "in.txt" to "uryyb\n".toByteArray()), "Library")
        val modules = "[submodule \"library\"]\n\tpath = library\n\turl = ../rot-library.git\n"
        val stored = "nccyr\n" + "yvar\n".repeat(20) + "raq\n"
        Repositories.commit(
            app, "main",
            mapOf(
                ".gitmodules" to modules.toByteArray(), ".gitattributes" to attributes, "a.txt" to stored.toByteArray(),
                "win.txt" to "jva\n".toByteArray(), "raw.txt" to "# 1 2 3\n".toByteArray(), "plain.md" to "plain\n".toByteArray(),
            ),
            "App", links = mapOf("library" to inside),
        )
        val at = File(root, "clone")
        val repository = Repository.clone(
            served.url("git", "rot-app.git"), at.path, served.network(), diskStorage(), CloneOptions(checkout = true, submodules = true), filters = listOf(Rot),
        )
        assertEquals("apple\n" + "line\n".repeat(20) + "end\n", at.text("a.txt"))
        assertEquals("win\r\n", at.text("win.txt"))
        assertEquals("# 1 2 3\n", at.text("raw.txt"))
        assertEquals("plain\n", at.text("plain.md"))
        assertEquals("hello\n", at.text("library/in.txt"))
        assertNull(at.list()!!.firstOrNull { it.startsWith(".kgit-") })
        clean(at)
        clean(File(at, "library"))

        // Two changes at the ends of a file, one of them set aside by itself.
        val changed = "apples\n" + "line\n".repeat(20) + "ended\n"
        File(at, "a.txt").writeText(changed)
        val first = repository.stash.choices(listOf("a.txt")).first()
        repository.stash.push(chosen = listOf(first), person = me)
        assertEquals("apple\n" + "line\n".repeat(20) + "ended\n", at.text("a.txt"))
        repository.checkout.restore("a.txt")
        git(at, "stash", "pop", "-q")
        assertEquals("apples\n" + "line\n".repeat(20) + "end\n", at.text("a.txt"))

        // Committed, and merged with a change of git's to the same file's end.
        repository.index.stage("")
        assertEquals("nccyrf", git(at, "cat-file", "blob", ":a.txt").lines().first())
        repository.commits.create("Ours", me, me)
        git(at, "checkout", "-q", "-b", "other", "HEAD~1")
        File(at, "a.txt").writeText("apple\n" + "line\n".repeat(20) + "ended\n")
        git(at, "-c", "user.name=A", "-c", "user.email=a@example.com", "commit", "-qam", "Theirs")
        repository.checkout.switchTo("main")
        repository.merges.merge("other", MergeOptions(committer = me))
        assertEquals(changed, at.text("a.txt"))
        clean(at)

        // The filter's own view of the repository.
        val place = repository.filtered
        assertEquals(at.path, place.workingTree)
        assertEquals("$at/.git", place.gitDirectory)
        assertEquals("false", place.settings()["core.bare"])
        assertNull(place.settings()["rot.none"])
        assertEquals(listOf("a.txt", "raw.txt", "win.txt"), repository.index.underFilter("rot").map { it.path })
        assertTrue(repository.index.underFilter("lfs").isEmpty())
        repository.close()
    }

    /** Stores a file's first five bytes, so that one of any size is quickly done with. */
    private object Head : GitFilter {
        override val name = "head"

        override suspend fun clean(repository: FilteredRepository, path: String, file: GitFile, keep: Boolean) = file.read(0, 5)

        override suspend fun smudge(repository: FilteredRepository, path: String, stored: ByteArray, into: GitOutput) = false
    }

    @Test
    fun files_whose_size_the_index_has_no_room_for() = runTest(timeout = 2.minutes) {
        val head = arrayOf("-c", "filter.head.clean=head -c 5")
        val sizes = listOf(3_000_000_000L, 1L shl 32, (1L shl 32) + 5)
        for (gitFirst in listOf(true, false)) {
            val at = File(root, "sizes-$gitFirst").also { it.mkdirs(); Repositories.git(it, "init", "-q", "-b", "main") }
            File(at, ".gitattributes").writeText("*.big filter=head\n")
            // Sparse: they take no room.
            for (size in sizes) java.io.RandomAccessFile(File(at, "$size.big"), "rw").use { it.setLength(size) }
            Thread.sleep(1100)
            val repository = Repository.open(at.path, filters = listOf(Head))
            if (gitFirst) Repositories.git(at, *head, "add", "-A") else repository.index.stage("")
            assertEquals("A. .gitattributes\n" + sizes.map { "A. $it.big" }.sorted().joinToString("\n"), repository.index.status().toString())
            val recorded = Repositories.git(at, "ls-files", "--debug").lines().filter { "size:" in it }.map { it.trim().substringAfter("size: ").substringBefore('\t') }
            assertEquals(listOf("18", "3000000000", "2147483648", "5"), recorded)
            repository.close()
        }
    }
}
