package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTime
import kotlinx.coroutines.test.runTest

/**
 * How long housekeeping takes in a large packed repository, and how large a pack it leaves, against `git gc` on a copy of
 * the same repository. Measures only when KGIT_MEASURE names a bare repository to copy,
 * `KGIT_MEASURE=/path/to/repository.git ./gradlew :core:jvmTest --tests '*ReuseMeasureTest*'`; passed over
 * otherwise.
 */
class ReuseMeasureTest {
    private fun git(at: File, vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trim()
    }

    private fun packBytes(at: File) = File(at, "objects/pack").listFiles()!!.filter { it.name.endsWith(".pack") }.sumOf { it.length() }

    @Test
    fun measure() = runTest(timeout = 120.minutes) {
        val source = System.getenv("KGIT_MEASURE")?.let(::File) ?: return@runTest
        val root = Files.createTempDirectory("kgit-reuse-measure").toRealPath().toFile()
        try {
            val packed = File(root, "packed.git")
            source.copyRecursively(packed)
            git(packed, "repack", "-adq", "--no-write-bitmap-index")
            packed.walk().filter { it.name.endsWith(".bitmap") }.forEach { it.delete() }
            git(packed, "config", "repack.writeBitmaps", "false")
            println("MEASURE packed by git: ${packBytes(packed)} bytes")

            val gits = File(root, "git.git")
            packed.copyRecursively(gits)
            val gitTime = measureTime { git(gits, "gc", "-q") }
            println("MEASURE git gc: $gitTime, ${packBytes(gits)} bytes")

            for ((name, options) in measured) {
                val at = File(root, "$name.git")
                packed.copyRecursively(at)
                val repository = Repository.open(at.path)
                var result: HousekeepingResult? = null
                val time = measureTime { result = options(repository) }
                repository.close()
                git(at, "fsck", "--strict", "--no-progress")
                println("MEASURE kgit $name: $time, ${packBytes(at)} bytes: $result")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private val measured: List<Pair<String, suspend (Repository) -> HousekeepingResult>> = listOf(
        "reusing" to { repository ->
            val started = kotlin.time.TimeSource.Monotonic.markNow()
            var phase: HousekeepingPhase? = null
            repository.housekeeping.run(expireReflogs = false) { progress ->
                if (progress.phase != phase) {
                    println("MEASURE   ${progress.phase} from ${started.elapsedNow()}")
                    phase = progress.phase
                }
            }
        },
        "afresh" to { it.housekeeping.run(expireReflogs = false, reuseDeltas = false) },
    )
}
