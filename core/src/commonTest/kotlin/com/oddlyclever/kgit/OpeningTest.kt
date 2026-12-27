package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.detached
import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.fixtures.holder
import com.oddlyclever.kgit.fixtures.packedOld
import com.oddlyclever.kgit.fixtures.reftable
import com.oddlyclever.kgit.fixtures.sha256
import com.oddlyclever.kgit.fixtures.together
import com.oddlyclever.kgit.fixtures.withPlace
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class OpeningTest {

    private fun Repository.places() = gitDirectory to workingTree

    @Test
    fun with_a_working_tree() = runTest {
        everyday.everywhere { storage, root ->
            val top = root.ifEmpty { "/" }
            assertEquals("$root/.git" to top, Repository.open(top, storage).places())
            // git's own directory leads to the same.
            assertEquals("$root/.git" to top, Repository.open("$root/.git", storage).places())
            assertEquals(false, Repository.open("$root/./.git/..", storage).isBare)
        }
    }

    @Test
    fun bare() = runTest {
        packedOld.everywhere { storage, root ->
            val repository = Repository.open(root.ifEmpty { "/" }, storage)
            assertEquals(root.ifEmpty { "/" } to null, repository.places())
            assertEquals(true, repository.isBare)
        }
    }

    @Test
    fun through_a_git_file() = runTest {
        together.everywhere { storage, root ->
            val linked = Repository.open("$root/linked", storage)
            assertEquals("$root/main/.git/worktrees/linked" to "$root/linked", linked.places())
            assertEquals(together.answer("linked"), linked.objects.commit(linked.resolve("HEAD")).id.toString())
            assertEquals(linked.places(), Repository.open(linked.gitDirectory, storage).places())
        }
        holder.everywhere { storage, root ->
            val lib = Repository.open("$root/lib", storage)
            assertEquals("$root/.git/modules/lib" to "$root/lib", lib.places())
            assertEquals(holder.answer("lib"), "${lib.resolve("HEAD")}")
            assertEquals(lib.places(), Repository.open(lib.gitDirectory, storage).places())
        }
    }

    @Test
    fun found_from_inside() = runTest {
        together.everywhere { storage, root ->
            for (path in listOf("linked", "linked/in", "linked/in/side", "linked/in/side/file.txt")) {
                assertEquals("$root/linked", Repository.find("$root/$path", storage).workingTree, path)
            }
            assertEquals("$root/main", Repository.find("$root/main/.git/refs/heads", storage).workingTree)
        }
        val storage = packedOld.inMemory()
        assertNull(Repository.find("/objects/pack", storage).workingTree)
    }

    @Test
    fun nothing_there() = runTest {
        val storage = MemoryStorage()
        storage.putDirectory("/empty/.git")
        storage.put("/file/.git", "what is this".encodeToByteArray())
        storage.put("/lost/.git", "gitdir: ../not/there".encodeToByteArray())
        for (path in listOf("/", "/none", "/empty", "/file", "/lost")) {
            assertEquals(GitFailure.NotARepository, assertFailsWith<GitException>(path) { Repository.open(path, storage) }.failure)
            assertEquals(GitFailure.NotARepository, assertFailsWith<GitException>(path) { Repository.find(path, storage) }.failure)
        }
        withPlace { place ->
            assertEquals(GitFailure.NotARepository, assertFailsWith<GitException> { Repository.open(place.root, place.storage) }.failure)
            assertEquals(GitFailure.NotARepository, assertFailsWith<GitException> { Repository.open("${place.root}/none", place.storage) }.failure)
        }
    }

    private suspend fun refusal(storage: GitStorage): String =
        assertFailsWith<GitException> { Repository.open("/", storage) }.also { assertEquals(GitFailure.Unsupported, it.failure) }.message!!

    @Test
    fun what_kgit_does_not_know_is_refused_by_name() = runTest {
        assertContains(refusal(sha256.inMemory()), "sha256")
        assertContains(refusal(reftable.inMemory()), "reftable")
        for ((config, named) in mapOf(
            "[core]\n\trepositoryformatversion = 1\n[extensions]\n\tsomethingNew = fancy\n" to "somethingnew = fancy",
            "[core]\nrepositoryformatversion=1\n[extensions]\ncompatObjectFormat=sha256" to "compatobjectformat",
            "[core]\n\trepositoryformatversion = 2\n" to "version 2",
            "[core]\n\trepositoryformatversion = next\n" to "next",
        )) {
            val storage = detached.inMemory()
            storage.put("/.git/config", config.encodeToByteArray())
            assertContains(refusal(storage), named)
        }
    }

    @Test
    fun what_changes_nothing_is_not_refused() = runTest {
        for (config in listOf(
            "", "[core]\n", "[extensions]\n\tsomethingNew = fancy\n",
            "[core]\n\trepositoryformatversion = 1\n[extensions]\n\tnoop = x\n\tpreciousObjects\n\tobjectFormat = sha1\n\trefStorage = files\n\trelativeWorktrees = true\n",
        )) {
            val storage = detached.inMemory()
            storage.put("/.git/config", config.encodeToByteArray())
            assertEquals("/" to detached.answer("head"), Repository.open("/", storage).let { it.workingTree to "${it.resolve("HEAD")}" })
        }
    }

    @Test
    fun a_working_tree_set_elsewhere() = runTest {
        val storage = detached.inMemory()
        storage.put("/.git/config", "[core]\n\tworktree = ../files\n".encodeToByteArray())
        storage.putDirectory("/files")
        assertEquals("/files", Repository.open("/", storage).workingTree)
        storage.put("/.git/config", "[core]\n\trepositoryformatversion = 1\n[extensions]\n\tworktreeConfig = true\n".encodeToByteArray())
        storage.put("/.git/config.worktree", "[core]\n\tbare = true\n".encodeToByteArray())
        assertNull(Repository.open("/", storage).workingTree)
    }

    @Test
    fun a_configuration_that_cannot_be_read() = runTest {
        val storage = detached.inMemory()
        storage.put("/.git/config", "[core\n".encodeToByteArray())
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { Repository.open("/", storage) }.failure)
    }
}
