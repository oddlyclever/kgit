package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Stashing on every target and in memory: changes set aside and the tree left clean, the stash listed, brought back
 * over what changed since, a conflict left as a merge leaves it, and stashes dropped and cleared.
 */
class StashesTest {
    private val start = 1_700_000_000L

    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun chosen_hunks_and_patterns() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")?.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            val long = (1..20).joinToString("") { "line $it\n" }
            write("long.txt", long)
            repository.index.stage("long.txt")
            repository.commits.create("Long", person(1), person(1))
            write("long.txt", long.replace("line 2\n", "line two\n").replace("line 18\n", "line eighteen\n"))

            // Two hunks offered; the first stashed, the second left.
            val choices = repository.stash.choices(listOf("*.txt"))
            assertEquals(2, choices.size, "$choices")
            assertEquals(StashChoice.Kind.Lines, choices[0].kind)
            val stash = repository.stash.push(chosen = listOf(choices[0]), person = person(2))!!
            assertEquals(long.replace("line 18\n", "line eighteen\n"), read("long.txt"))
            assertEquals(long.replace("line 2\n", "line two\n"), repository.files.read(stash.id, "long.txt").bytes.decodeToString())

            // A pattern that matches nothing is refused, as git refuses it.
            assertFailsWith<GitException> { repository.stash.push(paths = listOf("*.nothing"), person = person(3)) }
            repository.close()
        }
    }

    @Test
    fun changes_are_set_aside_and_brought_back() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")?.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            val readme = read("README.md")!!

            write("README.md", "# Changed\n")
            write("notes.txt", "staged\n")
            repository.index.stage("notes.txt")
            write("loose.txt", "untracked\n")
            val made = repository.stash.push(untracked = true, person = person(1))!!
            assertEquals(0, made.position)
            assertTrue(made.message.startsWith("WIP on main: "))
            assertEquals(readme, read("README.md"))
            assertNull(read("notes.txt"))
            assertNull(read("loose.txt"))
            assertTrue(repository.index.status(StatusOptions(untracked = true)).let { it.files.isEmpty() && it.untracked.isEmpty() })
            assertNull(repository.stash.push(person = person(2)))

            write("README.md", "# Second\n")
            repository.stash.push(message = "second", person = person(3))
            assertEquals(listOf("stash@{0}: On main: second", "stash@{1}: ${made.message}"), repository.stash.list().map { it.toString() })

            // The older one back, then the newer one over it, which conflicts.
            assertIs<StashApplied.Applied>(repository.stash.pop(1))
            assertEquals("# Changed\n", read("README.md"))
            assertEquals("staged\n", read("notes.txt"))
            assertEquals("untracked\n", read("loose.txt"))
            assertEquals(1, repository.stash.list().size)
            val clash = assertFailsWith<GitException> { repository.stash.pop() }
            assertEquals(GitFailure.Conflict, clash.failure)
            repository.index.stage("README.md")
            val conflicted = repository.stash.pop()
            assertIs<StashApplied.Conflicted>(conflicted)
            assertEquals(listOf("README.md"), conflicted.conflicts.map { it.path })
            assertTrue(read("README.md")!!.contains(">>>>>>> Stashed changes"))
            assertEquals(1, repository.stash.list().size)

            repository.stash.drop()
            assertTrue(repository.stash.list().isEmpty())
            repository.stash.clear()
            repository.close()
        }
    }
}
