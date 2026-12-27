package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.ByteSink
import com.oddlyclever.kgit.internal.toSend
import com.oddlyclever.kgit.internal.writePack
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Reusing what a pack already stores, against packs git wrote: deltas carried across as git stored them, chains past
 * `pack.depth` broken, a delta whose base is left out found afresh, nothing copied that its checksum does not vouch for,
 * reuse turned off and aggressive housekeeping, and a push that reuses. git checks every pack kgit leaves.
 */
class ReuseByGitTest {
    private val root = Files.createTempDirectory("kgit-reuse").toRealPath().toFile()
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
            environment()["GIT_AUTHOR_DATE"] = "$clock -0500"
            environment()["GIT_COMMITTER_DATE"] = "$clock -0500"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trim()
    }

    private fun run(check: suspend () -> Unit) = runTest(timeout = 10.minutes) { check() }

    /** A file of [lines] numbered lines, the [version]-th of them changed, so each version is a small edit of the last. */
    private fun text(name: String, version: Int, lines: Int = 200) = buildString {
        for (line in 0 until lines) append("$name line $line: ${if (line % 37 == version % 37) "changed in $version" else "the same text as before"}\n")
        repeat(version % 5) { append("$name appended in $version\n") }
    }

    /**
     * A file each version of which rewrites one more line of the last, so each lies nearest the one before it, which git
     * stores as long chains of deltas.
     */
    private fun growing(name: String, version: Int) = buildString {
        for (line in 0 until 200) {
            val rewritten = (0..version).lastOrNull { it * 7 % 200 == line }
            append(if (rewritten == null) "$name line $line\n" else "$name line $line rewritten in version $rewritten, ${rewritten * rewritten * 31}\n")
        }
    }

    /** A repository of [versions] commits, each editing [files] text files, packed by `git gc`. */
    private fun history(name: String, versions: Int = 40, files: Int = 3, grow: Boolean = false): File {
        val at = File(root, name).also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "gc.auto", "0")
        // kgit does not keep git's commit-graph, which git's own gc rewrites.
        git(at, "config", "gc.writeCommitGraph", "false")
        for (v in 0 until versions) {
            clock += 60
            for (f in 0 until files) File(at, "file$f.txt").writeText(if (grow) growing("file$f", v) else text("file$f", v))
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "Version $v")
        }
        git(at, "gc", "-q")
        return at
    }

    private fun pack(at: File): File = File(at, ".git/objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }

    private class Entry(val type: String, val sizeInPack: Long, val offset: Long, val depth: Int, val base: String?)

    /** What `git verify-pack -v` says of each object of the pack at [at]: its type, place, chain length and base. */
    private fun entries(at: File): Map<String, Entry> {
        val idx = pack(at).path.removeSuffix(".pack") + ".idx"
        return git(at, "verify-pack", "-v", idx).lines().mapNotNull { line ->
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 5 || parts[0].length != 40) return@mapNotNull null
            parts[0] to Entry(parts[1], parts[3].toLong(), parts[4].toLong(), parts.getOrNull(5)?.toInt() ?: 0, parts.getOrNull(6))
        }.toMap()
    }

    private fun deltas(at: File) = entries(at).filterValues { it.base != null }.mapValues { it.value.base!! }

    private suspend fun housekeep(at: File, reuseDeltas: Boolean = true, aggressive: Boolean = false, prune: Duration? = null): HousekeepingResult {
        val repository = Repository.open(at.path)
        try {
            return repository.housekeeping.run(pruneOlderThan = prune, expireReflogs = false, reuseDeltas = reuseDeltas, aggressive = aggressive)
        } finally {
            repository.close()
        }
    }

    private fun checked(at: File) {
        git(at, "fsck", "--strict", "--no-dangling", "--no-progress")
        git(at, "verify-pack", pack(at).path.removeSuffix(".pack") + ".idx")
    }

    @Test
    fun stored_deltas_are_carried_across_as_git_stored_them() = run {
        val at = history("carried")
        val before = deltas(at)
        assertTrue(before.size > 50, "git stored ${before.size} deltas")
        val result = housekeep(at)
        checked(at)
        val after = deltas(at)
        val kept = before.count { (id, base) -> after[id] == base }
        assertEquals(before.size, kept, "deltas kept as git stored them, of ${before.size}")
        assertEquals(before.size, result.deltas)
    }

    @Test
    fun chains_past_the_depth_are_broken() = run {
        val at = history("deep", versions = 90, files = 1, grow = true)
        git(at, "repack", "-adfq", "--depth=200", "--window=250")
        val longest = entries(at).values.maxOf { it.depth }
        assertTrue(longest > 20, "git made chains of only $longest")
        git(at, "config", "pack.depth", "10")
        housekeep(at)
        checked(at)
        val chains = entries(at).values
        assertTrue(chains.maxOf { it.depth } <= 10, "a chain of ${chains.maxOf { it.depth }}")
        // Broken at every eleventh link, as git breaks them, so most links are still git's.
        val blobs = chains.filter { it.type == "blob" }
        assertTrue(blobs.count { it.base != null } > blobs.size / 2, "${blobs.count { it.base != null }} of ${blobs.size} blobs are deltas")
    }

    @Test
    fun a_delta_whose_base_is_left_out_is_found_afresh() = run {
        val at = File(root, "left-out").also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "gc.auto", "0")
        git(at, "config", "gc.writeCommitGraph", "false")
        File(at, "file.txt").writeText(text("file", 1))
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "Older")
        clock += 60
        File(at, "file.txt").writeText(text("file", 1) + text("more", 2))
        git(at, "commit", "-q", "-am", "Newer")
        val older = git(at, "rev-parse", "HEAD~1:file.txt")
        val newer = git(at, "rev-parse", "HEAD:file.txt")
        git(at, "gc", "-q")
        assertEquals(newer, deltas(at)[older], "git stores the older as a delta of the newer")
        git(at, "reset", "-q", "--hard", "HEAD~1")
        File(at, ".git/ORIG_HEAD").delete()
        git(at, "reflog", "expire", "--expire=now", "--all")
        housekeep(at, prune = Duration.ZERO)
        checked(at)
        assertTrue(newer !in entries(at), "the newer is gone")
        assertEquals(text("file", 1), git(at, "cat-file", "-p", older) + "\n")
    }

    @Test
    fun a_stored_copy_its_checksum_does_not_vouch_for_is_not_copied() = run {
        val at = history("checksum", versions = 12)
        val stored = deltas(at)
        val victim = stored.keys.first()
        // The checksum the index keeps of its bytes is made wrong; the bytes themselves are sound.
        val idx = File(pack(at).path.removeSuffix(".pack") + ".idx")
        val ids = entries(at).keys.sorted()
        val at4 = 8L + 1024 + ids.size * 20L + ids.indexOf(victim) * 4L
        idx.setWritable(true)
        RandomAccessFile(idx, "rw").use { file ->
            file.seek(at4)
            val crc = file.readInt()
            file.seek(at4)
            file.writeInt(crc.inv())
        }
        housekeep(at)
        checked(at)
        assertTrue(victim in entries(at))
    }

    @Test
    fun damaged_stored_bytes_are_never_copied() = run {
        val at = history("damaged", versions = 12)
        val victim = deltas(at).keys.first()
        val entry = entries(at).getValue(victim)
        val packFile = pack(at)
        packFile.setWritable(true)
        RandomAccessFile(packFile, "rw").use { file ->
            val place = entry.offset + entry.sizeInPack / 2
            file.seek(place)
            val byte = file.read()
            file.seek(place)
            file.write(byte xor 0x55)
        }
        val listed = File(at, ".git/objects/pack").list()!!.sorted()
        val failure = assertFailsWith<GitException> { housekeep(at) }
        assertEquals(GitFailure.Damaged, failure.failure)
        assertEquals(listed, File(at, ".git/objects/pack").list()!!.sorted(), "nothing written or removed")
    }

    @Test
    fun reuse_turned_off_and_aggressive_housekeeping_find_every_delta_afresh() = run {
        val at = history("fresh")
        val result = housekeep(at, reuseDeltas = false)
        checked(at)
        assertTrue(result.deltas > 0)
        git(at, "config", "gc.aggressiveDepth", "3")
        git(at, "config", "gc.aggressiveWindow", "20")
        val aggressive = housekeep(at, aggressive = true)
        checked(at)
        assertTrue(aggressive.deltas > 0)
        assertTrue(entries(at).values.maxOf { it.depth } <= 3)
    }

    @Test
    fun a_push_carries_the_stored_deltas() = run {
        val at = history("push")
        val before = deltas(at)
        val repository = Repository.open(at.path)
        val bytes = ByteArrayOutputStream()
        try {
            val head = repository.resolve("HEAD")
            val items = toSend(repository.objects, listOf(head), emptyList(), emptySet())
            writePack(repository.objects, items, ByteSink { data, from, to -> bytes.write(data, from, to - from) }, null)
        } finally {
            repository.close()
        }
        val server = File(root, "server.git").also { it.mkdirs() }
        git(server, "init", "-q", "--bare")
        val received = File(server, "objects/pack/pack-received.pack").also { it.writeBytes(bytes.toByteArray()) }
        git(server, "index-pack", "--strict", received.path)
        val sent = git(server, "verify-pack", "-v", received.path.removeSuffix(".pack") + ".idx").lines().mapNotNull { line ->
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 7 && parts[0].length == 40) parts[0] to parts[6] else null
        }.toMap()
        assertEquals(before.size, before.count { (id, base) -> sent[id] == base }, "deltas sent as git stored them")
    }
}
