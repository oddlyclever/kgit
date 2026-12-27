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
 * Rebasing on every target and in memory: a branch brought up to date with the one it came from, a plan that rewords,
 * squashes and drops, and a conflict resolved and carried on from.
 */
class RebasesTest {
    private val start = 1_700_000_000L

    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun autosquash_update_refs_and_exec_through_the_application() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            repository.branches.create("topic")
            repository.checkout.switchTo("topic")
            writable.makeDirectory("$top/notes")
            val made = ArrayList<ObjectId>()
            for ((i, message) in listOf("Add one", "Add two", "fixup! Add one").withIndex()) {
                write("notes/$i.txt", "$message\n")
                repository.index.stage("notes/$i.txt")
                made += repository.commits.create(message, person(1 + i), person(1 + i)).id
            }
            repository.branches.create("first", made[0])
            val options = RebaseOptions(committer = person(9), autosquash = true, updateRefs = true)
            val plan = repository.rebases.plan("main", options = options)
            assertEquals(listOf("pick ${made[0]}", "fixup ${made[2]}", "update-ref refs/heads/first", "pick ${made[1]}"), plan.map { it.toString() })
            val ran = ArrayList<String>()
            val withExec = plan + RebaseStep.Exec("make check")
            val result = repository.rebases.rebase("main", plan = withExec, options = RebaseOptions(committer = person(9), exec = { ran += it; true }))
            assertIs<RebaseResult.Finished>(result)
            assertEquals(listOf("make check"), ran)
            val first = repository.objects.commit(repository.resolve("first"))
            assertEquals("Add one\n", first.message)
            assertEquals(repository.resolve("topic~1"), first.id)
            repository.close()
        }
    }

    @Test
    fun a_branch_is_rebased_with_a_plan_and_a_conflict_is_carried_on_from() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")!!.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            repository.branches.create("topic")
            repository.checkout.switchTo("topic")
            writable.makeDirectory("$top/notes")
            val made = ArrayList<ObjectId>()
            for ((i, name) in listOf("one", "two", "three").withIndex()) {
                write("notes/$name.txt", "$name\n")
                repository.index.stage("notes/$name.txt")
                made += repository.commits.create("Add $name", person(1 + i), person(1 + i)).id
            }
            repository.checkout.switchTo("main")
            write("README.md", "# Moved on\n")
            repository.index.stage("README.md")
            repository.commits.create("Main moves on", person(5), person(5))
            repository.checkout.switchTo("topic")

            val plan = repository.rebases.plan("main")
            assertEquals(made, plan.map { it.commit })
            val steps = listOf(RebaseStep.Reword(made[0], "First\n"), RebaseStep.Squash(made[1]), RebaseStep.Drop(made[2]))
            val done = repository.rebases.rebase("main", plan = steps, options = RebaseOptions(committer = person(6)))
            assertIs<RebaseResult.Finished>(done)
            val head = repository.history.from(done.head, limit = 2).let { flow ->
                val list = ArrayList<Commit>()
                flow.collect { list += it }
                list
            }
            assertEquals("First\n\nAdd two\n", head[0].message)
            assertEquals("Main moves on", head[1].subject)
            assertEquals("one\n", read("notes/one.txt"))
            assertEquals("two\n", read("notes/two.txt"))
            assertEquals(null, storage.stat("$top/notes/three.txt"))
            assertTrue((repository.references.head() as Head.Branch).name == "refs/heads/topic")
            assertNull(repository.rebases.inProgress())

            // A change main makes to the same line stops the rebase; resolved and staged, it carries on.
            write("README.md", "# Topic\n")
            repository.index.stage("README.md")
            repository.commits.create("Topic heading", person(7), person(7))
            repository.checkout.switchTo("main")
            write("README.md", "# Main heading\n")
            repository.index.stage("README.md")
            repository.commits.create("Main heading", person(8), person(8))
            repository.checkout.switchTo("topic")
            val stopped = repository.rebases.rebase("main", options = RebaseOptions(committer = person(9)))
            assertIs<RebaseResult.Stopped>(stopped)
            assertEquals(RebaseStop.Conflict, stopped.reason)
            assertEquals(listOf("README.md"), stopped.conflicts.map { it.path })
            assertTrue(repository.rebases.inProgress() != null)
            write("README.md", "# Both\n")
            repository.index.stage("README.md")
            assertIs<RebaseResult.Finished>(repository.rebases.proceed(RebaseOptions(committer = person(9))))
            assertEquals("# Both\n", read("README.md"))
            assertNull(repository.rebases.inProgress())
            repository.close()
        }
    }
}
