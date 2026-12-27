package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.Repository
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * A clone larger than the memory the JVM is given is received as it arrives. Runs in a JVM of its own with a small heap,
 * `./gradlew :ssh:jvmLargeTest`, which sets KGIT_LARGE to the size in MiB; passed over in the others.
 */
class LargeCloneTest {
    @Test
    fun a_clone_larger_than_memory() = runTest(timeout = 10.minutes) {
        val megabytes = System.getenv("KGIT_LARGE")?.toIntOrNull() ?: return@runTest
        val heap = Runtime.getRuntime().maxMemory()
        val directory = Files.createTempDirectory("kgit-large").toRealPath().toFile()
        try {
            val server = testServer()!!
            val work = File(directory, "work").apply { mkdirs() }
            git(work, "init", "-q")
            repeat(megabytes) { File(work, "$it.bin").writeBytes(Random(it).nextBytes(1024 * 1024)) }
            git(work, "-c", "core.compression=0", "add", ".")
            git(work, "-c", "user.name=A", "-c", "user.email=a@example.com", "commit", "-q", "-m", "Large")
            val watched = Watched()
            val ssh = InstalledSsh(null, listOf("-F", server.settings), watched)
            val clone = Repository.clone("known:$work", "$directory/clone", network(ssh))
            val pack = File(directory, "clone/.git/objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }
            assertTrue(pack.length() > heap * 2, "${pack.length()} bytes were cloned with a heap of $heap")
            assertEquals(megabytes, clone.files.list(clone.resolve("HEAD")).size)
            clone.close()
            watched.assertNoneLeft()
        } finally {
            directory.deleteRecursively()
        }
    }
}

/** git's own, away from the person's configuration. */
internal fun git(at: File, vararg arguments: String): String {
    val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
        environment().keys.removeIf { it.startsWith("GIT_") }
        environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        environment()["GIT_CONFIG_GLOBAL"] = File(at, "none").path
    }.start()
    process.outputStream.close()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}:\n$output" }
    return output.trimEnd()
}
