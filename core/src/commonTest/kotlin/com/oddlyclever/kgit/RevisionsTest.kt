package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Revision notation on every target and in memory: ancestry, peeling, paths, message searches, reflogs and the branch
 * checked out before, and the forms refused by name.
 */
class RevisionsTest {
    private val start = 2_000_000_000L

    private fun person(hours: Int) = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun notation_after_a_name_is_read() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            val before = repository.resolve("HEAD")
            repository.branches.create("topic")
            repository.checkout.switchTo("topic")
            write("README.md", "# Topic\n")
            repository.index.stage("README.md")
            val first = repository.commits.create("Topic readme zebrafix", person(1), person(1))
            write("README.md", "# Topic, again\n")
            repository.index.stage("README.md")
            val second = repository.commits.create("Topic again\n\nThe body\nspans lines.", person(2), person(2))

            // Ancestry and peeling.
            assertEquals(first.id, repository.resolve("HEAD~"))
            assertEquals(first.id, repository.resolve("@^"))
            assertEquals(before, repository.resolve("topic~2"))
            assertEquals(before, repository.resolve("HEAD^^"))
            assertEquals(second.id, repository.resolve("HEAD^0"))
            assertEquals(second.tree, repository.resolve("HEAD^{tree}"))
            assertEquals(second.id, repository.resolve("topic^{commit}"))
            assertEquals(second.id, repository.resolve("topic^{}"))
            assertFailsWith<GitException> { repository.resolve("HEAD^2") }
            assertFailsWith<GitException> { repository.resolve("HEAD^{tag}") }

            // Paths.
            assertEquals(repository.files.find(second.id, "README.md")!!.id, repository.resolve("HEAD:README.md"))
            assertEquals(repository.files.find(first.id, "README.md")!!.id, repository.resolve("HEAD~1:./README.md"))
            assertEquals(second.tree, repository.resolve("HEAD:"))
            assertEquals(repository.files.find(second.id, "README.md")!!.id, repository.resolve(":README.md"))
            assertFailsWith<GitException> { repository.resolve("HEAD:nothing-here") }

            // Message searches, newest first, `.` across lines.
            assertEquals(first.id, repository.resolve(":/zebrafix"))
            assertEquals(second.id, repository.resolve("HEAD^{/body.spans}"))
            assertEquals(second.id, repository.resolve(":/!-zebrafix"))
            assertEquals(first.id, repository.resolve("HEAD~1^{/Topic}"))

            // Reflogs and the branch checked out before.
            assertEquals(first.id, repository.resolve("@{1}"))
            assertEquals(second.id, repository.resolve("topic@{0}"))
            assertEquals(second.id, repository.resolve("HEAD@{0}"))
            // `@{-n}` reads the checkouts recorded in HEAD's reflog, as a switch records them.
            repository.checkout.switchTo("main", person = person(3))
            assertEquals(second.id, repository.resolve("@{-1}"))
            assertEquals(first.id, repository.resolve("@{-1}~1"))

            // Commands take it: checkout, a cherry-pick range on either side, a rebase's upstream.
            assertEquals(first.id, (repository.checkout.switchTo("topic~1") as Head.Detached).id)
            repository.checkout.switchTo("main")
            val picked = repository.picks.cherryPick("topic~2..topic~1", options = PickOptions(committer = person(4)))
            assertEquals(listOf("Topic readme zebrafix"), (picked as PickResult.Applied).commits.map { it.subject })
            assertEquals(1, repository.rebases.plan("HEAD~1").size)

            // Dates in the reflog, against a given clock.
            assertEquals(first.id, repository.resolve("topic@{@${start + 3600 + 30} +0000}"))
            assertEquals(second.id, repository.resolve("topic@{now}", Instant.fromEpochSeconds(start + 3 * 3600)))
            assertEquals(first.id, repository.resolve("topic@{1.hour.ago}", Instant.fromEpochSeconds(start + 2 * 3600 + 60)))

            // A replacement is read in place of what it replaces, unless the repository is opened not to.
            writable.replace("$top/.git/refs/replace/${first.id}", "${second.id}\n".encodeToByteArray())
            val replacing = Repository.open(top.ifEmpty { "/" }, storage)
            assertEquals("Topic again", (replacing.objects.read(first.id) as Commit).subject)
            replacing.close()
            val plain = Repository.open(top.ifEmpty { "/" }, storage, replaceObjects = false)
            assertEquals("Topic readme zebrafix", (plain.objects.read(first.id) as Commit).subject)
            plain.close()
            storage.let { (it as WritableGitStorage).remove("$top/.git/refs/replace/${first.id}") }

            // Refused by name.
            for (form in listOf("main..topic", "topic^!", "^topic")) {
                assertEquals(GitFailure.Unsupported, assertFailsWith<GitException>(form) { repository.resolve(form) }.failure)
            }
            repository.close()
        }
    }
}
