package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.readWhole
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Checking out a repository git made, which has nothing checked out yet, on every target and in memory: each file is
 * written as the commit has it, and the status afterwards is clean.
 */
class CheckoutTest {
    private fun at(root: String) = if (root.isEmpty()) "/" else root

    /** Each file of [commit] is in the working tree as it is stored, or as a file holding a link's target. */
    private suspend fun matches(repository: Repository, storage: GitStorage, root: String, commit: ObjectId) {
        val top = at(root).trimEnd('/')
        suspend fun walk(path: String) {
            for (entry in repository.files.list(commit, path)) {
                val full = if (path.isEmpty()) entry.name else "$path/${entry.name}"
                when (entry.mode) {
                    FileMode.Directory -> walk(full)
                    FileMode.SymbolicLink -> {
                        val target = repository.files.read(commit, full).text()
                        val link = storage.linkTarget("$top/$full")
                        assertEquals(target, link ?: storage.readWhole("$top/$full", GitLimits())!!.decodeToString(), full)
                    }
                    FileMode.Submodule -> {}
                    else -> assertContentEquals(repository.files.read(commit, full).bytes, storage.readWhole("$top/$full", GitLimits()), full)
                }
            }
        }
        walk("")
    }

    @Test
    fun checking_out_writes_each_file_and_leaves_status_clean() = runTest {
        everyday.everywhere { storage, root ->
            val repository = Repository.open(at(root), storage)
            val main = repository.resolve("main")
            assertTrue(repository.checkout.switchTo("main") is Head.Branch)
            matches(repository, storage, root, main)
            assertTrue(repository.index.status().isClean, repository.index.status().toString())

            val deep = repository.resolve("feature/deep")
            repository.checkout.switchTo("feature/deep")
            matches(repository, storage, root, deep)
            assertTrue(repository.index.status().isClean, repository.index.status().toString())

            val head = repository.checkout.switchTo("light")
            assertTrue(head is Head.Detached && head.id == repository.resolve("light"))
            matches(repository, storage, root, repository.resolve("light"))
            assertTrue(repository.index.status().isClean)

            // Work not committed, in a file the next commit changes, stops it; discarding it does not.
            repository.checkout.switchTo("main")
            val changed = repository.files.list(main, "docs").first().let { "docs/${it.name}" }
            (storage as WritableGitStorage).let { writable ->
                writable.remove("${at(root).trimEnd('/')}/$changed")
                writable.create("${at(root).trimEnd('/')}/$changed").apply { write("mine\n".encodeToByteArray()); close() }
            }
            if (repository.files.find(deep, changed)?.id != repository.files.find(main, changed)?.id) {
                assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { repository.checkout.switchTo("feature/deep") }.failure)
                repository.checkout.switchTo("feature/deep", discardChanges = true)
                matches(repository, storage, root, deep)
            } else {
                repository.checkout.restore(changed)
            }
            assertTrue(repository.index.status().isClean, repository.index.status().toString())
            assertNull(storage.kind("${at(root).trimEnd('/')}/.git/index.lock"))
            repository.close()
        }
    }
}
