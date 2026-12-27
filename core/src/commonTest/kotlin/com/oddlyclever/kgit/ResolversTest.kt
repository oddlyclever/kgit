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
 * Resolving conflicts through a resolver on every target and in memory: what a resolver is given, the checks every
 * proposal goes through, and accepting one, which writes and stages it and leaves the commit to the application.
 */
class ResolversTest {
    private val start = 1_700_000_000L

    private fun person(hours: Int) = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun a_resolver_proposes_kgit_checks_and_the_application_accepts() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            suspend fun read(path: String) = storage.open("$top/$path")!!.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            repository.branches.create("clash")
            repository.checkout.switchTo("clash")
            write("README.md", "# Clash\n")
            repository.index.stage("README.md")
            repository.commits.create("Clash", person(1), person(1))
            val clash = repository.resolve("clash")
            repository.checkout.switchTo("main")
            write("README.md", "# Main\n")
            repository.index.stage("README.md")
            val main = repository.commits.create("Main", person(2), person(2)).id

            var seen: ConflictedMerge? = null
            val resolver = ConflictResolver { merge ->
                seen = merge
                // What the whole project held on the other side, read as a resolver that needs it would.
                assertEquals("# Clash\n", merge.files.read(merge.theirs.single(), "README.md").text())
                listOf(
                    Proposal.OneHunk("README.md", 0, listOf("# Main", "# Clash")),
                    Proposal.OneHunk("README.md", 0, listOf("# Invented")),
                    Proposal.OneHunk("README.md", 0, listOf("# Main", "<<<<<<< HEAD")),
                    Proposal.OneHunk("README.md", 3, listOf("# Main")),
                    Proposal.WholeFile("elsewhere.txt", "x\n".encodeToByteArray()),
                    Proposal.Declined("README.md", 0, "Not sure"),
                )
            }
            val result = repository.merges.merge("clash", MergeOptions(committer = person(3), resolver = resolver))
            assertIs<MergeResult.Conflicted>(result)
            val merge = seen!!
            assertEquals(main, merge.ours)
            assertEquals(listOf(clash), merge.theirs)
            assertTrue(merge.bases.isNotEmpty())
            assertEquals(listOf("README.md"), merge.conflicts.map { it.path })
            assertEquals(
                listOf(null, ProposalCheck.ContentFromNowhere, ProposalCheck.MarkersLeft, ProposalCheck.NoSuchConflict, ProposalCheck.NoSuchConflict, null),
                result.proposals.map { it.rejected },
            )
            assertEquals(listOf(true, false, false, false, false, false), result.proposals.map { it.passed })
            // Nothing is written until the application accepts.
            assertTrue(read("README.md").startsWith("<<<<<<< HEAD"))
            assertFailsWith<IllegalArgumentException> { repository.merges.accept(result.proposals.take(2)) }

            // The rules decline what they cannot be certain of: both sides rewrote the same line.
            val rules = repository.merges.resolve(RulesResolver)
            assertIs<Proposal.Declined>(rules.single().proposal)

            assertEquals(listOf("README.md"), repository.merges.accept(result.proposals.take(1)))
            assertEquals("# Main\n# Clash\n", read("README.md"))
            assertTrue(repository.index.entries().all { it.stage == 0 })
            assertTrue(repository.merges.conflicts().isEmpty())
            // The merge is still the application's to commit.
            val message = repository.merges.inProgress()!!.message
            val made = repository.commits.create(message, person(4), person(4))
            assertEquals(listOf(main, clash), made.parents)
            assertNull(repository.merges.inProgress())
            repository.close()
        }
    }
}
