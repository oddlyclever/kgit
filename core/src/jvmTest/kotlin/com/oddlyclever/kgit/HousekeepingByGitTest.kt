package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/** Housekeeping in repositories git made, and what git then says of them. */
class HousekeepingByGitTest {
    private val root = Files.createTempDirectory("kgit-housekeeping").toRealPath().toFile()
    private var clock = 1_700_100_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, input: ByteArray? = null): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_AUTHOR_DATE"] = "$clock +0000"
            environment()["GIT_COMMITTER_DATE"] = "$clock +0000"
        }.start()
        if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trim()
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    /** Source files of the kind a project keeps, each edited a little in each of [commits] commits, all loose. */
    private fun history(commits: Int = 12, files: Int = 40): File {
        val at = File(root, "history")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "gc.auto", "0")
        val random = Random(7)
        val words = listOf("val", "fun", "return", "count", "name", "list", "when", "else", "if", "map", "filter", "value", "size")
        val bodies = List(files) { f -> MutableList(60 + f) { line -> "    ${words[(line * 7 + f) % words.size]}($line, ${random.nextInt(1000)}) // ${words[random.nextInt(words.size)]}" } }
        repeat(commits) { c ->
            clock += 3600
            bodies.forEachIndexed { f, body ->
                if ((f + c) % 3 == 0) {
                    body[random.nextInt(body.size)] = "    changed($c, ${random.nextInt(1000)})"
                    if (c % 2 == 0) body.add(random.nextInt(body.size), "    added($c)")
                }
                at.write("src/module${f % 4}/File$f.kt", "package example\n\nfun file$f() {\n${body.joinToString("\n")}\n}\n")
            }
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "Commit $c")
            if (c == 4) git(at, "tag", "-a", "v1", "-m", "Version 1")
            if (c == 8) git(at, "branch", "topic")
        }
        return at
    }

    private fun listing(at: File, vararg what: String) = git(at, *what).lines().sorted()

    /** Every reachable object's id and contents, as git reads them. */
    private fun everything(at: File): String = git(at, "cat-file", "--batch-all-objects", "--batch-check", "--unordered").lines().sorted().joinToString("\n")

    private fun run(check: suspend () -> Unit) = runTest(timeout = 10.minutes) { check() }

    @Test
    fun packs_what_git_reads_and_verifies() = run {
        val at = history()
        val objects = listing(at, "rev-list", "--objects", "--all")
        val references = git(at, "show-ref", "-d")
        val log = git(at, "log", "--all", "--format=%H %T %P")
        File(at, "loose-and-unreachable.txt").writeText("not reached\n")
        val unreachable = git(at, "hash-object", "-w", "loose-and-unreachable.txt")

        val repository = Repository.open(at.path)
        val result = repository.housekeeping.run()
        repository.close()

        assertEquals(objects.size, result.objectsPacked, "$result")
        assertTrue(result.deltas > objects.size / 3, "$result")
        assertTrue(result.bytesAfter * 2 < result.bytesBefore, "$result")
        assertEquals(0, result.unreachableRemoved, "a new object nothing reaches stays")
        git(at, "fsck", "--strict", "--no-dangling")
        assertEquals(objects, listing(at, "rev-list", "--objects", "--all"))
        assertEquals(references, git(at, "show-ref", "-d"))
        assertEquals(log, git(at, "log", "--all", "--format=%H %T %P"))
        val counted = git(at, "count-objects", "-v").lines().associate { it.substringBefore(':') to it.substringAfter(": ") }
        assertEquals("1", counted["count"], "only the object nothing reaches is loose: $counted")
        assertEquals("1", counted["packs"])
        assertEquals(unreachable, git(at, "hash-object", "loose-and-unreachable.txt"))
        git(at, "cat-file", "-e", unreachable)

        val pack = File(at, ".git/objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }
        val verified = git(at, "verify-pack", "-v", pack.path)
        assertTrue(verified.contains("chain length = "), verified)
        // References are packed, and git reads them all from there.
        assertTrue(File(at, ".git/refs/heads").listFiles()!!.isEmpty())
        assertTrue(File(at, ".git/packed-refs").readText().contains("^"), "the annotated tag's commit is recorded")
        assertEquals(result.referencesPacked, 3)

        // Again: nothing more to do, and still sound.
        val again = Repository.open(at.path).housekeeping.run()
        assertEquals(0, again.packsRemoved)
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun reads_what_git_gc_packed() = run {
        val at = history()
        git(at, "gc", "--aggressive", "--quiet")
        val repository = Repository.open(at.path)
        for (line in git(at, "rev-list", "--objects", "--all").lines()) {
            val id = ObjectId.parse(line.substringBefore(' '))
            val ours = repository.objects.read(id)
            val kind = git(at, "cat-file", "-t", id.toString())
            assertEquals(kind, ours::class.simpleName!!.lowercase())
        }
        val file = repository.files.read(repository.resolve("main"), "src/module1/File5.kt").text()
        assertEquals(git(at, "show", "main:src/module1/File5.kt"), file.trimEnd())
        // And kgit's housekeeping of git's packs, which git reads again.
        repository.housekeeping.run()
        repository.close()
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun what_nothing_reaches_goes_once_old_enough() = run {
        val at = history(commits = 4, files = 6)
        fun age(id: String, by: Duration) {
            val file = File(at, ".git/objects/${id.take(2)}/${id.substring(2)}")
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(System.currentTimeMillis() - by.inWholeMilliseconds))
        }
        val old = git(at, "hash-object", "-w", "--stdin", input = "old and unreached\n".toByteArray())
        val recent = git(at, "hash-object", "-w", "--stdin", input = "recent and unreached\n".toByteArray())
        age(old, 15.days)
        age(recent, 1.days)
        // A pack of objects nothing reaches either, one old and one recent, as a fetch of a branch since deleted leaves.
        val inOldPack = git(at, "hash-object", "-w", "--stdin", input = "in an old pack\n".toByteArray())
        val inRecentPack = git(at, "hash-object", "-w", "--stdin", input = "in a recent pack\n".toByteArray())
        for ((id, by) in listOf(inOldPack to 20.days, inRecentPack to 2.hours)) {
            val name = git(at, "pack-objects", "-q", ".git/objects/pack/pack", input = "$id\n".toByteArray())
            Files.setLastModifiedTime(File(at, ".git/objects/pack/pack-$name.pack").toPath(), FileTime.fromMillis(System.currentTimeMillis() - by.inWholeMilliseconds))
            File(at, ".git/objects/${id.take(2)}/${id.substring(2)}").delete()
        }
        // What a reflog names stays, though no branch does. The history is dated long ago, so its reflog entries are
        // kept from expiring here: what expiry does is tested on its own.
        git(at, "config", "gc.reflogExpire", "never")
        git(at, "config", "gc.reflogExpireUnreachable", "never")
        git(at, "checkout", "-q", "-b", "gone")
        at.write("gone.txt", "on a branch that goes\n")
        git(at, "add", "gone.txt")
        git(at, "commit", "-q", "-m", "Gone")
        val inReflog = git(at, "rev-parse", "HEAD:gone.txt")
        git(at, "checkout", "-q", "main")
        git(at, "branch", "-q", "-D", "gone")
        // And what only the index names.
        at.write("staged.txt", "only staged\n")
        git(at, "add", "staged.txt")
        val staged = git(at, "rev-parse", ":staged.txt")
        age(staged, 30.days)

        val result = Repository.open(at.path).housekeeping.run()
        assertEquals(2, result.unreachableRemoved, "$result")
        fun has(id: String) = runCatching { git(at, "cat-file", "-e", id) }.isSuccess
        assertTrue(!has(old) && !has(inOldPack), "old and unreached goes")
        assertTrue(has(recent) && has(inRecentPack), "recent and unreached stays")
        assertTrue(has(inReflog) && has(staged), "what a reflog or the index names stays")
        git(at, "fsck", "--strict", "--no-dangling")

        // With nothing allowed to wait, all of it goes but what the reflog and the index name.
        Repository.open(at.path).housekeeping.run(pruneOlderThan = Duration.ZERO)
        assertTrue(!has(recent) && !has(inRecentPack))
        assertTrue(has(inReflog) && has(staged))
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun waits_for_git_gc() = run {
        val at = history(commits = 2, files = 3)
        val pid = File(at, ".git/gc.pid")
        pid.writeText("12345 another-machine\n")
        val repository = Repository.open(at.path)
        val refused = assertFailsWith<GitException> { repository.housekeeping.run() }
        assertEquals(GitFailure.Storage, refused.failure)
        assertTrue(File(at, ".git/objects/pack").listFiles()!!.none { it.name.endsWith(".pack") }, "nothing was packed")
        // One left long ago by a run that did not finish is git's to take over, and kgit's.
        Files.setLastModifiedTime(pid.toPath(), FileTime.fromMillis(System.currentTimeMillis() - 13.hours.inWholeMilliseconds))
        repository.housekeeping.run()
        assertTrue(!pid.exists(), "the lock is let go")
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun runs_when_git_would() = run {
        val at = history(commits = 2, files = 3)
        val repository = Repository.open(at.path)
        git(at, "config", "gc.auto", "0")
        assertTrue(!repository.housekeeping.isNeeded())
        git(at, "config", "gc.autoPackLimit", "1")
        repeat(2) { git(at, "repack", "-q") ; git(at, "commit", "-q", "--allow-empty", "-m", "More $it") }
        git(at, "config", "gc.auto", "6700")
        assertTrue(repository.housekeeping.isNeeded())

        // Allowed to, kgit runs it after a commit.
        repository.housekeeping.automatic = true
        repository.checkout.switchTo("main")
        File(at, "after.txt").writeText("after\n")
        repository.index.stage("after.txt")
        repository.commits.create("After", author = Person("A. Author", "author@example.com", kotlin.time.Clock.System.now()))
        assertTrue(!repository.housekeeping.isNeeded())
        assertEquals(1, File(at, ".git/objects/pack").listFiles()!!.count { it.name.endsWith(".pack") })
        repository.close()
        git(at, "fsck", "--strict", "--no-dangling")
    }

    /**
     * A long history of text files edited a few lines at a time, as source and documents are, with every object loose as
     * kgit's commits leave them: how much smaller housekeeping makes it, and how that compares with git's own `gc`.
     */
    @Test
    fun a_long_history_shrinks() = run {
        val copy = File(root, "long.git")
        git(root, "init", "-q", "--bare", copy.path)
        git(copy, "fast-import", "--quiet", input = longHistory())
        val packs = File(copy, "objects/pack")
        val pack = packs.listFiles()!!.single { it.name.endsWith(".pack") }
        val bytes = pack.readBytes()
        packs.listFiles()!!.forEach { it.delete() }
        git(copy, "unpack-objects", "-q", input = bytes)
        val objects = listing(copy, "rev-list", "--objects", "--all")
        val theirs = File(root, "theirs.git")
        check(ProcessBuilder("cp", "-a", copy.path, theirs.path).start().waitFor() == 0)

        val started = System.nanoTime()
        val result = Repository.open(copy.path).housekeeping.run()
        val seconds = (System.nanoTime() - started) / 1e9
        git(copy, "fsck", "--strict", "--no-dangling")
        assertEquals(objects, listing(copy, "rev-list", "--objects", "--all"))
        val ours = packs.listFiles()!!.filter { it.name.endsWith(".pack") || it.name.endsWith(".idx") }.sumOf { it.length() }
        // git's own gc of the same loose objects, for comparison.
        git(theirs, "gc", "-q", "--prune=now")
        val gits = File(theirs, "objects/pack").listFiles()!!.filter { it.name.endsWith(".pack") || it.name.endsWith(".idx") }.sumOf { it.length() }
        println("Long history, ${objects.size} objects: ${result.bytesBefore} bytes loose, $ours after kgit's housekeeping ($seconds s, ${result.deltas} deltas), $gits after git gc")
        assertTrue(result.bytesAfter * 10 < result.bytesBefore * 6, "$result")
        assertTrue(ours * 4 < gits * 5, "kgit's pack is within a quarter of git's: $ours, $gits")
        assertEquals(ours, result.bytesAfter)
    }

    /**
     * 600 commits to 60 text files in 12 folders, as `git fast-import` reads them: each commit rewrites, adds and removes
     * a few lines of one to three files. The same every time, since the numbers it is made from are.
     */
    private fun longHistory(): ByteArray {
        val random = Random(20)
        val words = List(1500) { String(CharArray(random.nextInt(2, 11)) { 'a' + random.nextInt(26) }) }
        // Some words are used far more than others, as in any text, which is what a compressor has to work with.
        fun word() = words[(words.size * random.nextDouble() * random.nextDouble() * random.nextDouble()).toInt()]
        fun line() = " ".repeat(4 * random.nextInt(4)) + List(random.nextInt(1, 14)) { word() }.joinToString(" ")
        val files = List(60) { "part${it % 12}/file$it.txt" to MutableList(random.nextInt(20, 500)) { line() } }
        val stream = StringBuilder()
        fun data(text: String) = stream.append("data ${text.length}\n$text\n")
        repeat(600) { commit ->
            stream.append("commit refs/heads/main\ncommitter A. Author <author@example.com> ${1_700_000_000 + commit * 3600} +0000\n")
            data("Change $commit: ${line().trim()}")
            val changed = if (commit == 0) files else files.shuffled(random).take(random.nextInt(1, 4))
            for ((path, lines) in changed) {
                if (commit > 0) repeat(random.nextInt(1, 8)) {
                    val at = random.nextInt(lines.size)
                    when (random.nextInt(4)) {
                        0 -> lines.add(at, line())
                        1 -> if (lines.size > 10) lines.removeAt(at)
                        else -> lines[at] = line()
                    }
                }
                stream.append("M 100644 inline $path\n")
                data(lines.joinToString("\n", postfix = "\n"))
            }
        }
        return stream.append("done\n").toString().encodeToByteArray()
    }

    /** git's exit status for [arguments], for commands that stop with a conflict on purpose. */
    private fun status(at: File, vararg arguments: String): Int {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
        }.start()
        process.outputStream.close()
        process.inputStream.readBytes()
        return process.waitFor()
    }

    /**
     * A branch of three commits no reflog names, and a main that changed the same line, in a new repository; returns it
     * and the three commits, oldest first.
     */
    private fun queued(name: String): Pair<File, List<String>> {
        val at = File(root, name)
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        at.write("f.txt", "base\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "base")
        val base = git(at, "rev-parse", "HEAD")
        var parent = base
        val made = ArrayList<String>()
        for (word in listOf("one", "two", "three")) {
            val blob = git(at, "hash-object", "-w", "--stdin", input = "$word\n".toByteArray())
            val tree = git(at, "mktree", input = "100644 blob $blob\tf.txt\n".toByteArray())
            parent = git(at, "commit-tree", tree, "-p", parent, "-m", word)
            made += parent
        }
        git(at, "branch", "topic", parent)
        at.write("f.txt", "main\n")
        git(at, "commit", "-q", "-am", "main")
        return at to made
    }

    @Test
    fun what_a_stopped_cherry_pick_or_rebase_still_has_to_do_is_kept() = runTest {
        // A cherry-pick of three stopped at the first; their branch deleted, nothing else names them but the sequencer.
        val (picking, picked) = queued("picking")
        assertEquals(1, status(picking, "cherry-pick", *picked.toTypedArray()))
        git(picking, "branch", "-D", "topic")
        Repository.open(picking.path).let { it.housekeeping.run(pruneOlderThan = Duration.ZERO); it.close() }
        for (id in picked) git(picking, "cat-file", "-e", id)

        // A rebase of a commit, not a branch, stopped at the first: only rebase-merge names what it is still to apply.
        val (rebasing, rebased) = queued("rebasing")
        git(rebasing, "branch", "-D", "topic")
        assertEquals(1, status(rebasing, "rebase", "main", rebased.last()))
        File(rebasing, ".git/logs/HEAD").delete()
        Repository.open(rebasing.path).let { it.housekeeping.run(pruneOlderThan = Duration.ZERO); it.close() }
        for (id in rebased) git(rebasing, "cat-file", "-e", id)
        git(rebasing, "checkout", "--theirs", "f.txt")
        git(rebasing, "add", "f.txt")
        assertEquals(0, status(rebasing, "-c", "core.editor=true", "rebase", "--continue"))
    }
}
