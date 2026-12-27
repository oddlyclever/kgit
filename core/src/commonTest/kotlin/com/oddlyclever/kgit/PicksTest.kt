package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Cherry-picking and reverting on every target and in memory: a commit applied with its author and message, one
 * reverted with git's message, and one that conflicts stopped, carried on, and abandoned.
 */
class PicksTest {
    private val start = 1_700_000_000L

    private fun author(hours: Int) = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    private fun committer(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun commits_are_cherry_picked_and_reverted() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")!!.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            repository.branches.create("topic")
            repository.checkout.switchTo("topic")
            write("README.md", "# Topic\n")
            repository.index.stage("README.md")
            val clash = repository.commits.create("Topic readme", author(1), committer(1))
            writable.makeDirectory("$top/notes")
            write("notes/topic.txt", "From the topic.\n")
            repository.index.stage("notes/topic.txt")
            val note = repository.commits.create("Topic note\n\nWith a body.", author(2), committer(2))
            repository.checkout.switchTo("main")
            write("README.md", "# Main\n")
            repository.index.stage("README.md")
            repository.commits.create("Main readme", author(3), committer(3))

            // One that applies cleanly keeps its author and message.
            val picked = repository.picks.cherryPick(note.id.toString(), options = PickOptions(committer = committer(4), recordOrigin = true))
            assertIs<PickResult.Applied>(picked)
            val made = picked.commits.single()
            assertEquals(note.author, made.author)
            assertEquals("Topic note\n\nWith a body.\n\n(cherry picked from commit ${note.id})\n", made.message)
            assertEquals("From the topic.\n", read("notes/topic.txt"))

            // Reverted, with git's message.
            val reverted = repository.picks.revert(made.id.toString(), options = PickOptions(committer = committer(5)))
            assertIs<PickResult.Applied>(reverted)
            assertEquals("Revert \"Topic note\"\n\nThis reverts commit ${made.id}.\n", reverted.commits.single().message)
            assertEquals(null, storage.stat("$top/notes/topic.txt"))

            // One that conflicts stops, and is carried on once resolved.
            val stopped = repository.picks.cherryPick(clash.id.toString(), options = PickOptions(committer = committer(6)))
            assertIs<PickResult.Stopped>(stopped)
            assertEquals(listOf("README.md"), stopped.conflicts.map { it.path })
            assertEquals(clash.id, repository.picks.inProgress()?.stoppedAt)
            assertTrue(read("README.md").startsWith("<<<<<<< HEAD"))
            write("README.md", "# Main and topic\n")
            repository.index.stage("README.md")
            val done = repository.picks.proceed(PickOptions(committer = committer(7)))
            assertIs<PickResult.Applied>(done)
            assertEquals(clash.author, done.commits.single().author)
            assertNull(repository.picks.inProgress())

            // And abandoned, which puts back what it changed.
            repository.branches.create("again", at = clash.id)
            repository.checkout.switchTo("again")
            write("README.md", "# Again\n")
            repository.index.stage("README.md")
            val again = repository.commits.create("Again readme", author(8), committer(8))
            repository.checkout.switchTo("main")
            assertIs<PickResult.Stopped>(repository.picks.cherryPick(again.id.toString(), options = PickOptions(committer = committer(9))))
            repository.picks.abort()
            assertNull(repository.picks.inProgress())
            assertEquals("# Main and topic\n", read("README.md"))
            assertTrue(repository.index.entries().all { it.stage == 0 })
            repository.close()
        }
    }
}
