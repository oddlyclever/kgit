package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.changes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Differences between two commits git made, on every target and in memory, against what `git diff` said of them. */
class DifferencesTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    @Test
    fun the_files_and_the_patch_are_what_git_said() = runTest {
        changes.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            val first = ObjectId.parse(changes.answer("first"))
            val second = ObjectId.parse(changes.answer("second"))
            val differences = repository.differences.between(first, second)
            val names = differences.joinToString("\n") {
                when (it.kind) {
                    DifferenceKind.Renamed -> "R${it.similarity.toString().padStart(3, '0')}\t${it.oldPath}\t${it.newPath}"
            DifferenceKind.Copied -> "C${it.similarity.toString().padStart(3, '0')}\t${it.oldPath}\t${it.newPath}"
                    DifferenceKind.Added -> "A\t${it.newPath}"
                    DifferenceKind.Removed -> "D\t${it.oldPath}"
                    DifferenceKind.Modified -> "M\t${it.newPath}"
                    DifferenceKind.TypeChanged -> "T\t${it.newPath}"
                }
            }
            assertEquals(changes.answer("names"), names)
            assertEquals(changes.answer("patch"), repository.differences.patch(differences))
            assertEquals(changes.answer("plain"), repository.differences.patch(repository.differences.between(first, second, renames = false)))
            val binary = differences.single { it.newPath == "data.bin" }
            assertTrue(repository.differences.lines(binary).binary)
            val long = repository.differences.lines(differences.single { it.newPath == "long.txt" })
            assertTrue(long.hunks.isNotEmpty() && long.hunks.all { it.lines.isNotEmpty() })
            assertTrue(repository.differences.lines(differences.single { it.newPath == "long.txt" }, largest = 10).tooLarge)
            repository.close()
        }
    }
}
