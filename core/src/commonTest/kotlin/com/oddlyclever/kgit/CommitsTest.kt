package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

/** Committing, branching and tagging on every target and in memory, a commit's id the one git gave the same commit. */
class CommitsTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    @Test
    fun a_commit_has_the_id_git_gave_it() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            repository.checkout.switchTo("main")
            val before = repository.resolve("main")
            (storage as WritableGitStorage).let { writable ->
                writable.makeDirectory("${at(root).trimEnd('/')}/notes")
                writable.create("${at(root).trimEnd('/')}/notes/today.txt").apply { write("Written today.\n".encodeToByteArray()); close() }
            }
            repository.index.stage("notes/today.txt")
            val time = Instant.fromEpochSeconds(everyday.answer("committed-at").toLong())
            val commit = repository.commits.create(
                "Notes for today\n\nWith a body.",
                author = Person("A. Author", "author@example.com", time),
                committer = Person("C. Committer", "committer@example.com", time),
            )
            assertEquals(everyday.answer("committed"), commit.id.toString())
            assertEquals(commit.id, repository.resolve("main"))
            assertEquals(listOf(before), commit.parents)
            assertEquals(commit.id, repository.history.from(repository.resolve("HEAD")).first().id)
            assertTrue(repository.index.status().isClean)

            val branch = repository.branches.create("topic")
            assertEquals(commit.id, branch.id)
            repository.branches.rename("topic", "renamed")
            assertEquals(commit.id, repository.references.find("renamed")?.id)
            repository.branches.delete("renamed")
            assertEquals(null, repository.references.find("refs/heads/renamed"))
            val tag = repository.tags.create("today", commit.id, "Today's notes", Person("C. Committer", "committer@example.com", time))
            assertEquals(commit.id, repository.objects.commit(tag.id).id)
            repository.tags.delete("today")
            repository.close()
        }
    }
}
