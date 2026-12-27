package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Sparse checkout, sparse indexes and split indexes, against git doing the same in a copy of the same repository: the
 * same pattern file and settings, working tree, skip-worktree bits and status; and each reading the other's index.
 */
class SparseByGitTest {
    private val root = Files.createTempDirectory("kgit-sparse").toRealPath().toFile()
    private var clock = 1_701_000_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_EDITOR"] = "true"
            environment()["GIT_CONFIG_COUNT"] = "1"
            environment()["GIT_CONFIG_KEY_0"] = "advice.sparseIndexExpanded"
            environment()["GIT_CONFIG_VALUE_0"] = "false"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock +0000"
            environment()["GIT_COMMITTER_DATE"] = "$clock +0000"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trimEnd()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun commit(at: File, message: String) {
        clock += 60
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", message)
    }

    private val committer get() = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(clock), 0)

    private val author get() = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(clock), 0)

    /** Two copies of a repository with files at the top and in nested directories, and a branch that changes some. */
    private fun twins(): Pair<File, File> {
        val made = listOf("git", "kgit").map { side ->
            clock = 1_701_000_000L
            val at = File(root, side).also { it.mkdirs() }
            git(at, "init", "-q", "-b", "main")
            git(at, "config", "core.ignorecase", "false")
            for (path in listOf("top.txt", "a/1.txt", "a/b/2.txt", "a/b/c/deep.txt", "c/3.txt", "d/4.txt", "d/e/5.txt", "d/e/f/6.txt", "g h/7.txt")) at.write(path, "$path\n")
            commit(at, "one")
            git(at, "checkout", "-q", "-b", "other")
            at.write("c/3.txt", "c changed on other\n")
            at.write("a/b/2.txt", "a/b changed on other\n")
            at.write("d/new.txt", "new on other\n")
            commit(at, "other")
            git(at, "checkout", "-q", "main")
            at
        }
        return made[0] to made[1]
    }

    /** Every file in the working tree but git's own, by path. */
    private fun files(at: File): Map<String, String> = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile }
        .associate { it.relativeTo(at).path to it.readText() }

    private fun worktreeConfig(at: File): String = File(at, ".git/config.worktree").readText()

    /** The working tree, the index with its skip-worktree bits, the pattern file and the settings are git's. */
    private fun same(theirs: File, ours: File) {
        assertEquals(files(theirs), files(ours))
        assertEquals(git(theirs, "ls-files", "-s", "-t"), git(ours, "ls-files", "-s", "-t"))
        assertEquals(File(theirs, ".git/info/sparse-checkout").readText(), File(ours, ".git/info/sparse-checkout").readText())
        for (key in listOf("core.sparseCheckout", "core.sparseCheckoutCone", "index.sparse", "extensions.worktreeConfig")) {
            assertEquals(run(theirs, "config", "--get", key).second, run(ours, "config", "--get", key).second, key)
        }
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { block(r) } finally { r.close() } }

    @Test
    fun directoriesLeavingTheConeAreCleanedAsGitCleansThem() = runTest {
        val (theirs, ours) = twins()
        for (at in listOf(theirs, ours)) {
            at.write(".gitignore", "*.log\n")
            git(at, "add", ".gitignore")
            commit(at, "ignore logs")
            // Only ignored files under c, untracked ones under d.
            at.write("c/build.log", "log\n")
            at.write("c/deeper/more.log", "log\n")
            at.write("d/notes.txt", "untracked\n")
            at.write("d/e/run.log", "log\n")
        }
        git(theirs, "sparse-checkout", "set", "a")
        val result = kgit(ours) { it.sparseCheckout.set(listOf("a")) }
        same(theirs, ours)
        assertEquals(listOf("d"), result.untracked)

        // `clean` removes the rest, untracked files and all, as `git sparse-checkout clean -f` does.
        assertEquals(listOf("d"), kgit(ours) { it.sparseCheckout.clean(dryRun = true) })
        assertTrue(File(ours, "d/notes.txt").exists())
        git(theirs, "sparse-checkout", "clean", "-f")
        assertEquals(listOf("d"), kgit(ours) { it.sparseCheckout.clean() })
        same(theirs, ours)
        assertEquals(emptyList(), kgit(ours) { it.sparseCheckout.clean() })
    }

    @Test
    fun coneModeAsGitDoesIt() = runTest {
        val (theirs, ours) = twins()
        git(theirs, "sparse-checkout", "set", "a/b", "d/e", "g h")
        kgit(ours) { it.sparseCheckout.set(listOf("a/b", "d/e/", "g h")) }
        same(theirs, ours)
        assertEquals(git(theirs, "sparse-checkout", "list").lines(), kgit(ours) { it.sparseCheckout.list() })
        assertTrue(kgit(ours) { it.sparseCheckout.isCone() })
        assertEquals("", git(ours, "status", "--porcelain"))
        assertTrue(kgit(ours) { it.index.status() }.files.isEmpty())

        git(theirs, "sparse-checkout", "add", "c")
        kgit(ours) { it.sparseCheckout.add(listOf("c")) }
        same(theirs, ours)

        git(theirs, "sparse-checkout", "set", "a")
        kgit(ours) { it.sparseCheckout.set(listOf("a", "a/b")) }
        same(theirs, ours)

        git(theirs, "sparse-checkout", "disable")
        kgit(ours) { it.sparseCheckout.disable() }
        same(theirs, ours)
    }

    @Test
    fun patternsAsGitReadsThem() = runTest {
        val (theirs, ours) = twins()
        val patterns = listOf("/*.txt", "a/", "!a/b/", "*.md", "d/e/f/")
        git(theirs, "sparse-checkout", "set", "--no-cone", *patterns.toTypedArray())
        kgit(ours) { it.sparseCheckout.set(patterns, cone = false) }
        same(theirs, ours)
        assertEquals(git(theirs, "sparse-checkout", "list").lines(), kgit(ours) { it.sparseCheckout.list() })

        git(theirs, "sparse-checkout", "add", "c/")
        kgit(ours) { it.sparseCheckout.add(listOf("c/")) }
        same(theirs, ours)
    }

    @Test
    fun aChangedFileIsLeftAndThenTakenOnReapply() = runTest {
        val (theirs, ours) = twins()
        for (at in listOf(theirs, ours)) at.write("c/3.txt", "changed here\n")
        git(theirs, "sparse-checkout", "set", "a")
        val result = kgit(ours) { it.sparseCheckout.set(listOf("a")) }
        assertEquals(listOf("c/3.txt"), result.left)
        same(theirs, ours)
        for (at in listOf(theirs, ours)) git(at, "checkout", "--", "c/3.txt")
        git(theirs, "sparse-checkout", "reapply")
        assertEquals(emptyList(), kgit(ours) { it.sparseCheckout.reapply() }.left)
        same(theirs, ours)
    }

    @Test
    fun refusedAsGitRefuses() = runTest {
        val (_, ours) = twins()
        kgit(ours) { repository ->
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.sparseCheckout.list() }.failure)
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.sparseCheckout.add(listOf("a")) }.failure)
            for (bad in listOf("a*", "/a", "a[1]", "a\\b")) {
                assertEquals(GitFailure.Refused, assertFailsWith<GitException>(bad) { repository.sparseCheckout.set(listOf(bad)) }.failure)
            }
        }
        assertEquals(128, run(ours, "sparse-checkout", "set", "a*").first)
        assertEquals(128, run(ours, "sparse-checkout", "set", "/a").first)
    }

    @Test
    fun checkoutMergeAndStashKeepToThePatterns() = runTest {
        val (theirs, ours) = twins()
        git(theirs, "sparse-checkout", "set", "a/b/c", "d")
        kgit(ours) { it.sparseCheckout.set(listOf("a/b/c", "d")) }
        same(theirs, ours)

        // Switching to a branch that changes files the patterns leave out writes none of them.
        clock += 60
        git(theirs, "checkout", "-q", "other")
        kgit(ours) { it.checkout.switchTo("other", person = committer) }
        same(theirs, ours)
        clock += 60
        git(theirs, "checkout", "-q", "main")
        kgit(ours) { it.checkout.switchTo("main", person = committer) }
        same(theirs, ours)

        // A clean merge keeps them out too.
        clock += 60
        git(theirs, "merge", "-q", "--no-ff", "-m", "merge other", "other")
        kgit(ours) { it.merges.merge("other", MergeOptions(fastForward = FastForward.Never, message = "merge other", committer = committer, author = author)) }
        same(theirs, ours)
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))

        // Stashing a change inside the patterns, and applying it back.
        for (at in listOf(theirs, ours)) at.write("d/4.txt", "stashed\n")
        clock += 60
        git(theirs, "stash", "-q")
        kgit(ours) { it.stash.push(person = committer) }
        same(theirs, ours)
        git(theirs, "stash", "pop", "-q")
        kgit(ours) { it.stash.pop() }
        same(theirs, ours)
    }

    @Test
    fun aConflictOutsideThePatternsIsCheckedOut() = runTest {
        val (theirs, ours) = twins()
        for (at in listOf(theirs, ours)) {
            at.write("c/3.txt", "c changed on main\n")
            commit(at, "main changes c")
        }
        git(theirs, "sparse-checkout", "set", "a")
        kgit(ours) { it.sparseCheckout.set(listOf("a")) }
        same(theirs, ours)
        clock += 60
        run(theirs, "merge", "-q", "-m", "merge other", "other")
        val result = kgit(ours) { it.merges.merge("other", MergeOptions(message = "merge other", committer = committer)) }
        assertTrue(result is MergeResult.Conflicted, "$result")
        assertEquals(files(theirs), files(ours))
        assertEquals(git(theirs, "ls-files", "-s", "-t"), git(ours, "ls-files", "-s", "-t"))
    }

    @Test
    fun sparseIndexesEachReadsTheOthers() = runTest {
        val (theirs, ours) = twins()
        git(theirs, "sparse-checkout", "set", "--sparse-index", "a/b")
        kgit(ours) { it.sparseCheckout.set(listOf("a/b"), sparseIndex = true) }
        same(theirs, ours)
        // The index itself keeps the directories left out as single entries, as git's does.
        assertEquals(git(theirs, "ls-files", "--sparse", "-s", "-t"), git(ours, "ls-files", "--sparse", "-s", "-t"))
        // kgit reads git's sparse index whole.
        val expected = git(theirs, "ls-files", "-s").lines()
        val read = kgit(theirs) { r -> r.index.entries().map { "${modeOf(it)} ${it.id} ${it.stage}\t${it.path}" } }
        assertEquals(expected, read)
        // A change kgit stages keeps the index sparse, and git reads it.
        ours.write("a/b/2.txt", "staged by kgit\n")
        kgit(ours) { it.index.stage("a/b/2.txt") }
        assertEquals(git(theirs, "ls-files", "--sparse", "-s").lines().size, git(ours, "ls-files", "--sparse", "-s").lines().size)
        assertTrue(git(ours, "ls-files", "--sparse", "-s").contains("040000"))
        assertEquals("M  a/b/2.txt", git(ours, "status", "--porcelain"))
    }

    private fun modeOf(entry: IndexEntry): String = when (entry.mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "040000"
    }

    @Test
    fun splitIndexesEachReadsTheOthers() = runTest {
        val (theirs, _) = twins()
        git(theirs, "update-index", "--split-index")
        theirs.write("top.txt", "changed\n")
        theirs.write("new.txt", "new\n")
        git(theirs, "add", "top.txt", "new.txt")
        git(theirs, "rm", "-q", "--cached", "c/3.txt")
        assertTrue(File(theirs, ".git").list()!!.any { it.startsWith("sharedindex.") })
        // kgit reads the split index whole.
        val expected = git(theirs, "ls-files", "-s").lines()
        assertEquals(expected, kgit(theirs) { r -> r.index.entries().map { "${modeOf(it)} ${it.id} ${it.stage}\t${it.path}" } })
        // kgit stages on top of it, and keeps it split on the same shared index, as git does with core.splitIndex unset.
        val shared = File(theirs, ".git").list()!!.filter { it.startsWith("sharedindex.") }.toSet()
        theirs.write("a/1.txt", "changed by kgit\n")
        kgit(theirs) { it.index.stage("a/1.txt") }
        assertEquals(shared, File(theirs, ".git").list()!!.filter { it.startsWith("sharedindex.") }.toSet())
        assertTrue(String(File(theirs, ".git/index").readBytes(), Charsets.ISO_8859_1).contains("link"))
        assertEquals("M  a/1.txt\nD  c/3.txt\nA  new.txt\nM  top.txt\n?? c/", git(theirs, "status", "--porcelain"))
        git(theirs, "fsck", "--no-dangling")

        // core.splitIndex false makes kgit write it whole, and true split again on a new shared index.
        git(theirs, "config", "core.splitIndex", "false")
        theirs.write("a/1.txt", "again\n")
        kgit(theirs) { it.index.stage("a/1.txt") }
        assertTrue(!String(File(theirs, ".git/index").readBytes(), Charsets.ISO_8859_1).contains("link"))
        git(theirs, "config", "core.splitIndex", "true")
        theirs.write("a/1.txt", "once more\n")
        kgit(theirs) { it.index.stage("a/1.txt") }
        val index = File(theirs, ".git/index").readBytes()
        assertTrue(String(index, Charsets.ISO_8859_1).contains("link"))
        val named = File(theirs, ".git").list()!!.filter { it.startsWith("sharedindex.") }
        assertTrue(named.any { it !in shared }, "$named")
        assertEquals("M  a/1.txt\nD  c/3.txt\nA  new.txt\nM  top.txt\n?? c/", git(theirs, "status", "--porcelain"))
        git(theirs, "update-index", "--refresh")
        // git agrees what it holds, entry for entry.
        val copy = File(root, "copy").also { theirs.copyRecursively(it) }
        git(copy, "update-index", "--no-split-index")
        assertEquals(git(copy, "ls-files", "-s"), git(theirs, "ls-files", "-s"))
    }
}
