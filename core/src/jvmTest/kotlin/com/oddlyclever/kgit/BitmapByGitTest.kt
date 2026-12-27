package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Bits
import com.oddlyclever.kgit.internal.ByteSink
import com.oddlyclever.kgit.internal.PackBitmap
import com.oddlyclever.kgit.internal.Positions
import com.oddlyclever.kgit.internal.nameHash
import com.oddlyclever.kgit.internal.toSend
import com.oddlyclever.kgit.internal.walkReachable
import com.oddlyclever.kgit.internal.writePack
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/** Bitmap indexes git wrote, read by kgit, and those kgit writes, checked by git. */
class BitmapByGitTest {
    private val root = Files.createTempDirectory("kgit-bitmaps").toRealPath().toFile()
    private var clock = 1_700_200_000L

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

    /**
     * A history with branches that fork and merge, annotated and light tags, files that move and repeat, and
     * [commits] commits on the main line.
     */
    private fun history(name: String = "history", commits: Int = 60): File {
        val at = File(root, name)
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "gc.auto", "0")
        val random = Random(11)
        fun commit(message: String) {
            clock += 600
            git(at, "add", "-A")
            git(at, "commit", "-q", "--allow-empty", "-m", message)
        }
        repeat(commits) { c ->
            repeat(3) { at.write("src/part${random.nextInt(6)}/File${random.nextInt(20)}.kt", "fun f() = ${random.nextInt()}\n") }
            if (c % 7 == 3) at.write("docs/notes $c.md", "notes $c\n")
            if (c % 11 == 5) File(at, "src/part${random.nextInt(6)}").takeIf { it.exists() }?.renameTo(File(at, "src/moved$c"))
            commit("Commit $c")
            if (c % 10 == 4) {
                git(at, "checkout", "-q", "-b", "topic$c")
                repeat(2) { t ->
                    at.write("topic/$c/$t.txt", "topic $c $t\n")
                    commit("Topic $c.$t")
                }
                git(at, "checkout", "-q", "main")
                if (c % 20 == 4) git(at, "merge", "-q", "--no-ff", "-m", "Merge topic$c", "topic$c")
            }
            if (c % 15 == 0) git(at, "tag", "-a", "v$c", "-m", "Version $c")
            if (c % 15 == 1) git(at, "tag", "light$c")
        }
        return at
    }

    /** What git lists [starts] as reaching, and nothing they exclude with `^`. */
    private fun gitReaches(at: File, vararg starts: String): Set<ObjectId> =
        git(at, "rev-list", "--objects", "--no-object-names", *starts).lines().filter { it.isNotBlank() }.map { ObjectId.parse(it) }.toSet()

    /** No bitmaps: every object outside the pack, so the walk reads them all. */
    private val noBitmaps = object : Positions {
        override val count = 0
        override fun positionOf(id: ObjectId) = -1
        override fun addReachable(position: Int, into: Bits) = false
    }

    private suspend fun reached(repository: Repository, bitmap: PackBitmap?, starts: List<ObjectId>): Set<ObjectId> {
        val positions = bitmap?.let { b -> object : Positions {
            override val count = b.count
            override fun positionOf(id: ObjectId) = b.positionOf(id)
            override fun addReachable(position: Int, into: Bits) = b.addReachable(position, into)
        } } ?: noBitmaps
        val found = walkReachable(repository.objects, positions, starts, emptySet(), missingAllowed = false)
        return buildSet {
            found.bits.forEach { add(bitmap!!.idAt(it)) }
            addAll(found.outside.keys)
        }
    }

    private fun run(check: suspend () -> Unit) = runTest(timeout = 10.minutes) { check() }

    @Test
    fun reads_the_bitmaps_git_writes_and_reaches_what_git_reaches() = run {
        val at = history()
        git(at, "repack", "-adbq")
        // Some history after the bitmap, loose, which a walk has to reach outside the pack.
        repeat(4) { c ->
            at.write("after/$c.txt", "after $c\n")
            clock += 600
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "After $c")
        }
        val repository = Repository.open(at.path)
        val (_, bitmap) = assertNotNull(repository.objects.bitmap(), "git's bitmap is read")
        assertTrue(bitmap.commitsWithBitmaps > 0)

        // Every kind as git says, and every path's hash as git keeps it.
        for (line in git(at, "rev-list", "--objects", "--all").lines()) {
            val id = ObjectId.parse(line.substringBefore(' '))
            val position = bitmap.positionOf(id)
            if (position < 0) continue
            assertEquals(id, bitmap.idAt(position))
            assertEquals(git(at, "cat-file", "-t", "$id"), bitmap.kindAt(position).text)
        }

        val commits = git(at, "rev-list", "--all").lines().map { ObjectId.parse(it) }
        val references = git(at, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
        val starts = buildList {
            commits.forEach { add(listOf(it)) }
            references.forEach { add(listOf(it)) }
            add(references)
            add(commits.shuffled(Random(3)).take(5))
        }
        for (start in starts) {
            val expected = gitReaches(at, *start.map { "$it" }.toTypedArray())
            assertEquals(expected, reached(repository, bitmap, start), "from $start")
            assertEquals(expected, reached(repository, null, start), "from $start, without bitmaps")
        }
        repository.close()
    }

    @Test
    fun reads_a_bitmap_with_a_lookup_table_and_without_a_reverse_index() = run {
        val at = history(commits = 30)
        git(at, "-c", "pack.writeBitmapLookupTable=true", "-c", "pack.writeReverseIndex=false", "repack", "-adbq")
        val pack = File(at, ".git/objects/pack")
        assertTrue(pack.listFiles()!!.none { it.name.endsWith(".rev") })
        val bitmapFile = pack.listFiles()!!.single { it.name.endsWith(".bitmap") }
        assertEquals(0x15, bitmapFile.readBytes()[7].toInt(), "a lookup table and a name-hash cache")
        val repository = Repository.open(at.path)
        val (_, bitmap) = assertNotNull(repository.objects.bitmap())
        val all = git(at, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
        assertEquals(gitReaches(at, "--all"), reached(repository, bitmap, all))
        repository.close()
    }

    @Test
    fun keeps_the_hash_of_each_path_as_git_does() = run {
        val at = history(commits = 20)
        git(at, "repack", "-adbq")
        val repository = Repository.open(at.path)
        val (_, bitmap) = assertNotNull(repository.objects.bitmap())
        var named = 0
        for (line in git(at, "rev-list", "--objects", "--all").lines()) {
            val id = ObjectId.parse(line.substringBefore(' '))
            val path = line.substringAfter(' ', "")
            val position = bitmap.positionOf(id)
            if (path.isEmpty() || position < 0) continue
            assertEquals(nameHash(path), bitmap.nameHashAt(position), "$id at $path")
            named++
        }
        assertTrue(named > 100)
        repository.close()
    }

    @Test
    fun a_bitmap_that_is_damaged_stale_or_for_another_pack_is_not_used() = run {
        val at = history(commits = 15)
        git(at, "repack", "-adbq")
        val pack = File(at, ".git/objects/pack")
        val bitmapFile = pack.listFiles()!!.single { it.name.endsWith(".bitmap") }
        val good = bitmapFile.readBytes()
        bitmapFile.setWritable(true)

        suspend fun usable(): Boolean = Repository.open(at.path).let { r -> (r.objects.bitmap() != null).also { r.close() } }
        assertTrue(usable())

        // Any byte changed: the checksum at its end no longer matches.
        for (at in listOf(5, 7, 11, 20, 40, good.size / 2, good.size - 30, good.size - 1)) {
            bitmapFile.writeBytes(good.copyOf().also { it[at] = (it[at].toInt() xor 0x41).toByte() })
            assertTrue(!usable(), "byte $at changed")
        }
        // Cut short.
        bitmapFile.writeBytes(good.copyOf(good.size - 25))
        assertTrue(!usable())
        // A flag kgit does not know, with a checksum that matches.
        bitmapFile.writeBytes(resealed(good.copyOf().also { it[7] = (it[7].toInt() or 0x20).toByte() }))
        assertTrue(!usable())
        // Another pack's bitmap, under this pack's name.
        val other = history("other", commits = 15)
        git(other, "repack", "-adbq")
        bitmapFile.writeBytes(File(other, ".git/objects/pack").listFiles()!!.single { it.name.endsWith(".bitmap") }.readBytes())
        assertTrue(!usable())
        // A reverse index that is wrong is not trusted: the order is worked out from the index instead.
        bitmapFile.writeBytes(good)
        pack.listFiles()!!.single { it.name.endsWith(".rev") }.apply { setWritable(true); writeBytes(readBytes().also { it[14] = (it[14].toInt() xor 1).toByte() }) }
        val repository = Repository.open(at.path)
        val (_, bitmap) = assertNotNull(repository.objects.bitmap())
        val all = git(at, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
        assertEquals(gitReaches(at, "--all"), reached(repository, bitmap, all))
        repository.close()
    }

    @Test
    fun a_bitmap_found_wrong_while_counting_is_not_used_again() = run {
        val at = history(commits = 15)
        git(at, "repack", "-adbq")
        val repository = Repository.open(at.path)
        val (pack, bitmap) = assertNotNull(repository.objects.bitmap())
        // A commit's bitmap holds the commit itself; one found otherwise while counting is set aside for good.
        val commit = git(at, "rev-parse", "main").let { ObjectId.parse(it) }
        val position = bitmap.positionOf(commit)
        val into = Bits(bitmap.count)
        assertTrue(bitmap.addReachable(position, into))
        assertTrue(into[position])
        pack.bitmapDamaged()
        assertNull(repository.objects.bitmap())
        repository.close()
    }

    /** A bare copy of [at], as a server or a repository that only syncs keeps it. */
    private fun bare(at: File, name: String): File {
        val copy = File(root, name)
        git(root, "clone", "-q", "--bare", "--no-local", at.path, copy.path)
        git(copy, "config", "gc.auto", "0")
        // Every branch, not only the one checked out.
        for (branch in git(at, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines()) {
            git(copy, "fetch", "-q", at.path, "+refs/heads/$branch:refs/heads/$branch")
        }
        return copy
    }

    @Test
    fun housekeeping_where_git_wrote_a_bitmap_keeps_the_same_objects_and_writes_another() = run {
        val at = bare(history(), "bare.git")
        git(at, "repack", "-adbq")
        val objects = git(at, "rev-list", "--objects", "--all").lines().map { it.substringBefore(' ') }.sorted()
        val repository = Repository.open(at.path)
        val result = repository.housekeeping.run()
        repository.close()
        assertEquals(objects.size, result.objectsPacked, "$result")
        git(at, "fsck", "--strict", "--no-dangling")
        assertEquals(objects, git(at, "rev-list", "--objects", "--all").lines().map { it.substringBefore(' ') }.sorted())
        assertTrue(result.bitmapWritten, "a bare repository gets a bitmap again: $result")
    }

    @Test
    fun housekeeping_writes_a_bitmap_git_tests_and_uses() = run {
        val at = bare(history(commits = 140), "bare.git")
        // Loose, as a repository that only fetched and committed has its objects.
        git(at, "repack", "-adq", "--no-write-bitmap-index")
        val repository = Repository.open(at.path)
        val result = repository.housekeeping.run()
        repository.close()
        assertTrue(result.bitmapWritten, "$result")
        val pack = File(at, "objects/pack")
        val bitmapFile = pack.listFiles()!!.single { it.name.endsWith(".bitmap") }
        assertEquals(pack.listFiles()!!.single { it.name.endsWith(".pack") }.name.removeSuffix(".pack"), bitmapFile.name.removeSuffix(".bitmap"))

        // git checks each commit with a bitmap against a walk: those references name, and others. It tests commits, so a
        // tag is given as the commit it names.
        for (reference in git(at, "for-each-ref", "--format=%(refname)").lines()) {
            val tested = git(at, "rev-list", "--test-bitmap", "$reference^{commit}")
            assertTrue(tested.endsWith("OK!"), "$reference: $tested")
        }
        val written = Repository.open(at.path).let { r -> assertNotNull(r.objects.bitmap()).second.bitmapped().also { r.close() } }
        assertTrue(written.size > 40, "the most recent commits, and some older: ${written.size}")
        for (commit in written) assertTrue(git(at, "rev-list", "--test-bitmap", "$commit").endsWith("OK!"), "$commit")
        // git counts with it, and counts the same as without it.
        val with = git(at, "rev-list", "--use-bitmap-index", "--count", "--objects", "--all")
        val without = git(at, "rev-list", "--count", "--objects", "--all")
        assertEquals(without, with)
        // And kgit reads its own, and counts with it what git counts.
        val again = Repository.open(at.path)
        val (_, bitmap) = assertNotNull(again.objects.bitmap())
        val tips = git(at, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
        assertEquals(gitReaches(at, "--all"), reached(again, bitmap, tips))
        // The hash of each tree's and file's path as git keeps it. git names a tag by its reference, which kgit does not
        // keep: a tag is never stored as a delta, so it needs no name.
        for (line in git(at, "rev-list", "--objects", "--all").lines()) {
            val path = line.substringAfter(' ', "")
            if (path.isEmpty()) continue
            val position = bitmap.positionOf(ObjectId.parse(line.substringBefore(' ')))
            if (bitmap.kindAt(position) == ObjectKind.Tag) continue
            assertEquals(nameHash(path), bitmap.nameHashAt(position), line)
        }
        val next = again.housekeeping.run()
        again.close()
        assertTrue(next.bitmapWritten, "$next")
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun a_bitmap_is_written_only_where_git_would_write_one() = run {
        val work = history(commits = 20)
        // Not in a repository with a checkout, unless asked.
        var result = Repository.open(work.path).let { r -> r.housekeeping.run().also { r.close() } }
        assertFalse(result.bitmapWritten)
        git(work, "config", "repack.writeBitmaps", "true")
        result = Repository.open(work.path).let { r -> r.housekeeping.run().also { r.close() } }
        assertTrue(result.bitmapWritten)
        git(work, "rev-list", "--test-bitmap", "main").let { assertTrue(it.endsWith("OK!"), it) }

        // Not in a bare one told not to.
        val at = bare(work, "bare.git")
        git(at, "config", "repack.writeBitmaps", "false")
        result = Repository.open(at.path).let { r -> r.housekeeping.run().also { r.close() } }
        assertFalse(result.bitmapWritten)
        assertTrue(File(at, "objects/pack").listFiles()!!.none { it.name.endsWith(".bitmap") })

        // Not where a kept pack holds some of what is reachable.
        git(at, "config", "repack.writeBitmaps", "true")
        val kept = File(at, "objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }
        File(kept.path.removeSuffix(".pack") + ".keep").writeText("")
        File(root, "new.txt").writeText("new\n")
        val blob = git(at, "hash-object", "-w", File(root, "new.txt").path)
        val tree = git(at, "mktree", input = "100644 blob $blob\tnew.txt\n".toByteArray())
        val commit = git(at, "commit-tree", tree, "-p", "main", "-m", "New")
        git(at, "update-ref", "refs/heads/main", commit)
        result = Repository.open(at.path).let { r -> r.housekeeping.run().also { r.close() } }
        assertFalse(result.bitmapWritten, "$result")
        git(at, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun a_push_counted_with_a_bitmap_sends_exactly_what_the_server_lacks() = run {
        val at = bare(history(commits = 80), "bare.git")
        git(at, "repack", "-adbq")
        val commits = git(at, "rev-list", "main").lines()
        val server = File(root, "server.git")
        git(root, "init", "-q", "--bare", server.path)
        git(at, "push", "-q", server.path, "${commits[30]}:refs/heads/main")

        val repository = Repository.open(at.path)
        val tips = listOf(ObjectId.parse(commits[0]))
        val known = listOf(ObjectId.parse(commits[30]))
        val sent = toSend(repository.objects, tips, known, emptySet())
        assertEquals(gitReaches(at, commits[0], "^${commits[30]}"), sent.map { it.id }.toSet())
        // Without the bitmap, what is sent is the same or more.
        val (pack, _) = assertNotNull(repository.objects.bitmap())
        pack.bitmapDamaged()
        val walked = toSend(repository.objects, tips, known, emptySet()).map { it.id }.toSet()
        assertTrue(walked.containsAll(sent.map { it.id }))
        repository.close()

        // The server takes it as git's own push would be taken, thin or not.
        for (thin in listOf(false, true)) {
            val fresh = Repository.open(at.path)
            val items = toSend(fresh.objects, tips, known, emptySet(), thin = thin)
            val bytes = ByteArrayOutputStream()
            writePack(fresh.objects, items, ByteSink { data, from, to -> bytes.write(data, from, to - from) }, null)
            fresh.close()
            val copy = File(root, "server-$thin.git")
            File(server.path).copyRecursively(copy)
            git(copy, "index-pack", "--stdin", "--fix-thin", "--strict", input = bytes.toByteArray())
            git(copy, "update-ref", "refs/heads/main", commits[0])
            git(copy, "fsck", "--strict", "--no-dangling")
        }
    }

    /** [bytes] with the checksum at their end made right again. */
    private fun resealed(bytes: ByteArray): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest(bytes.copyOf(bytes.size - 20))
        return bytes.copyOf(bytes.size - 20) + digest
    }
}
