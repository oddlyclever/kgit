package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.test.runTest

/**
 * Reflog expiry against `git reflog expire --all` on copies of the same repository at the same moment: the same entries
 * left in every reflog, under every setting git reads, and the same objects left once housekeeping has pruned.
 */
class ReflogExpiryByGitTest {
    private val root = Files.createTempDirectory("kgit-reflog").toRealPath().toFile()
    private val day = 24L * 60 * 60
    private val now = System.currentTimeMillis() / 1000
    private var made = 0

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun run(at: File, vararg arguments: String, time: Long? = null): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "A. Person"
            environment()["GIT_AUTHOR_EMAIL"] = "person@example.com"
            environment()["GIT_COMMITTER_NAME"] = "A. Person"
            environment()["GIT_COMMITTER_EMAIL"] = "person@example.com"
            if (time != null) {
                environment()["GIT_AUTHOR_DATE"] = "$time +0000"
                environment()["GIT_COMMITTER_DATE"] = "$time +0000"
            }
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String, ago: Double? = null): String {
        val (code, output) = run(at, *arguments, time = ago?.let { now - (it * day).toLong() })
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun File.log(path: String, old: String, new: String, ago: Int, message: String) =
        File(this, ".git/logs/$path").also { it.parentFile.mkdirs() }.appendText("$old $new A. Person <person@example.com> ${now - ago * day} +0000\t$message\n")

    private val zero = "0".repeat(40)

    /**
     * A repository whose reflogs hold every kind of entry: reachable ones of every age, amended commits nothing else
     * reaches, `HEAD` on a commit only another branch has and on a detached one, a tag's, a remote branch's, one whose
     * branch is gone, ones naming an object that is not there, and a linked checkout's `HEAD`.
     */
    private fun scenario(): File {
        val at = File(root, "source")
        if (at.exists()) return at
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "core.logAllRefUpdates", "true")
        at.write("s.txt", "s\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "root", ago = 200.0)
        for (age in listOf(120, 95, 80, 60, 45, 35, 25, 15, 5)) {
            at.write("f.txt", "$age\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "r$age", ago = age.toDouble())
        }
        git(at, "checkout", "-q", "-b", "am", ago = 130.0)
        for (age in listOf(120, 95, 80, 60, 45, 35, 25, 15, 5)) {
            at.write("u.txt", "u$age\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "u$age", ago = age + 0.2)
            at.write("u.txt", "v$age\n")
            git(at, "add", "-A")
            git(at, "commit", "-q", "--amend", "-m", "v$age", ago = age + 0.1)
        }
        git(at, "checkout", "-q", "main", ago = 56.0)
        git(at, "checkout", "-q", "-b", "side", ago = 55.0)
        at.write("g.txt", "side\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "side", ago = 50.0)
        git(at, "checkout", "-q", "--detach", "main", ago = 44.0)
        at.write("d.txt", "detached\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "detached", ago = 42.0)
        git(at, "checkout", "-q", "main", ago = 41.0)
        git(at, "tag", "-a", "-m", "tag", "t1", ago = 40.0)
        val main = git(at, "rev-parse", "main")
        val side = git(at, "rev-parse", "side")
        at.log("refs/tags/t1", zero, git(at, "rev-parse", "t1"), 40, "tag")
        at.log("refs/heads/x/gone", zero, side, 40, "its branch is gone")
        at.log("refs/heads/x/gone", side, side, 5, "lately")
        git(at, "update-ref", "refs/remotes/origin/main", main)
        at.log("refs/remotes/origin/main", zero, main, 100, "fetch: long ago")
        at.log("refs/remotes/origin/main", main, main, 20, "fetch: lately")
        git(at, "worktree", "add", "-q", "-b", "elsewhere", File(root, "linked").path, "side", ago = 1.0)
        val linked = File(at, ".git/worktrees/linked/logs/HEAD")
        linked.appendText("$main $side A. Person <person@example.com> ${now - 100 * day} +0000\tlinked, long ago\n")
        linked.appendText("$side $main A. Person <person@example.com> ${now - 40 * day} +0000\tlinked, unreachable from HEAD's own\n")
        return at
    }

    /** Two copies of the scenario, kgit's and git's, each with [settings] set. */
    private fun twins(vararg settings: Pair<String, String>): Pair<File, File> {
        val source = scenario()
        val n = made++
        val ours = File(root, "kgit$n")
        val theirs = File(root, "git$n")
        for (copy in listOf(ours, theirs)) {
            check(ProcessBuilder("cp", "-a", source.path, copy.path).start().waitFor() == 0)
            for ((key, value) in settings) git(copy, "config", key, value)
        }
        return ours to theirs
    }

    /** Every reflog's text, by path below `.git`. */
    private fun reflogs(at: File): Map<String, String> {
        val git = File(at, ".git")
        return git.walkTopDown().filter { it.isFile && it.relativeTo(git).path.split('/').let { parts -> "logs" in parts } }
            .associate { it.relativeTo(git).path to it.readText() }
    }

    /** That kgit left the reflogs git left, saying which lines differ where they do not. */
    private fun sameReflogs(theirs: File, ours: File, what: String = "") {
        val git = reflogs(theirs)
        val kgit = reflogs(ours)
        val differences = (git.keys + kgit.keys).sorted().mapNotNull { path ->
            val g = git[path]?.lines().orEmpty()
            val k = kgit[path]?.lines().orEmpty()
            if (g == k) null else "$path: only git kept ${g - k.toSet()}; only kgit kept ${k - g.toSet()}" + if (path !in kgit || path !in git) " (file in ${if (path in git) "git" else "kgit"} only)" else ""
        }
        assertTrue(differences.isEmpty(), "$what\n" + differences.joinToString("\n"))
    }

    private suspend fun expireBoth(vararg settings: Pair<String, String>): Pair<File, File> {
        val (ours, theirs) = twins(*settings)
        val repository = Repository.open(ours.path)
        repository.housekeeping.expireReflogs()
        repository.close()
        git(theirs, "reflog", "expire", "--all")
        sameReflogs(theirs, ours, settings.joinToString())
        git(ours, "fsck", "--strict", "--no-dangling")
        return ours to theirs
    }

    private val documented = arrayOf("gc.reflogExpire" to "90.days.ago", "gc.reflogExpireUnreachable" to "30.days.ago")

    @Test
    fun the_entries_left_are_git_s() = runTest {
        val (ours, _) = expireBoth(*documented)
        // What was expired, so that the comparison is not of nothing.
        val before = reflogs(scenario())
        val after = reflogs(ours)
        assertTrue(before.values.sumOf { it.lines().size } > after.values.sumOf { it.lines().size } + 20)
        // HEAD keeps an entry only the side branch reaches, and loses the detached commit's.
        assertTrue("commit: side" in after.getValue("logs/HEAD"))
        assertTrue("commit: detached" !in after.getValue("logs/HEAD"))
    }

    @Test
    fun an_entry_naming_an_object_not_here_counts_as_reachable() = runTest {
        val (ours, theirs) = twins(*documented)
        for (at in listOf(ours, theirs)) {
            val main = git(at, "rev-parse", "main")
            val ghost = "1234567890123456789012345678901234567890"
            at.log("refs/heads/main", main, ghost, 100, "a commit not here, long ago")
            at.log("refs/heads/main", ghost, main, 50, "a commit not here")
        }
        Repository.open(ours.path).let { it.housekeeping.expireReflogs(); it.close() }
        git(theirs, "reflog", "expire", "--all")
        sameReflogs(theirs, ours)
        assertTrue("a commit not here\n" in File(ours, ".git/logs/refs/heads/main").readText())
    }

    @Test
    fun the_special_values_are_read_as_git_reads_them() = runTest {
        expireBoth("gc.reflogExpire" to "never", "gc.reflogExpireUnreachable" to "now")
        expireBoth("gc.reflogExpire" to "never", "gc.reflogExpireUnreachable" to "all")
        expireBoth("gc.reflogExpire" to "false", "gc.reflogExpireUnreachable" to "false")
        expireBoth("gc.reflogExpire" to "all", "gc.reflogExpireUnreachable" to "30.days.ago")
        expireBoth("gc.reflogExpire" to "2.weeks.ago", "gc.reflogExpireUnreachable" to "30.days")
        expireBoth("gc.reflogExpire" to "90", "gc.reflogExpireUnreachable" to "1.month.ago")
    }

    @Test
    fun patterns_speak_for_their_references_and_the_first_that_matches_decides() = runTest {
        expireBoth(*documented, "gc.refs/heads/a*.reflogExpire" to "50.days.ago", "gc.refs/heads/am.reflogExpire" to "never")
        expireBoth(*documented, "gc.refs/heads/am.reflogExpire" to "never", "gc.refs/heads/a*.reflogExpire" to "50.days.ago")
        expireBoth(*documented, "gc.refs/heads/a*.reflogExpireUnreachable" to "10.days.ago")
        expireBoth(*documented, "gc.refs/remotes/*.reflogExpire" to "10.days.ago")
    }

    @Test
    fun unset_expiries_are_git_s_documented_defaults() = runTest {
        val (ours, theirs) = twins()
        Repository.open(ours.path).let { it.housekeeping.expireReflogs(); it.close() }
        for ((key, value) in documented) git(theirs, "config", key, value)
        git(theirs, "reflog", "expire", "--all")
        sameReflogs(theirs, ours)
    }

    @Test
    fun a_reference_git_holds_locked_keeps_its_reflog_for_the_next_time() = runTest {
        val (ours, _) = twins(*documented)
        val before = File(ours, ".git/logs/refs/heads/am").readText()
        val lock = File(ours, ".git/refs/heads/am.lock").also { it.writeText("") }
        Repository.open(ours.path).let { it.housekeeping.expireReflogs(); it.close() }
        assertEquals(before, File(ours, ".git/logs/refs/heads/am").readText())
        assertTrue(lock.exists(), "git's lock is left alone")
        lock.delete()
        Repository.open(ours.path).let { it.housekeeping.expireReflogs(); it.close() }
        assertTrue(File(ours, ".git/logs/refs/heads/am").readText().length < before.length)
    }

    @Test
    fun housekeeping_then_prunes_what_git_gc_prunes() = runTest {
        val (ours, theirs) = twins(*documented, "gc.pruneExpire" to "now")
        fun objects(at: File) = git(at, "cat-file", "--batch-all-objects", "--batch-check=%(objectname)").lines().toSet()
        val before = objects(ours)
        val result = Repository.open(ours.path).let { r -> r.housekeeping.run(pruneOlderThan = Duration.ZERO).also { r.close() } }
        assertTrue(result.reflogEntriesExpired > 0, "$result")
        git(theirs, "gc", "--quiet", "--prune=now")
        sameReflogs(theirs, ours)
        assertEquals(objects(theirs), objects(ours))
        assertTrue(objects(ours).size < before.size, "the amended commits only old entries named went")
        git(ours, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun a_detached_head_s_own_entries_expire_as_git_s_do() = runTest {
        // HEAD detached at a commit no branch has, its entries past the unreachable expiry: git expires them, though
        // HEAD names the commit; the commit itself stays, since HEAD keeps it from being pruned.
        val source = File(root, "detached-source")
        source.mkdirs()
        git(source, "init", "-q", "-b", "main")
        source.write("a.txt", "a\n")
        git(source, "add", "-A")
        git(source, "commit", "-q", "-m", "one", ago = 50.0)
        git(source, "checkout", "-q", "--detach", ago = 45.0)
        source.write("d.txt", "detached\n")
        git(source, "add", "-A")
        git(source, "commit", "-q", "-m", "detached", ago = 42.0)
        val ours = File(root, "detached-kgit")
        val theirs = File(root, "detached-git")
        for (copy in listOf(ours, theirs)) {
            check(ProcessBuilder("cp", "-a", source.path, copy.path).start().waitFor() == 0)
            for ((key, value) in documented) git(copy, "config", key, value)
        }
        Repository.open(ours.path).let { it.housekeeping.run(pruneOlderThan = Duration.ZERO); it.close() }
        git(theirs, "reflog", "expire", "--all")
        sameReflogs(theirs, ours)
        assertTrue("commit: detached" !in reflogs(ours).getValue("logs/HEAD"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        git(ours, "fsck", "--strict", "--no-dangling")
    }
}
