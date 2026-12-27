package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.test.runTest

/**
 * The commit-graph housekeeping leaves, against git: the same bytes `git commit-graph write --reachable` writes for the
 * same repository, accepted by `git commit-graph verify` and `git fsck`, after commits git's graph named were removed.
 */
class CommitGraphByGitTest {
    private val root = Files.createTempDirectory("kgit-commit-graph").toRealPath().toFile()
    private var clock = 1_700_800_000L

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
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "@$clock +0000"
            environment()["GIT_COMMITTER_DATE"] = "@$clock +0000"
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

    private fun commit(at: File, message: String, time: Long? = null) {
        clock = time ?: (clock + 60)
        File(at, "${message.replace(' ', '_')}.txt").writeText("$message\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", message)
    }

    /**
     * A history with a merge, an octopus, a tag, a commit dated past 2106 and one far older than its parent, so the
     * graph needs its 34-bit times and its overflow of corrected dates, and a branch that is then deleted.
     */
    private fun history(name: String): File {
        val at = File(root, name).also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        commit(at, "one")
        commit(at, "two")
        for (b in listOf("a", "b", "c")) {
            git(at, "checkout", "-q", "-b", b, "main")
            commit(at, "on $b")
        }
        git(at, "checkout", "-q", "main")
        clock += 60
        git(at, "merge", "-q", "--no-ff", "a", "-m", "merge a")
        clock += 60
        git(at, "merge", "-q", "--no-ff", "b", "c", "-m", "octopus")
        commit(at, "far future", 7_258_118_400L)
        commit(at, "long ago", 1_000L)
        commit(at, "now again", 1_700_900_000L)
        git(at, "tag", "-a", "v1", "-m", "release", "HEAD~2")
        git(at, "checkout", "-q", "-b", "doomed", "main~5")
        commit(at, "doomed one")
        commit(at, "doomed two")
        git(at, "checkout", "-q", "main")
        return at
    }

    /** Deletes the branch git's graph named, and forgets it everywhere, so that housekeeping removes its commits. */
    private fun orphan(at: File) {
        git(at, "branch", "-q", "-D", "doomed")
        git(at, "reflog", "expire", "--expire=all", "--all")
    }

    private suspend fun housekeep(at: File): HousekeepingResult {
        val repository = Repository.open(at.path)
        try {
            return repository.housekeeping.run(pruneOlderThan = Duration.ZERO)
        } finally {
            repository.close()
        }
    }

    /** git writes the same graph for the repository as it is now, and finds nothing wrong. */
    private fun sameAsGits(at: File) {
        val ours = File(at, ".git/objects/info/commit-graph").readBytes()
        val copy = File(root, "${at.name}-copy")
        at.copyRecursively(copy)
        File(copy, ".git/objects/info/commit-graph").delete()
        git(copy, "commit-graph", "write", "--reachable")
        assertContentEquals(File(copy, ".git/objects/info/commit-graph").readBytes(), ours)
        git(at, "commit-graph", "verify")
        git(at, "fsck", "--strict", "--no-dangling")
        assertEquals(git(copy, "log", "--format=%H %P", "--all", "--topo-order"), git(at, "log", "--format=%H %P", "--all", "--topo-order"))
    }

    @Test
    fun aGraphGitWroteIsReplacedWithTheOneGitWouldWrite() = runTest {
        val at = history("collected")
        git(at, "gc", "-q")
        assertTrue(File(at, ".git/objects/info/commit-graph").exists())
        orphan(at)
        val result = housekeep(at)
        assertTrue(result.commitGraphWritten)
        assertTrue(result.unreachableRemoved > 0)
        sameAsGits(at)
    }

    @Test
    fun aSplitChainBecomesOneFile() = runTest {
        val at = history("split")
        git(at, "commit-graph", "write", "--reachable", "--split")
        commit(at, "more")
        git(at, "commit-graph", "write", "--reachable", "--split=no-merge")
        assertTrue(File(at, ".git/objects/info/commit-graphs/commit-graph-chain").exists())
        orphan(at)
        housekeep(at)
        assertFalse(File(at, ".git/objects/info/commit-graphs/commit-graph-chain").exists())
        assertTrue(File(at, ".git/objects/info/commit-graphs").listFiles().orEmpty().none { it.name.endsWith(".graph") })
        sameAsGits(at)
    }

    @Test
    fun whereNoneIsWantedAStaleOneGoes() = runTest {
        val at = history("unwanted")
        git(at, "gc", "-q")
        git(at, "config", "gc.writeCommitGraph", "false")
        orphan(at)
        val result = housekeep(at)
        assertFalse(result.commitGraphWritten)
        assertFalse(File(at, ".git/objects/info/commit-graph").exists())
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun whereNoneIsWantedAndNothingWasRemovedItStays() = runTest {
        val at = history("kept")
        git(at, "gc", "-q")
        git(at, "config", "gc.writeCommitGraph", "false")
        val before = File(at, ".git/objects/info/commit-graph").readBytes()
        housekeep(at)
        assertContentEquals(before, File(at, ".git/objects/info/commit-graph").readBytes())
        git(at, "commit-graph", "verify")
    }

    @Test
    fun aShallowRepositoryGetsNone() = runTest {
        val source = history("deep")
        val at = File(root, "shallow")
        git(root, "clone", "-q", "--depth", "2", "file://${source.path}", at.path)
        val result = housekeep(at)
        assertFalse(result.commitGraphWritten)
        assertFalse(File(at, ".git/objects/info/commit-graph").exists())
        git(at, "fsck", "--no-dangling")
    }
}
