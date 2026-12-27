package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import com.oddlyclever.kgit.internal.todoLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * On every target and in memory: a file set aside beside a directory is named as git names it, one name in its own
 * directory whatever the branch is called, and a list of steps git wrote is read at its line feeds only.
 */
class SetAsideTest {
    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_700_000_000L + hours * 3600L))

    @Test
    fun a_file_beside_a_directory_is_set_aside_under_one_name() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            repository.branches.create("feature/foo")
            repository.checkout.switchTo("feature/foo")
            write("aside", "a file\n")
            repository.index.stage("aside")
            repository.commits.create("A file", person(1), person(1))
            repository.checkout.switchTo("main")
            writable.makeDirectory("$top/aside")
            write("aside/inner.txt", "in a directory\n")
            repository.index.stage("aside/inner.txt")
            repository.commits.create("A directory", person(2), person(2))

            val result = repository.merges.merge("feature/foo", MergeOptions(committer = person(3)))
            assertIs<MergeResult.Conflicted>(result)
            assertEquals(listOf("aside~feature_foo"), result.conflicts.map { it.path })
            assertTrue(storage.stat("$top/aside~feature_foo")?.kind == StorageKind.File)
            assertTrue(storage.stat("$top/aside/inner.txt")?.kind == StorageKind.File)
            assertEquals(null, storage.stat("$top/aside~feature"))
            repository.merges.abort()
            repository.close()
        }
    }

    @Test
    fun a_list_of_steps_is_read_at_line_feeds_only() {
        val lines = todoLines("pick 1234567 one\rpick 89abcde injected\r\npick fedcba9 two\n")
        assertEquals(listOf("pick 1234567 one\rpick 89abcde injected", "pick fedcba9 two", ""), lines)
    }
}
