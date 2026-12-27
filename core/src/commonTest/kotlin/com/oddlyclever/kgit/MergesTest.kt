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
 * Merging on every target and in memory: the same commits git made from the same changes, merged into the commit git
 * merged them into, and a conflict left in the index, the file and the merge's message as git left it.
 */
class MergesTest {
    private val start = 1_700_000_000L

    private fun author(hours: Int) = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    private fun committer(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun merges_and_conflicts_are_git_s() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) {
                writable.replace("$top/$path", text.encodeToByteArray())
            }
            suspend fun read(path: String) = storage.open("$top/$path")!!.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            suspend fun line(number: Int, text: String) {
                val lines = read("docs/guide.txt").split("\n").toMutableList()
                lines[number] = text
                write("docs/guide.txt", lines.joinToString("\n"))
            }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")

            repository.branches.create("topic")
            repository.checkout.switchTo("topic")
            line(20, "changed by topic")
            writable.makeDirectory("$top/notes")
            write("notes/topic.txt", "From the topic.\n")
            repository.index.stage("docs/guide.txt", "notes/topic.txt")
            repository.commits.create("Topic", author(101), committer(101))
            repository.checkout.switchTo("main")
            line(150, "changed on main")
            repository.index.stage("docs/guide.txt")
            repository.commits.create("Main", author(102), committer(102))

            val merged = repository.merges.merge("topic", MergeOptions(committer = committer(103), author = author(103)))
            assertIs<MergeResult.Merged>(merged)
            assertEquals(everyday.answer("merged"), merged.commit.id.toString())
            assertTrue(read("docs/guide.txt").contains("changed by topic") && read("docs/guide.txt").contains("changed on main"))

            repository.branches.create("clash")
            repository.checkout.switchTo("clash")
            write("README.md", "# Clash\n")
            repository.index.stage("README.md")
            repository.commits.create("Clash", author(104), committer(104))
            repository.checkout.switchTo("main")
            write("README.md", "# Main\n")
            repository.index.stage("README.md")
            repository.commits.create("Main again", author(105), committer(105))

            val conflicted = repository.merges.merge("clash", MergeOptions(committer = committer(106), author = author(106)))
            assertIs<MergeResult.Conflicted>(conflicted)
            assertEquals(listOf("README.md"), conflicted.conflicts.map { it.path })
            assertEquals(listOf(listOf("# Main"), listOf("# Clash")), conflicted.conflicts.single().hunks.single().let { listOf(it.ours, it.theirs) })
            val modes = mapOf(FileMode.File to "100644", FileMode.Executable to "100755", FileMode.SymbolicLink to "120000", FileMode.Submodule to "160000")
            assertEquals(everyday.answer("conflicted-index"), repository.index.entries().joinToString("\n") { "${modes[it.mode]} ${it.id} ${it.stage}\t${it.path}" })
            assertEquals(everyday.answer("conflicted-readme"), read("README.md"))
            assertEquals(everyday.answer("conflicted-message"), repository.merges.inProgress()?.message)

            repository.merges.abort()
            assertNull(repository.merges.inProgress())
            assertEquals("# Main\n", read("README.md"))
            assertTrue(repository.index.entries().all { it.stage == 0 })
            repository.close()
        }
    }
}
