package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.removeAll
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * A directory renamed on one side taking with it a file the other side added there, on every target and in memory:
 * stopped at the new place by default, moved silently when asked, and left alone when told to.
 */
class DirectoryRenamesTest {
    private val start = 1_700_000_000L

    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun a_file_added_in_a_renamed_directory_follows_it() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) {
                val parent = "$top/$path".substringBeforeLast('/')
                if (storage.stat(parent) == null) writable.makeDirectory(parent)
                writable.replace("$top/$path", text.encodeToByteArray())
            }
            suspend fun exists(path: String) = storage.stat("$top/$path") != null
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            for (name in listOf("a", "b", "c")) write("old/$name.txt", (1..3).joinToString("") { "$name line $it\n" })
            repository.index.stage("old")
            repository.commits.create("Old", person(1), person(1))

            repository.branches.create("moved")
            repository.checkout.switchTo("moved")
            for (name in listOf("a", "b", "c")) write("new/$name.txt", (1..3).joinToString("") { "$name line $it\n" })
            writable.removeAll("$top/old")
            repository.index.stage("old", "new")
            repository.commits.create("Renamed", person(2), person(2))
            repository.checkout.switchTo("main")
            write("old/added.txt", "added\n")
            repository.index.stage("old/added.txt")
            repository.commits.create("Added", person(3), person(3))

            val stopped = repository.merges.merge("moved", MergeOptions(committer = person(4)))
            assertIs<MergeResult.Conflicted>(stopped)
            assertEquals(listOf("new/added.txt" to ConflictKind.AddedByUs), stopped.conflicts.map { it.path to it.kind })
            assertTrue(exists("new/added.txt") && !exists("old/added.txt"))
            assertEquals(listOf(2), repository.index.entries().filter { it.path == "new/added.txt" }.map { it.stage })
            repository.merges.abort()
            assertTrue(exists("old/added.txt") && !exists("new"))

            val followed = repository.merges.merge("moved", MergeOptions(committer = person(4), directoryRenames = DirectoryRenames.Follow))
            assertIs<MergeResult.Merged>(followed)
            assertTrue(exists("new/added.txt") && !exists("old"))
            assertNull(repository.merges.inProgress())
            repository.close()
        }
    }

    @Test
    fun told_to_ignore_them_the_file_stays_where_it_was_added() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) {
                val parent = "$top/$path".substringBeforeLast('/')
                if (storage.stat(parent) == null) writable.makeDirectory(parent)
                writable.replace("$top/$path", text.encodeToByteArray())
            }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            for (name in listOf("a", "b")) write("old/$name.txt", "$name\n")
            repository.index.stage("old")
            repository.commits.create("Old", person(1), person(1))
            repository.branches.create("moved")
            repository.checkout.switchTo("moved")
            for (name in listOf("a", "b")) write("new/$name.txt", "$name\n")
            writable.removeAll("$top/old")
            repository.index.stage("old", "new")
            repository.commits.create("Renamed", person(2), person(2))
            repository.checkout.switchTo("main")
            write("old/added.txt", "added\n")
            repository.index.stage("old/added.txt")
            repository.commits.create("Added", person(3), person(3))

            val merged = repository.merges.merge("moved", MergeOptions(committer = person(4), directoryRenames = DirectoryRenames.Ignore))
            assertIs<MergeResult.Merged>(merged)
            assertTrue(storage.stat("$top/old/added.txt") != null)
            repository.close()
        }
    }
}
