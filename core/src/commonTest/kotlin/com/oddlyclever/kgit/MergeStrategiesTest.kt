package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Merge strategies, their options and merge drivers on every target and in memory: a conflict settled by `theirs`, the
 * `ours` strategy, an octopus of two branches, git's `union` driver and the application's own.
 */
class MergeStrategiesTest {
    private val start = 1_700_000_000L

    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun strategies_options_and_drivers() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")!!.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            write("merging.txt", "one\ntwo\nthree\n")
            write("union.txt", "a\nb\nc\n")
            write(".gitattributes", "union.txt merge=union\ndriven.txt merge=mine\n")
            write("driven.txt", "base\n")
            repository.index.stage("merging.txt", "union.txt", ".gitattributes", "driven.txt")
            repository.commits.create("Base", person(1), person(1))
            val base = repository.resolve("HEAD")

            repository.branches.create("topic")
            repository.branches.create("other")
            repository.checkout.switchTo("topic")
            write("merging.txt", "one\nTWO by topic\nthree\n")
            write("union.txt", "a\nB by topic\nc\n")
            write("driven.txt", "topic\n")
            repository.index.stage("merging.txt", "union.txt", "driven.txt")
            repository.commits.create("Topic", person(2), person(2))
            repository.checkout.switchTo("other")
            write("other.txt", "other\n")
            repository.index.stage("other.txt")
            repository.commits.create("Other", person(3), person(3))
            repository.checkout.switchTo("main")
            write("merging.txt", "one\ntwo by main\nthree\n")
            write("union.txt", "a\nB by main\nc\n")
            write("driven.txt", "main\n")
            repository.index.stage("merging.txt", "union.txt", "driven.txt")
            repository.commits.create("Main", person(4), person(4))
            val main = repository.resolve("HEAD")

            // Theirs settles the text conflict, union keeps both, and the application's driver decides its file.
            val newest = MergeDriver { file -> MergeDriverResult(file.ours + file.theirs, conflicted = false) }
            val merged = repository.merges.merge("topic", MergeOptions(committer = person(5), strategyOptions = StrategyOptions(favor = MergeFavor.Theirs), drivers = mapOf("mine" to newest)))
            assertIs<MergeResult.Merged>(merged)
            assertEquals("one\nTWO by topic\nthree\n", read("merging.txt"))
            assertEquals("a\nB by main\nB by topic\nc\n", read("union.txt"))
            assertEquals("main\ntopic\n", read("driven.txt"))
            assertTrue(read(".git/logs/HEAD").trimEnd().lines().last().endsWith("merge topic: Merge made by the 'ort' strategy."))

            // The ours strategy keeps this branch's files and records the merge.
            val kept = repository.merges.merge("other", MergeOptions(committer = person(6), strategy = MergeStrategy.Ours))
            assertIs<MergeResult.Merged>(kept)
            assertTrue(storage.stat("$top/other.txt") == null)
            assertEquals(2, kept.commit.parents.size)

            // An octopus of two branches from before.
            repository.checkout.switchTo(main.toString())
            repository.branches.create("again")
            repository.checkout.switchTo("again")
            val octopus = repository.merges.merge(listOf("other", base.toString()), MergeOptions(committer = person(7)))
            assertIs<MergeResult.Merged>(octopus)
            assertEquals(listOf(main, repository.resolve("other")), octopus.commit.parents)
            assertEquals("other\n", read("other.txt"))
            repository.close()
        }
    }
}
