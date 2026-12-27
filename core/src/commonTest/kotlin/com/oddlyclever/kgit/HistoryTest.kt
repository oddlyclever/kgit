package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.borrowing
import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.fixtures.packedOld
import com.oddlyclever.kgit.fixtures.shallow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class HistoryTest {

    @Test
    fun as_git_log_gives_it() = runTest(timeout = kotlin.time.Duration.parse("2m")) {
        val questions = everyday.answer("histories").lines().map { it.split('\u0000') }
        assertTrue(questions.size > 50)
        for (fixture in listOf(everyday, packedOld)) {
            val repository = Repository.open("/", fixture.inMemory())
            for ((starts, path, since, until, rest) in questions.map { listOf(it[0], it[1], it[2], it[3], it[4] + "|" + it[5]) }) {
                val (limit, expected) = rest.split('|')
                val given = repository.history.from(
                    starts.split(' ').map { repository.resolve(it) },
                    path = path.ifEmpty { null },
                    since = since.toLongOrNull()?.let(Instant::fromEpochSeconds),
                    until = until.toLongOrNull()?.let(Instant::fromEpochSeconds),
                    limit = limit.toIntOrNull(),
                ).map { "${it.id}" }.toList()
                assertEquals(expected.split(' ').filter(String::isNotEmpty), given, "from $starts, path \"$path\", since $since, until $until, limit $limit")
            }
        }
    }

    @Test
    fun on_the_platforms_own_storage() = runTest {
        packed.everywhere { storage, root ->
            val repository = Repository.open(root, storage)
            val expected = everyday.answer("histories").lines().first().substringAfterLast('\u0000').split(' ')
            assertEquals(expected, repository.history.from(repository.resolve("main")).map { "${it.id}" }.toList())
            repository.close()
        }
    }

    @Test
    fun a_path_may_end_as_a_directory_does() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val main = repository.resolve("main")
        assertEquals(repository.history.from(main, path = "docs").toList(), repository.history.from(main, path = "docs/").toList())
        assertEquals(repository.history.from(main).toList(), repository.history.from(main, path = "").toList())
    }

    @Test
    fun only_what_is_asked_for_is_read() = runTest {
        val storage = Counting(everyday.inMemory())
        val repository = Repository.open("/", storage)
        val main = repository.resolve("main")
        repository.objects.read(main)
        storage.opened = 0
        val history = repository.history.from(main)
        assertEquals(0, storage.opened, "before it is collected")
        assertEquals(main, history.first().id)
        assertTrue(storage.opened <= 4, "${storage.opened} files for one commit")
        history.take(3).toList()
        assertTrue(storage.opened <= 12, "${storage.opened} files for four commits")
    }

    private class Counting(private val inner: GitStorage) : GitStorage by inner {
        var opened = 0
        override suspend fun open(path: String): GitFile? = inner.open(path).also { opened++ }
    }

    @Test
    fun ends_where_a_shallow_clone_ends() = runTest {
        val repository = Repository.open("/", shallow.inMemory())
        val commits = repository.history.from(repository.resolve("HEAD")).toList()
        assertEquals(shallow.answer("history").lines(), commits.map { "${it.id}" })
        assertTrue(commits.last().parents.isNotEmpty(), "the last one has parents, which are not there")
        // Everything in it is new to a history that begins there.
        assertEquals(commits.last(), repository.history.from(repository.resolve("HEAD"), path = "src/main.c").toList().single())
    }

    @Test
    fun continues_into_a_repository_it_borrows_from() = runTest {
        borrowing.everywhere { storage, root ->
            val repository = Repository.open("$root/borrower", storage)
            assertEquals(borrowing.answer("history").lines(), repository.history.from(repository.resolve("main")).map { "${it.id}" }.toList())
            assertEquals("a\n", repository.files.read(repository.resolve("main"), "a.txt").text())
            assertEquals(borrowing.answer("head"), "${repository.resolve(borrowing.answer("head").take(8))}")
            repository.close()
        }
    }

    @Test
    fun a_missing_commit_is_an_error_and_not_an_end() = runTest {
        val storage = shallow.inMemory()
        storage.put("/.git/shallow", ByteArray(0))
        val repository = Repository.open("/", storage)
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.history.from(repository.resolve("HEAD")).toList() }.failure)
    }

    @Test
    fun limits() = runTest {
        val repository = Repository.open("/", everyday.inMemory())
        val main = repository.resolve("main")
        assertEquals(emptyList(), repository.history.from(main, limit = 0).toList())
        assertEquals(2, repository.history.from(main, limit = 2).toList().size)
        assertEquals(emptyList(), repository.history.from(emptyList<ObjectId>()).toList())
        assertFailsWith<IllegalArgumentException> { repository.history.from(main, limit = -1) }
    }
}
