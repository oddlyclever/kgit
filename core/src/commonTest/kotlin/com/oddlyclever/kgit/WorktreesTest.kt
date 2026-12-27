package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Linked worktrees on every target and in memory: added, listed, locked, removed and pruned. */
class WorktreesTest {
    @Test
    fun a_worktree_added_listed_locked_and_removed() = runTest {
        everyday.everywhere { storage, root ->
            val top = root.trimEnd('/')
            val repository = Repository.open(root.ifEmpty { "/" }, storage)
            val head = repository.references.head() as? Head.Branch ?: return@everywhere
            val writable = storage as WritableGitStorage

            val added = repository.worktrees.add("$top/linked", newBranch = "task")
            assertEquals("linked", added.name)
            assertEquals("refs/heads/task", (added.head as Head.Branch).name)
            assertEquals(head.id, (added.head as Head.Branch).id)
            assertFalse(added.isMissing)
            val linked = Repository.open(added.path, storage)
            assertTrue(linked.index.status().isClean, linked.index.status().toString())
            val checkedOut = linked.index.entries().map { it.path }
            assertTrue(checkedOut.isNotEmpty())
            for (path in checkedOut) assertNotNull(storage.kind("${added.path}/$path"), path)

            val all = repository.worktrees.list()
            assertEquals(2, all.size)
            assertTrue(all[0].isMain)
            assertEquals(added.path, all[1].path)

            // Its branch is taken while it is checked out there.
            assertFailsWith<GitException> { repository.worktrees.add("$top/again", commitish = "task") }
            assertNull(storage.kind("$top/again"))

            repository.worktrees.lock(added.path, "on a stick")
            assertEquals("on a stick", repository.worktrees.list()[1].lockReason)
            assertFailsWith<GitException> { repository.worktrees.remove(added.path) }
            repository.worktrees.unlock("linked")

            writable.makeDirectory("${added.path}/scratch")
            (writable.create("${added.path}/scratch/note.txt")).apply { write("not committed\n".encodeToByteArray()); close() }
            val refused = assertFailsWith<GitException> { repository.worktrees.remove(added.path) }
            assertEquals(GitFailure.Conflict, refused.failure)
            repository.worktrees.remove(added.path, discardChanges = true)
            assertNull(storage.kind(added.path))
            assertEquals(1, repository.worktrees.list().size)
            assertNotNull(repository.references.find("refs/heads/task"))
        }
    }

    @Test
    fun prune_takes_only_what_is_gone_and_not_locked() = runTest {
        everyday.everywhere { storage, root ->
            val top = root.trimEnd('/')
            val repository = Repository.open(root.ifEmpty { "/" }, storage)
            if (repository.references.head() !is Head.Branch) return@everywhere
            val writable = storage as WritableGitStorage
            val gone = repository.worktrees.add("$top/gone", detach = true)
            val kept = repository.worktrees.add("$top/kept", detach = true, lock = "")
            val here = repository.worktrees.add("$top/here", detach = true)
            for (path in listOf(gone.path, kept.path)) {
                for (name in storage.list(path)) writable.removeAllForTest("$path/$name")
                writable.remove(path)
            }
            assertTrue(repository.worktrees.list().single { it.name == gone.name }.isMissing)
            assertEquals(listOf(gone.name), repository.worktrees.prune())
            assertEquals(listOf(kept.name, here.name).sortedBy { it }, repository.worktrees.list().drop(1).map { it.name }.sortedBy { it })
            assertEquals(emptyList(), repository.worktrees.prune())
        }
    }

    private suspend fun WritableGitStorage.removeAllForTest(path: String) {
        if (kind(path) == StorageKind.Directory) for (name in list(path)) removeAllForTest("$path/$name")
        remove(path)
    }
}
