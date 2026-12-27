package com.oddlyclever.kgit

import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.Repositories
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * A clone larger than the memory the JVM is given completes: objects are written as they arrive. Runs in a JVM of its
 * own with a small heap, `./gradlew :core:jvmLargeTest`, which sets KGIT_LARGE to the size in MiB; passed over in
 * the others.
 */
class LargeCloneTest {
    @Test
    fun a_clone_larger_than_memory() = runTest(timeout = 20.minutes) {
        val megabytes = System.getenv("KGIT_LARGE")?.toIntOrNull() ?: return@runTest
        val heap = Runtime.getRuntime().maxMemory()
        assertTrue(megabytes * 1024L * 1024 > heap * 2, "The repository is not larger than the heap of ${heap / 1024 / 1024} MiB")
        // The whole pack is one request, and CIO stops one at 15 seconds unless it is told not to.
        val client = HttpClient(CIO) { engine { requestTimeout = 0 } }
        GitServer().use { server ->
            Repositories.fill(File(server.root, "large.git"), megabytes)
            val directory = Files.createTempDirectory("kgit-large").toRealPath().toFile()
            try {
                var last: TransferProgress? = null
                val repository = Repository.clone("${server.url}/git/large.git", "${directory.path}/clone", GitNetwork(client), progress = { last = it })
                val pack = File(directory, "clone/.git/objects/pack").listFiles()!!.single { it.name.endsWith(".pack") }
                println("cloned ${pack.length() / 1024 / 1024} MiB with a heap of ${heap / 1024 / 1024} MiB: $last")
                assertTrue(pack.length() > heap * 2)
                assertEquals(megabytes, repository.files.list(repository.resolve("HEAD"), "data").size)
                assertEquals(1024 * 1024, repository.files.read(repository.resolve("HEAD"), "data/0.bin").bytes.size)
                repository.close()
            } finally {
                client.close()
                directory.deleteRecursively()
            }
        }
    }
}
