package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Bits
import com.oddlyclever.kgit.internal.Positions
import com.oddlyclever.kgit.internal.positions
import com.oddlyclever.kgit.internal.toSend
import com.oddlyclever.kgit.internal.walkReachable
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTime
import kotlinx.coroutines.test.runTest

/**
 * How long housekeeping and counting a push take in a large repository, with a bitmap and without. Measures only when
 * KGIT_MEASURE names a bare repository to copy, `KGIT_MEASURE=/path/to/repository.git ./gradlew :core:jvmTest
 * --tests '*BitmapMeasureTest*'`; passed over otherwise.
 */
class BitmapMeasureTest {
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

    @Test
    fun measure() = runTest(timeout = 120.minutes) {
        val source = System.getenv("KGIT_MEASURE")?.let(::File) ?: return@runTest
        val root = Files.createTempDirectory("kgit-measure").toRealPath().toFile()
        try {
            val plain = File(root, "plain.git")
            source.copyRecursively(plain)
            git(plain, "repack", "-adq", "--no-write-bitmap-index")
            plain.walk().filter { it.name.endsWith(".bitmap") }.forEach { it.delete() }
            val bitmapped = File(root, "bitmapped.git")
            source.copyRecursively(bitmapped)
            git(bitmapped, "repack", "-adbq")

            // git's bitmap, read by kgit, reaches what git lists, from every reference at once and from each tag.
            val checking = Repository.open(bitmapped.path)
            val references = git(bitmapped, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
            suspend fun reached(starts: List<ObjectId>, positions: Positions, idAt: (Int) -> ObjectId): Set<ObjectId> {
                val found = walkReachable(checking.objects, positions, starts, emptySet(), missingAllowed = false)
                return buildSet { found.bits.forEach { add(idAt(it)) }; addAll(found.outside.keys) }
            }
            val none = object : Positions {
                override val count = 0
                override fun positionOf(id: ObjectId) = -1
                override fun addReachable(position: Int, into: Bits) = false
            }
            val (_, gits) = assertNotNull(checking.objects.bitmap())
            val all = git(bitmapped, "rev-list", "--objects", "--no-object-names", "--all").lines().map { ObjectId.parse(it) }.toSet()
            var withBitmap: Set<ObjectId>
            val bitmapTime = measureTime { withBitmap = reached(references, gits.positions(), gits::idAt) }
            var walked: Set<ObjectId>
            val walkTime = measureTime { walked = reached(references, none) { error("none") } }
            assertEquals(all, withBitmap)
            assertEquals(all, walked)
            for (tip in references.take(20)) {
                val expected = git(bitmapped, "rev-list", "--objects", "--no-object-names", "$tip").lines().map { ObjectId.parse(it) }.toSet()
                assertEquals(expected, reached(listOf(tip), gits.positions(), gits::idAt), "$tip")
            }
            checking.close()
            println("MEASURE every reference: ${all.size} objects reached in $bitmapTime with git's bitmap, $walkTime walking")


            for (at in listOf(plain, bitmapped)) {
                val repository = Repository.open(at.path)
                val tips = git(at, "for-each-ref", "--format=%(objectname)").lines().map { ObjectId.parse(it) }
                val commits = git(at, "rev-list", "--all").lines().map { ObjectId.parse(it) }
                // A push of the last 50 commits, to a server that has the rest.
                val known = listOf(commits[50])
                val head = listOf(commits[0])
                var sent = 0
                val pushing = measureTime { sent = toSend(repository.objects, head, known, emptySet()).size }
                val again = measureTime { toSend(repository.objects, head, known, emptySet()) }
                repository.close()
                val housekeeping = Repository.open(at.path)
                var result: HousekeepingResult? = null
                val time = measureTime { result = housekeeping.housekeeping.run(expireReflogs = false) }
                housekeeping.close()
                println("MEASURE ${at.name}: ${tips.size} references, push of 50 commits counted $sent objects in $pushing (again $again); housekeeping $time: $result")
            }

            // kgit's bitmap, written by the first housekeeping above, which git tests and counts with.
            val ours = Repository.open(plain.path)
            val (_, written) = assertNotNull(ours.objects.bitmap())
            val withBitmaps = written.bitmapped()
            ours.close()
            for (commit in withBitmaps.shuffled(kotlin.random.Random(1)).take(40)) {
                assertTrue(git(plain, "rev-list", "--test-bitmap", "$commit").endsWith("OK!"), "$commit")
            }
            assertEquals(git(plain, "rev-list", "--count", "--objects", "--all"), git(plain, "rev-list", "--use-bitmap-index", "--count", "--objects", "--all"))
            println("MEASURE kgit's bitmap: ${withBitmaps.size} commits with bitmaps, ${plain.walk().first { it.name.endsWith(".bitmap") }.length()} bytes")

            // Housekeeping of the same pack twice: building its bitmap from scratch, and from the bitmap it already has.
            val bitmapFile = plain.walk().first { it.name.endsWith(".bitmap") }
            val kept = bitmapFile.readBytes()
            bitmapFile.delete()
            var scratch: HousekeepingResult? = null
            val scratchTime = measureTime { Repository.open(plain.path).let { r -> scratch = r.housekeeping.run(expireReflogs = false); r.close() } }
            assertTrue(bitmapFile.readBytes().contentEquals(kept), "the same pack's bitmap, built again")
            var reusing: HousekeepingResult? = null
            val reusingTime = measureTime { Repository.open(plain.path).let { r -> reusing = r.housekeeping.run(expireReflogs = false); r.close() } }
            assertTrue(bitmapFile.readBytes().contentEquals(kept), "the same pack's bitmap, built from the old one")
            println("MEASURE housekeeping of one pack: $scratchTime building its bitmap from scratch, $reusingTime from the old one: $scratch / $reusing")
        } finally {
            root.deleteRecursively()
        }
    }
}
