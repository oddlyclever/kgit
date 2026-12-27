package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/** Copies, the patience algorithm and a textconv driver on every target and in memory. */
class CopiesTest {
    private val start = 2_000_000_000L

    private fun person(hours: Int) = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(start + hours * 3600L))

    @Test
    fun copies_patience_and_drivers() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val writable = storage as WritableGitStorage
            suspend fun write(path: String, text: String) = writable.replace("$top/$path", text.encodeToByteArray())
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            repository.checkout.switchTo("main")
            val body = (1..40).joinToString("") { "line $it\n" }
            write("source.txt", body)
            repository.index.stage("source.txt")
            val first = repository.commits.create("Source", person(1), person(1))
            write("copy.txt", body + "and one more\n")
            write("same.txt", body)
            repository.index.stage("copy.txt")
            repository.index.stage("same.txt")
            val second = repository.commits.create("Copies", person(2), person(2))

            // Only `-C -C` looks among files that did not change.
            val renamesOnly = repository.differences.between(first.id, second.id)
            assertTrue(renamesOnly.none { it.kind == DifferenceKind.Copied }, "$renamesOnly")
            val all = repository.differences.between(first.id, second.id, copies = CopyDetection.All)
            assertEquals(setOf("C95 source.txt -> copy.txt", "C100 source.txt -> same.txt"), all.map { it.toString() }.toSet())
            assertTrue(repository.differences.patch(all).contains("copy from source.txt\ncopy to same.txt\n"))

            // Patience keeps a moved block of distinct lines whole.
            write("source.txt", (21..40).joinToString("") { "line $it\n" } + (1..20).joinToString("") { "line $it\n" })
            val moved = repository.differences.unstaged().single()
            val patience = repository.differences.lines(moved, algorithm = DiffAlgorithm.Patience).hunks
            assertTrue(patience.isNotEmpty())

            // A textconv driver git would run is the application's function.
            write(".gitattributes", "*.up diff=upper\n")
            write("note.up", "hello\n")
            repository.index.stage(".gitattributes")
            repository.index.stage("note.up")
            repository.commits.create("Note", person(3), person(3))
            write("note.up", "hello there\n")
            val note = repository.differences.unstaged().single { it.newPath == "note.up" }
            val upper = DiffDrivers(textconv = mapOf("upper" to TextConverter { _, bytes -> bytes.decodeToString().uppercase().encodeToByteArray() }))
            assertEquals(listOf("-HELLO", "+HELLO THERE"), repository.differences.lines(note, drivers = upper).hunks.single().lines.map { it.toString() })
            repository.close()
        }
    }
}
