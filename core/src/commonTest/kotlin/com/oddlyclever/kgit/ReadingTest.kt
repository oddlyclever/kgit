package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Fixture
import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.fixtures.packedFar
import com.oddlyclever.kgit.fixtures.packedOld
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** One set of objects, stored in each of the ways git has stored them, read in memory and in the platform's own storage. */
class ReadingTest {

    private fun everyObject(fixture: Fixture): TestResult = runTest {
        val listed = everyday.answer("objects").lines()
        assertTrue(listed.size > 50, "${listed.size} objects")
        fixture.everywhere { storage, root ->
            val repository = Repository.open(root, storage)
            for (line in listed) {
                // The id is the hash of the kind, size and contents, so reading it without an error checks all three.
                val (id, kind, size) = line.split(' ')
                val read = repository.objects.read(ObjectId.parse(id))
                assertEquals(kind, when (read) { is Blob -> "blob"; is Tree -> "tree"; is Commit -> "commit"; is Tag -> "tag" }, id)
                assertEquals(id, read.id.toString())
                if (read is Blob) assertEquals(size.toInt(), read.bytes.size, id)
            }
            repository.close()
        }
    }

    @Test
    fun loose() = everyObject(everyday)

    @Test
    fun packed_with_offset_deltas_and_index_version_2() = everyObject(packed)

    @Test
    fun packed_with_reference_deltas_and_index_version_1() = everyObject(packedOld)

    @Test
    fun packed_with_offsets_past_2_gib() = everyObject(packedFar)

    @Test
    fun the_packs_do_hold_chains_of_deltas() {
        for (fixture in listOf(packed, packedOld)) {
            val (deltas, longest) = fixture.answer("deltas").split(' ').map(String::toInt)
            assertTrue(deltas > 5 && longest > 2, "$deltas deltas, the longest chain $longest")
        }
    }

    @Test
    fun without_a_cache() = runTest {
        val repository = Repository.open("/", packed.inMemory(), GitLimits(cacheBytes = 0))
        for (line in everyday.answer("objects").lines()) repository.objects.read(ObjectId.parse(line.substringBefore(' ')))
    }

    @Test
    fun several_at_once() = runTest {
        packed.everywhere { storage, root ->
            // Little room, so each is always pushing out what another needs.
            val repository = Repository.open(root, storage, GitLimits(cacheBytes = 1))
            val ids = everyday.answer("objects").lines().map { ObjectId.parse(it.substringBefore(' ')) }
            withContext(Dispatchers.Default) {
                repeat(8) { i -> launch { ids.shuffled(Random(i)).forEach { assertEquals(it, repository.objects.read(it).id) } } }
            }
            repository.close()
            // And after it was closed: what is needed is opened again.
            assertEquals(ids.first(), repository.objects.read(ids.first()).id)
            repository.close()
        }
    }

    @Test
    fun changing_what_was_read_changes_nothing_else() = runTest {
        for (fixture in listOf(everyday, packed)) {
            val repository = Repository.open("/", fixture.inMemory())
            val ids = everyday.answer("objects").lines().filter { " blob " in it }.map { ObjectId.parse(it.substringBefore(' ')) }
            repeat(2) { ids.forEach { id -> (repository.objects.read(id) as Blob).bytes.fill(1) } }
            ids.forEach { repository.objects.read(it) }
        }
    }

    @Test
    fun commits_say_what_git_says() = runTest {
        val repository = Repository.open("/", packed.inMemory())
        val records = everyday.answer("commits").split('\u0001').map { it.removePrefix("\n") }.filter(String::isNotEmpty)
        assertTrue(records.size > 12)
        for (record in records) {
            val parts = record.split('\u0000')
            val commit = repository.objects.commit(ObjectId.parse(parts[0]))
            val say = { person: Person -> listOf(person.name, person.email, "${person.at.epochSeconds} ${zone(person.utcOffsetMinutes)}") }
            assertEquals(
                parts,
                listOf("${commit.id}", "${commit.tree}", commit.parents.joinToString(" ")) + say(commit.author) + say(commit.committer) + commit.subject + commit.message,
            )
        }
    }

    private fun zone(minutes: Int): String {
        val size = if (minutes < 0) -minutes else minutes
        return (if (minutes < 0) "-" else "+") + (size / 60 * 100 + size % 60).toString().padStart(4, '0')
    }

    @Test
    fun tags_say_what_git_says() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val tags = repository.references.tags().associateBy { it.shortName }
        val records = everyday.answer("tags").split('\u0001').map { it.removePrefix("\n") }.filter(String::isNotEmpty)
        assertEquals(records.size, tags.size)
        for (record in records) {
            val (reference, kind, target, targetKind, name, tagger, email, date, message) = Parts(record.split('\u0000'))
            val read = repository.objects.read(tags.getValue(reference).id)
            if (kind != "tag") {
                assertTrue(read !is Tag, reference)
                continue
            }
            read as Tag
            assertEquals(listOf(target, targetKind, name, message), listOf("${read.target}", read.targetKind.name.lowercase(), read.name, read.message))
            assertEquals(listOf(tagger, email, date), read.tagger!!.let { listOf(it.name, it.email, "${it.at.epochSeconds} ${zone(it.utcOffsetMinutes)}") })
        }
    }

    private class Parts(private val all: List<String>) {
        operator fun component1() = all[0]
        operator fun component2() = all[1]
        operator fun component3() = all[2]
        operator fun component4() = all[3]
        operator fun component5() = all[4]
        operator fun component6() = all[5]
        operator fun component7() = all[6]
        operator fun component8() = all[7]
        operator fun component9() = all[8]
    }

    @Test
    fun a_tag_leads_to_its_commit_and_files() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val again = repository.resolve("v1.0-again")
        assertTrue(repository.objects.read(again) is Tag)
        assertEquals(repository.objects.commit(repository.resolve("v1.0")), repository.objects.commit(again), "the same commit")
        assertEquals(repository.objects.commit(again).tree, repository.objects.tree(again).id)
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.objects.commit(repository.resolve("a-file")) }.failure)
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.objects.tree(repository.resolve("a-file")) }.failure)
        assertTrue(repository.objects.tree(repository.resolve("a-tree")).entries.isNotEmpty())
    }

    @Test
    fun the_files_of_a_commit() = runTest {
        for (fixture in listOf(everyday, packedOld)) {
            val repository = Repository.open("/", fixture.inMemory())
            val head = ObjectId.parse(everyday.answer("head"))
            val expected = everyday.answer("tree").split('\u0000').filter(String::isNotEmpty)
            val listed = ArrayList<String>()
            suspend fun list(path: String) {
                for (entry in repository.files.list(head, path)) {
                    val full = if (path.isEmpty()) entry.name else "$path/${entry.name}"
                    val (mode, kind) = when (entry.mode) {
                        FileMode.File -> "100644" to "blob"
                        FileMode.Executable -> "100755" to "blob"
                        FileMode.SymbolicLink -> "120000" to "blob"
                        FileMode.Directory -> "040000" to "tree"
                        FileMode.Submodule -> "160000" to "commit"
                    }
                    listed += "$mode $kind ${entry.id}\t$full"
                    assertEquals(entry, repository.files.find(head, full))
                    if (entry.mode == FileMode.Directory) list(full)
                }
            }
            list("")
            assertEquals(expected, listed)
            assertTrue(listed.any { "vendor/lib" in it && it.startsWith("160000") })
        }
    }

    @Test
    fun a_file_by_its_path() = runTest {
        packed.everywhere { storage, root ->
            val repository = Repository.open(root, storage)
            val second = repository.resolve("light")
            assertEquals("leaf\n", repository.files.read(repository.resolve("main"), "src/util/deep/leaf.txt").text())
            assertEquals("accents\n", repository.files.read(repository.resolve("main"), "naïve café.txt").text())
            assertContentEquals(ByteArray(40_000), repository.files.read(repository.resolve("main"), "docs/zeros.bin").bytes)
            assertEquals(FileMode.Executable, repository.files.read(second, "run.sh").mode)
            assertEquals(FileMode.File, repository.files.read(repository.resolve("main"), "run.sh").mode)
            repository.files.read(second, "link").let {
                assertEquals(FileMode.SymbolicLink, it.mode)
                assertEquals("docs/guide.txt", it.text())
            }
            repository.close()
        }
    }

    @Test
    fun what_is_not_a_file() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val head = repository.resolve("HEAD")
        for (path in listOf("", "docs", "docs/", "vendor/lib", "docs/guide.txt/more", "Docs/guide.txt", "nothing", "/README.md", "docs//guide.txt", "./README.md")) {
            assertEquals(GitFailure.NotFound, assertFailsWith<GitException>("\"$path\"") { repository.files.read(head, path) }.failure, path)
        }
        assertNull(repository.files.find(head, "docs/none"))
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.files.list(head, "README.md") }.failure)
    }

    @Test
    fun ids_and_their_beginnings() = runTest {
        for (fixture in listOf(everyday, packed, packedOld)) {
            val repository = Repository.open("/", fixture.inMemory())
            val ids = everyday.answer("objects").lines().map { it.substringBefore(' ') }
            for (id in ids) {
                val others = ids.filter { it.startsWith(id.take(4)) }
                if (others.size == 1) {
                    assertEquals(id, repository.objects.find(id.take(4)).toString())
                } else {
                    assertEquals(GitFailure.Ambiguous, assertFailsWith<GitException> { repository.objects.find(id.take(4)) }.failure)
                }
                assertEquals(id, repository.objects.find(id.take(11).uppercase()).toString())
                assertEquals(id, repository.objects.find(id).toString())
                assertTrue(repository.objects.contains(ObjectId.parse(id)))
            }
            val absent = "0123456789012345678901234567890123456789"
            assertTrue(!repository.objects.contains(ObjectId.parse(absent)))
            for (name in listOf(absent, "0123", "012", "zzzz", "")) {
                assertEquals(GitFailure.NotFound, assertFailsWith<GitException>(name) { repository.objects.find(name) }.failure, name)
            }
            assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.objects.read(ObjectId.parse(absent)) }.failure)
        }
    }

    @Test
    fun objects_git_packs_meanwhile_are_still_found() = runTest {
        // The repository was opened and read while every object was loose; then git packs them and removes the files.
        val storage = Switching(everyday.inMemory())
        val repository = Repository.open("/", storage)
        val ids = everyday.answer("objects").lines().map { ObjectId.parse(it.substringBefore(' ')) }
        repository.objects.read(ids.first())
        storage.now = packed.inMemory()
        for (id in ids) repository.objects.read(id)
        assertTrue(repository.objects.contains(ids.last()))
    }

    private class Switching(var now: GitStorage) : GitStorage {
        override suspend fun realPath(path: String) = now.realPath(path)
        override suspend fun kind(path: String) = now.kind(path)
        override suspend fun list(path: String) = now.list(path)
        override suspend fun open(path: String) = now.open(path)
    }
}
