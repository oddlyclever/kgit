package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * What housekeeping writes beside its pack, against git: the reverse index git's own `index-pack` would write for the
 * same pack, byte for byte, and a bitmap built from the old pack's bitmaps that is the same as one built from scratch.
 */
class PackFilesByGitTest {
    private val root = Files.createTempDirectory("kgit-pack-files").toRealPath().toFile()
    private var clock = 1_700_800_000L

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String): String {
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
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trim()
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    /** A history with branches that fork and merge, tags, and files that move. */
    private fun history(name: String = "history", commits: Int = 120): File {
        val at = File(root, name)
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "gc.auto", "0")
        val random = Random(17)
        fun commit(message: String) {
            clock += 600
            git(at, "add", "-A")
            git(at, "commit", "-q", "--allow-empty", "-m", message)
        }
        repeat(commits) { c ->
            repeat(3) { at.write("src/part${random.nextInt(6)}/File${random.nextInt(20)}.kt", "fun f() = ${random.nextInt()}\n") }
            if (c % 11 == 5) File(at, "src/part${random.nextInt(6)}").takeIf { it.exists() }?.renameTo(File(at, "src/moved$c"))
            commit("Commit $c")
            if (c % 10 == 4) {
                git(at, "checkout", "-q", "-b", "topic$c")
                at.write("topic/$c.txt", "topic $c\n")
                commit("Topic $c")
                git(at, "checkout", "-q", "main")
                if (c % 20 == 4) git(at, "merge", "-q", "--no-ff", "-m", "Merge topic$c", "topic$c")
            }
            if (c % 15 == 0) git(at, "tag", "-a", "v$c", "-m", "Version $c")
        }
        return at
    }

    /** A bare copy of [at] with every branch, packed by git with a bitmap. */
    private fun bare(at: File, name: String): File {
        val copy = File(root, name)
        git(root, "clone", "-q", "--bare", "--no-local", at.path, copy.path)
        git(copy, "config", "gc.auto", "0")
        for (branch in git(at, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines()) {
            git(copy, "fetch", "-q", at.path, "+refs/heads/$branch:refs/heads/$branch")
        }
        git(copy, "repack", "-adbq")
        return copy
    }

    private fun packFiles(at: File, ending: String): List<File> =
        (File(at, ".git/objects/pack").takeIf { it.isDirectory } ?: File(at, "objects/pack")).listFiles()!!.filter { it.name.startsWith("pack-") && it.name.endsWith(ending) }

    private suspend fun housekeeping(at: File): HousekeepingResult {
        val repository = Repository.open(at.path)
        try {
            return repository.housekeeping.run(expireReflogs = false)
        } finally {
            repository.close()
        }
    }

    private fun run(check: suspend () -> Unit) = runTest(timeout = 10.minutes) { check() }

    @Test
    fun the_reverse_index_is_the_one_git_writes() = run {
        val at = history()
        git(at, "repack", "-adq", "--no-write-bitmap-index")
        packFiles(at, ".rev").forEach { it.delete() }
        housekeeping(at)
        val pack = packFiles(at, ".pack").single()
        val ours = packFiles(at, ".rev").single()
        assertEquals(pack.name.removeSuffix(".pack"), ours.name.removeSuffix(".rev"))

        // git's own reverse index for the same pack, made by its index-pack from the pack alone.
        val elsewhere = File(root, "elsewhere").also { it.mkdirs() }
        val copy = File(elsewhere, pack.name).also { pack.copyTo(it) }
        git(elsewhere, "index-pack", "--rev-index", copy.path)
        val theirs = File(elsewhere, ours.name)
        assertContentEquals(theirs.readBytes(), ours.readBytes())

        git(at, "verify-pack", pack.path.removeSuffix(".pack") + ".idx")
        git(at, "fsck", "--strict", "--no-dangling")
        // git reads objects through it: by their place in the pack, which is what a reverse index answers.
        git(at, "cat-file", "--batch-all-objects", "--batch-check=%(objectname) %(objectsize:disk)", "--unordered")
    }

    @Test
    fun no_reverse_index_where_git_is_told_to_write_none() = run {
        val at = history(commits = 20)
        git(at, "config", "pack.writeReverseIndex", "false")
        git(at, "repack", "-adq", "--no-write-bitmap-index")
        packFiles(at, ".rev").forEach { it.delete() }
        housekeeping(at)
        assertEquals(1, packFiles(at, ".pack").size)
        assertTrue(packFiles(at, ".rev").isEmpty(), "${packFiles(at, ".rev")}")
    }

    @Test
    fun a_bitmap_built_from_the_old_bitmaps_is_the_one_built_from_scratch() = run {
        val source = history()
        val reusing = bare(source, "reusing.git")
        val scratch = File(root, "scratch.git").also { reusing.copyRecursively(it) }
        packFiles(scratch, ".bitmap").forEach { it.delete() }

        val fromGits = housekeeping(reusing)
        val fromNothing = housekeeping(scratch)
        assertTrue(fromGits.bitmapWritten && fromNothing.bitmapWritten, "$fromGits / $fromNothing")
        assertTrue(fromGits.bitmapsReused > 0, "git's bitmaps were used: $fromGits")
        assertEquals(0, fromNothing.bitmapsReused, "$fromNothing")
        val built = packFiles(scratch, ".bitmap").single()
        assertEquals(packFiles(reusing, ".bitmap").single().name, built.name)
        assertContentEquals(built.readBytes(), packFiles(reusing, ".bitmap").single().readBytes())

        // Again, from kgit's own bitmap of the same pack.
        val again = housekeeping(scratch)
        assertTrue(again.bitmapsReused > 0, "kgit's own bitmaps were used: $again")
        assertContentEquals(built.readBytes(), packFiles(scratch, ".bitmap").single().readBytes())

        for (reference in git(scratch, "for-each-ref", "--format=%(refname)").lines()) {
            val tested = git(scratch, "rev-list", "--test-bitmap", "$reference^{commit}")
            assertTrue(tested.endsWith("OK!"), "$reference: $tested")
        }
        assertEquals(git(scratch, "rev-list", "--count", "--objects", "--all"), git(scratch, "rev-list", "--use-bitmap-index", "--count", "--objects", "--all"))
    }

    @Test
    fun a_damaged_or_foreign_old_bitmap_is_not_used() = run {
        // Copies of one packed repository, so that each starts from the same pack.
        val base = bare(history(), "base.git")
        fun copy(name: String) = File(root, name).also { base.copyRecursively(it) }
        val reference = copy("reference.git")
        packFiles(reference, ".bitmap").forEach { it.delete() }
        housekeeping(reference)
        val expected = packFiles(reference, ".bitmap").single().readBytes()

        // A byte changed in the middle of git's bitmap: its checksum no longer holds.
        val damaged = copy("damaged.git")
        val file = packFiles(damaged, ".bitmap").single()
        val bytes = file.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x40).toByte()
        file.writeBytes(bytes)
        val fromDamaged = housekeeping(damaged)
        assertEquals(0, fromDamaged.bitmapsReused, "$fromDamaged")
        assertContentEquals(expected, packFiles(damaged, ".bitmap").single().readBytes())

        // Another repository's bitmap, under this pack's name.
        val foreign = copy("foreign.git")
        val other = bare(history("other", commits = 30), "other.git")
        packFiles(other, ".bitmap").single().copyTo(packFiles(foreign, ".bitmap").single(), overwrite = true)
        val fromForeign = housekeeping(foreign)
        assertEquals(0, fromForeign.bitmapsReused, "$fromForeign")
        assertContentEquals(expected, packFiles(foreign, ".bitmap").single().readBytes())
        assertFalse(git(foreign, "rev-list", "--count", "--objects", "--all").isEmpty())
    }
}
