package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.Repository
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * A file larger than the memory the JVM is given is staged, checked out, uploaded and downloaded a part at a time. Runs in a JVM of its own
 * with a small heap, `./gradlew :lfs:jvmLargeTest`, which sets KGIT_LARGE to the size in MiB; passed over in the others.
 */
class LargeFileTest {
    @Test
    fun a_file_larger_than_memory() = runTest(timeout = 10.minutes) {
        val megabytes = System.getenv("KGIT_LARGE")?.toIntOrNull() ?: return@runTest
        assertTrue(megabytes * 1024L * 1024 > Runtime.getRuntime().maxMemory() * 2)
        val directory = Files.createTempDirectory("kgit-lfs-large").toRealPath().toFile()
        try {
            for (made in listOf("objects", "refs/heads")) File(directory, ".git/$made").mkdirs()
            File(directory, ".git/HEAD").writeText("ref: refs/heads/main\n")
            File(directory, ".git/config").writeText("[core]\n\trepositoryformatversion = 0\n\tbare = false\n")
            File(directory, ".gitattributes").writeText("*.bin filter=lfs -text\n")
            val large = File(directory, "large.bin")
            val part = Random(1).nextBytes(1024 * 1024)
            large.outputStream().use { out -> repeat(megabytes) { part[0] = it.toByte(); out.write(part) } }
            val hash = hash(large)

            val server = LocalServer(File(directory, "server"))
            val progress = ArrayList<LfsProgress>()
            val lfs = Lfs(onProgress = { if (it.files > 0) progress += it })
            File(directory, ".git/config").appendText("[remote \"origin\"]\n\turl = ${server.url("art.git")}\n")
            File(directory, "server/art.git").mkdirs()
            check(ProcessBuilder("git", "init", "-q", "--bare", "-b", "main", "$directory/server/art.git").start().waitFor() == 0)
            val repository = Repository.open(directory.path, network = server.network(), filters = listOf(lfs))
            repository.index.stage(listOf(".gitattributes", "large.bin"))
            val kept = File(directory, ".git/lfs/objects/${hash.take(2)}/${hash.substring(2, 4)}/$hash")
            assertEquals(large.length(), kept.length())
            large.setLastModified(1_600_000_000_000)
            assertEquals("A. .gitattributes\nA. large.bin", repository.index.status().toString().lines().filter { it.startsWith("A") }.joinToString("\n"))
            large.delete()
            repository.checkout.restore("large.bin")
            assertEquals(hash, hash(large))

            repository.commits.create("Large", me, me)
            repository.push()
            assertEquals(hash, hash(server.file(hash)))
            large.delete()
            kept.delete()
            repository.checkout.restore("large.bin")
            assertEquals(hash, hash(large))
            assertEquals(listOf(LfsDirection.Upload, LfsDirection.Download), progress.map { it.direction })
            repository.close()
            server.close()
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        file.inputStream().use { input -> while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
