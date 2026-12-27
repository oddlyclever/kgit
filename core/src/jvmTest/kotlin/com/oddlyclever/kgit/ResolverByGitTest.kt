package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Resolving conflicts through a resolver, against git: the rules resolver's proposals give what `git merge-file`
 * gives where the answer is certain, an accepted resolution is staged as `git add` stages it, and git finishes the
 * merge, kgit's or its own, with a commit.
 */
class ResolverByGitTest {
    private val root = Files.createTempDirectory("kgit-resolve").toRealPath().toFile()
    private var clock = 1_700_300_000L
    private var made = 0

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "C. Committer"
            environment()["GIT_AUTHOR_EMAIL"] = "committer@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), -300)

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun commit(at: File, message: String) {
        clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    /** A repository where main and topic each changed [path] from [base], to [ours] and [theirs]. */
    private fun diverged(path: String, base: String?, ours: String?, theirs: String?): File {
        val at = File(root, "repo${made++}")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "user.name", "C. Committer")
        git(at, "config", "user.email", "committer@example.com")
        at.write("other.txt", "unrelated\n")
        base?.let { at.write(path, it) }
        commit(at, "base")
        git(at, "checkout", "-q", "-b", "topic")
        if (theirs == null) File(at, path).delete() else at.write(path, theirs)
        commit(at, "topic")
        git(at, "checkout", "-q", "main")
        if (ours == null) File(at, path).delete() else at.write(path, ours)
        commit(at, "main")
        clock += 60
        return at
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    /** What `git merge-file` makes of the three, with [options]. */
    private fun mergeFile(base: String, ours: String, theirs: String, vararg options: String): String {
        val dir = File(root, "files${made++}").also { it.mkdirs() }
        val (b, o, t) = listOf("base" to base, "ours" to ours, "theirs" to theirs).map { (name, text) -> File(dir, name).also { it.writeText(text) } }
        val process = ProcessBuilder("git", "merge-file", "-p", *options, o.path, b.path, t.path).directory(dir).start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    /** That git takes the resolution: it commits the merge, and finds the repository sound and the tree clean. */
    private fun gitFinishes(at: File) {
        clock += 60
        git(at, "commit", "-q", "--no-edit")
        assertEquals(2, git(at, "cat-file", "-p", "HEAD").lines().count { it.startsWith("parent ") })
        assertEquals("", git(at, "status", "--porcelain"))
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun lines_both_added_are_offered_in_either_order_and_never_chosen() = runTest {
        val base = "a\nb\n"
        val ours = "a\nours one\nours two\nb\n"
        val theirs = "a\ntheirs\nb\n"
        val at = diverged("f.txt", base, ours, theirs)
        val result = kgit(at) { it.merges.merge("topic", MergeOptions(committer = committer, resolver = RulesResolver)) }
        assertIs<MergeResult.Conflicted>(result)
        val offered = result.proposals.map { it.proposal }
        assertEquals(listOf(listOf("ours one", "ours two", "theirs"), listOf("theirs", "ours one", "ours two")), offered.map { (it as Proposal.OneHunk).lines })
        assertTrue(result.proposals.all { it.passed })
        // The rules never choose: the file still holds the conflict until the application accepts one.
        assertTrue(File(at, "f.txt").readText().contains("<<<<<<<"))

        // A whole file that loses a line all three have is refused, whoever proposes it.
        val dropping = kgit(at) { r -> r.merges.resolve({ listOf(Proposal.WholeFile("f.txt", "a\nours one\n".encodeToByteArray())) }) }
        assertEquals(ProposalCheck.KeptLinesDropped, dropping.single().rejected)

        kgit(at) { it.merges.accept(result.proposals.take(1)) }
        // Ours then theirs is what git's union merge makes of the same three.
        assertEquals(mergeFile(base, ours, theirs, "--union"), File(at, "f.txt").readText())
        // Staged as git stages the same file.
        assertEquals(git(at, "hash-object", "f.txt"), git(at, "ls-files", "-s", "f.txt").split(" ")[1])
        assertEquals("", git(at, "ls-files", "-u"))
        gitFinishes(at)
    }

    @Test
    fun a_change_contained_in_the_other_is_proposed_in_diff3() = runTest {
        for ((base, ours, theirs, wanted) in listOf(
            // Both added, ours more.
            listOf("a\nb\n", "a\nx\ny\nb\n", "a\nx\nb\n", "a\nx\ny\nb\n"),
            // Both removed, ours more.
            listOf("a\nb\nc\nd\n", "a\nd\n", "a\nc\nd\n", "a\nd\n"),
            // Both added, theirs more.
            listOf("a\nb\n", "a\nx\nb\n", "a\nx\ny\nb\n", "a\nx\ny\nb\n"),
        )) {
            val at = diverged("f.txt", base, ours, theirs)
            val result = kgit(at) { it.merges.merge("topic", MergeOptions(committer = committer, conflictStyle = ConflictStyle.Diff3, resolver = RulesResolver)) }
            assertIs<MergeResult.Conflicted>(result, "$base / $ours / $theirs")
            assertEquals(1, result.proposals.size, result.proposals.toString())
            kgit(at) { it.merges.accept(result.proposals) }
            assertEquals(wanted, File(at, "f.txt").readText())
            gitFinishes(at)
        }
    }

    @Test
    fun a_merge_git_began_is_resolved_and_git_finishes_it() = runTest {
        val at = diverged("f.txt", "a\nb\n", "a\nmain\nb\n", "a\ntopic\nb\n")
        val (code, _) = run(at, "merge", "topic")
        assertEquals(1, code)
        val proposals = kgit(at) { it.merges.resolve(RulesResolver) }
        assertEquals(2, proposals.size)
        kgit(at) { it.merges.accept(proposals.drop(1)) }
        assertEquals("a\ntopic\nmain\nb\n", File(at, "f.txt").readText())
        gitFinishes(at)
    }

    @Test
    fun a_removal_is_a_whole_file_resolution_and_the_rules_decline_it() = runTest {
        val at = diverged("f.txt", "a\nb\n", null, "a\nb\nc\n")
        val result = kgit(at) { it.merges.merge("topic", MergeOptions(committer = committer, resolver = RulesResolver)) }
        assertIs<MergeResult.Conflicted>(result)
        assertEquals(ConflictKind.RemovedByUs, result.conflicts.single().kind)
        assertIs<Proposal.Declined>(result.proposals.single().proposal)
        val removal = kgit(at) { r -> r.merges.resolve({ listOf(Proposal.WholeFile("f.txt", null)) }) }
        assertTrue(removal.single().passed)
        kgit(at) { it.merges.accept(removal) }
        assertTrue(!File(at, "f.txt").exists())
        assertEquals("", git(at, "ls-files", "f.txt"))
        gitFinishes(at)
    }
}
