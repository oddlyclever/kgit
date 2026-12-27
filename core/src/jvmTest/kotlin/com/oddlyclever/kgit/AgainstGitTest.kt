package com.oddlyclever.kgit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.time.measureTime
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Reads a real repository of any size and compares every answer with the installed git's. Runs only when the environment
 * names one, since what is on a machine is no fixture:
 *
 * ```
 * KGIT_REPOSITORY=/path/to/any/repository ./gradlew :core:jvmTest --tests '*AgainstGitTest*' -i
 * ```
 */
class AgainstGitTest {
    private val path = System.getenv("KGIT_REPOSITORY")?.takeIf(String::isNotBlank)

    private fun git(vararg arguments: String): List<String> {
        val process = ProcessBuilder("git", "--no-replace-objects", "-c", "log.showSignature=false", *arguments).directory(File(path!!))
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        return process.inputStream.bufferedReader().readLines().also { process.waitFor() }
    }

    private fun against(check: suspend (Repository) -> Unit) {
        if (path == null) return
        runBlocking {
            val repository = Repository.open(path)
            check(repository)
            repository.close()
        }
    }

    @Test
    fun every_object() = against { repository ->
        val listed = git("cat-file", "--batch-all-objects", "--batch-check", "--unordered")
        var bytes = 0L
        val took = measureTime {
            for (line in listed) {
                val (id, kind, size) = line.split(' ')
                val read = repository.objects.read(ObjectId.parse(id))
                assertEquals(kind, when (read) { is Blob -> "blob"; is Tree -> "tree"; is Commit -> "commit"; is Tag -> "tag" }, id)
                if (read is Blob) assertEquals(size.toInt(), read.bytes.size, id)
                bytes += size.toLong()
            }
        }
        println("read ${listed.size} objects, $bytes bytes, in $took")
    }

    @Test
    fun every_reference() = against { repository ->
        val expected = git("for-each-ref", "--format=%(refname) %(objectname)")
        assertEquals(expected, repository.references.all().map { "${it.name} ${it.id}" })
    }

    @Test
    fun the_whole_history() = against { repository ->
        val head = repository.resolve("HEAD")
        val expected = git("log", "--format=%H %ae %at %ct %s")
        val took = measureTime {
            assertEquals(expected, repository.history.from(head).map {
                "${it.id} ${it.author.email} ${it.author.at.epochSeconds} ${it.committer.at.epochSeconds} ${it.subject}"
            }.toList())
        }
        println("walked ${expected.size} commits in $took")
        val all = repository.references.all().filter { repository.objects.peel(it.id) is Commit }
        val starts = (all.map { it.id } + head).distinct()
        assertEquals(git("log", "--format=%H", *starts.map { "$it" }.toTypedArray()), repository.history.from(starts).map { "${it.id}" }.toList())
        val since = git("log", "--format=%ct", "--skip=${expected.size / 3}", "-1").firstOrNull()?.toLong() ?: 0
        val until = git("log", "--format=%ct", "--skip=${expected.size / 9}", "-1").firstOrNull()?.toLong() ?: 0
        assertEquals(
            git("log", "--format=%H", "--since=$since", "--until=$until"),
            repository.history.from(head, since = Instant.fromEpochSeconds(since), until = Instant.fromEpochSeconds(until)).map { "${it.id}" }.toList(),
        )
    }

    @Test
    fun the_history_of_paths() = against { repository ->
        val head = repository.resolve("HEAD")
        val paths = git("ls-tree", "-r", "-t", "--name-only", "-z", "HEAD").joinToString("\n").split('\u0000').filter(String::isNotEmpty).shuffled(kotlin.random.Random(1)).take(25)
        for (path in paths) {
            val took = measureTime {
                assertEquals(git("log", "--format=%H", "--", ":(literal)$path"), repository.history.from(head, path = path).map { "${it.id}" }.toList(), path)
            }
            println("$took for $path")
        }
    }

    @Test
    fun a_beginning_costs_little() = against { repository ->
        val head = repository.resolve("HEAD")
        println("the first 20 commits in " + measureTime { repository.history.from(head).take(20).count() })
    }
}
