package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.Change
import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.FileMode
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.SubmoduleState
import com.oddlyclever.kgit.SubmoduleUpdateOptions
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.internal.readWhole
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What working with submodules must do, against the test server's `super.git`: `sub.git` at `libs/sub`, and
 * `nested.git`, named `nested`, with `sub.git` of its own, at `deps/nested`, each by a relative address. Its last commit
 * moved `libs/sub` from `sub.git`'s first commit to its second. Every target runs these.
 */
internal class SubmoduleScenarios(private val served: Served, private val mode: String = "git") {
    private val url get() = served.url(mode, "super.git")

    private suspend fun GitStorage.text(path: String): String? = readWhole(path, com.oddlyclever.kgit.GitLimits())?.decodeToString()

    /** A clone with its submodules, all the way down, at the commits recorded. */
    suspend fun cloned(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true, submodules = true))
        assertEquals("two\n", storage.text("$path/libs/sub/lib.txt"))
        assertEquals("nested\n", storage.text("$path/deps/nested/nested.txt"))
        assertEquals("one\n", storage.text("$path/deps/nested/sub/lib.txt"))
        val listed = repository.submodules.list()
        assertEquals(listOf("deps/nested", "libs/sub"), listed.map { it.path })
        assertEquals(listOf("nested", "libs/sub"), listed.map { it.name })
        assertEquals(listOf("../nested.git", "../sub.git"), listed.map { it.url })
        assertEquals(listOf(served.url(mode, "nested.git"), served.url(mode, "sub.git")), listed.map { it.configuredUrl })
        for (submodule in listed) {
            assertEquals(SubmoduleState.Current, submodule.state, "$submodule")
            assertEquals(submodule.recorded, submodule.checkedOut)
            assertTrue(submodule.initialized)
        }
        assertEquals(StorageKind.File, storage.kind("$path/libs/sub/.git"))
        assertEquals(StorageKind.Directory, storage.kind("$path/.git/modules/libs/sub"))
        assertEquals(StorageKind.Directory, storage.kind("$path/.git/modules/nested/modules/sub"))
        val library = repository.submodules.open("libs/sub")
        val head = library.references.head()
        assertTrue(head is Head.Detached && head.id == listed[1].recorded, "$head")
        assertTrue(library.index.status().isClean)
        library.close()
        assertTrue(repository.index.status().isClean, repository.index.status().toString())
        repository.close()
    }

    /** Initialising one, updating it alone, then the rest, then the ones inside them. */
    suspend fun stepByStep(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true))
        assertEquals(listOf(SubmoduleState.NotCheckedOut, SubmoduleState.NotCheckedOut), repository.submodules.list().map { it.state })
        assertEquals(listOf(false, false), repository.submodules.list().map { it.initialized })
        assertEquals("-${repository.submodules.list()[1].recorded} libs/sub", repository.submodules.list()[1].toString())
        assertEquals(listOf("libs/sub"), repository.submodules.init(listOf("libs/sub")).map { it.path })
        assertEquals(emptyList(), repository.submodules.init(listOf("libs/sub")))
        val first = repository.submodules.update()
        assertEquals(listOf("libs/sub"), first.map { it.path })
        assertTrue(first.single().cloned)
        assertEquals(StorageKind.Directory, storage.kind("$path/deps/nested"))
        assertTrue(storage.list("$path/deps/nested").isEmpty())
        // Nothing to do the second time.
        assertEquals(emptyList(), repository.submodules.update())
        val second = repository.submodules.update(options = SubmoduleUpdateOptions(init = true))
        assertEquals(listOf("deps/nested"), second.map { it.path })
        assertTrue(storage.list("$path/deps/nested/sub").isEmpty())
        val third = repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true))
        assertEquals(listOf("deps/nested/sub"), third.map { it.path })
        assertEquals("one\n", storage.text("$path/deps/nested/sub/lib.txt"))
        repository.close()
    }

    /** The repository moved to a commit that records another commit of a submodule, and the submodule after it. */
    suspend fun movedAndUpdated(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true, submodules = true))
        val before = repository.submodules.list().first { it.path == "libs/sub" }
        val older = repository.history.from(repository.resolve("HEAD"), limit = 2).let { flow ->
            val all = ArrayList<com.oddlyclever.kgit.Commit>()
            flow.collect { all += it }
            all.last()
        }
        // Checking out leaves what is in the submodule as it was, and records the other commit.
        repository.checkout.switchTo(older.id.toString())
        assertEquals("two\n", storage.text("$path/libs/sub/lib.txt"))
        val moved = repository.submodules.list().first { it.path == "libs/sub" }
        assertEquals(SubmoduleState.Moved, moved.state)
        assertEquals(before.recorded, moved.checkedOut)
        assertEquals("+${before.recorded} libs/sub", moved.toString())
        val status = repository.index.status()
        val file = status.files.single()
        assertEquals("libs/sub", file.path)
        assertEquals(Change.Modified, file.unstaged)
        assertTrue(file.submodule!!.newCommits)
        assertFalse(file.submodule!!.modifiedContent)
        val patch = repository.differences.patch(repository.differences.unstaged())
        assertContains(patch, "-Subproject commit ${moved.recorded}\n+Subproject commit ${before.recorded}\n")
        val updated = repository.submodules.update()
        assertEquals(listOf("libs/sub"), updated.map { it.path })
        assertEquals(before.recorded, updated.single().before)
        assertEquals("one\n", storage.text("$path/libs/sub/lib.txt"))
        assertTrue(repository.index.status().isClean)
        repository.close()
    }

    /** Changes inside a submodule, as status and differences show them. */
    suspend fun changedInside(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true, submodules = true))
        val recorded = repository.submodules.list().first { it.path == "libs/sub" }.recorded!!
        storage.create("$path/libs/sub/new.txt").also { it.write("new\n".encodeToByteArray()) }.close()
        repository.index.status().files.single().let {
            assertEquals(Change.Modified, it.unstaged)
            assertEquals("untracked content", it.submodule.toString())
        }
        // Untracked files alone are no difference, as git diff shows none.
        assertEquals(emptyList(), repository.differences.unstaged())
        storage.remove("$path/libs/sub/lib.txt")
        storage.create("$path/libs/sub/lib.txt").also { it.write("changed\n".encodeToByteArray()) }.close()
        repository.index.status().files.single().let {
            assertTrue(it.submodule!!.modifiedContent)
            assertTrue(it.submodule!!.untrackedContent)
            assertFalse(it.submodule!!.newCommits)
        }
        val differences = repository.differences.unstaged()
        assertTrue(differences.single().dirty)
        assertEquals(
            "diff --git a/libs/sub b/libs/sub\n--- a/libs/sub\n+++ b/libs/sub\n@@ -1 +1 @@\n-Subproject commit $recorded\n+Subproject commit $recorded-dirty\n",
            repository.differences.patch(differences),
        )
        // Taking it out of use refuses to lose that, unless forced.
        val refused = assertFailsWith<GitException> { repository.submodules.deinit(listOf("libs/sub")) }
        assertEquals(GitFailure.Refused, refused.failure)
        assertEquals("changed\n", storage.text("$path/libs/sub/lib.txt"))
        repository.submodules.deinit(listOf("libs/sub"), force = true)
        assertTrue(storage.list("$path/libs/sub").isEmpty())
        repository.close()
    }

    /** Taken out of use and brought back, from the repository kept in `.git/modules`. */
    suspend fun deinitAndBack(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true, submodules = true))
        repository.submodules.deinit(listOf("libs/sub"))
        assertTrue(storage.list("$path/libs/sub").isEmpty())
        val gone = repository.submodules.list().first { it.path == "libs/sub" }
        assertEquals(SubmoduleState.NotCheckedOut, gone.state)
        assertFalse(gone.initialized)
        assertNull(gone.configuredUrl)
        assertFalse(storage.text("$path/.git/config")!!.contains("[submodule \"libs/sub\"]"))
        assertEquals(StorageKind.Directory, storage.kind("$path/.git/modules/libs/sub"))
        assertTrue(repository.index.status().isClean)
        // Brought back without cloning again.
        served.requests.clear()
        val back = repository.submodules.update(listOf("libs/sub"), SubmoduleUpdateOptions(init = true))
        assertFalse(back.single().cloned)
        assertEquals(emptyList(), served.requests)
        assertEquals("two\n", storage.text("$path/libs/sub/lib.txt"))
        assertEquals(SubmoduleState.Current, repository.submodules.list().first { it.path == "libs/sub" }.state)
        val failed = assertFailsWith<IllegalArgumentException> { repository.submodules.deinit() }
        assertContains(failed.message!!, "Name the submodules")
        repository.submodules.deinit(all = true)
        assertTrue(repository.submodules.list().all { it.state == SubmoduleState.NotCheckedOut })
        repository.close()
    }

    /** A submodule added to a repository that had none. */
    suspend fun added(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(served.url(mode, "history.git"), path, served.network(), storage, CloneOptions(checkout = true))
        val added = repository.submodules.add("../sub.git", "vendor/sub")
        assertEquals("vendor/sub", added.name)
        assertEquals("../sub.git", added.url)
        assertEquals(served.url(mode, "sub.git"), added.configuredUrl)
        assertEquals(SubmoduleState.Current, added.state)
        assertEquals("[submodule \"vendor/sub\"]\n\tpath = vendor/sub\n\turl = ../sub.git\n", storage.text("$path/.gitmodules"))
        val head = repository.submodules.open("vendor/sub").let { inner -> inner.references.head().also { inner.close() } }
        assertTrue(head is Head.Branch && head.name == "refs/heads/main", "$head")
        val staged = repository.index.entries().filter { it.path == ".gitmodules" || it.path == "vendor/sub" }
        assertEquals(listOf(FileMode.File, FileMode.Submodule), staged.map { it.mode })
        assertEquals(added.recorded, staged[1].id)
        assertEquals(listOf(Change.Added, Change.Added), repository.index.status().files.map { it.staged })
        val again = assertFailsWith<GitException> { repository.submodules.add("../sub.git", "vendor/sub") }
        assertEquals(GitFailure.Refused, again.failure)
        repository.close()
    }

    /**
     * What `.gitmodules` says that git refuses, each refused before anything is fetched or written: a name that leads
     * out of `.git/modules`, a path outside the working tree, an address that is an option or a local path, and an
     * update mode that runs a command.
     */
    suspend fun hostile(storage: WritableGitStorage, path: String) {
        val repository = Repository.clone(url, path, served.network(), storage, CloneOptions(checkout = true))
        val config = storage.text("$path/.git/config")
        val cases = listOf(
            "[submodule \"../../escape\"]\n\tpath = libs/sub\n\turl = ../sub.git\n" to GitFailure.Refused,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = -upload-pack=touch\n" to GitFailure.Refused,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = /tmp/elsewhere\n" to GitFailure.Unsupported,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = file:///tmp/elsewhere\n" to GitFailure.Unsupported,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ssh://-oProxyCommand=touch%20owned/sub.git\n" to GitFailure.Refused,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ../sub.git\n\tupdate = !touch owned\n" to GitFailure.Refused,
            "[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ../../../../sub.git\n" to GitFailure.Refused,
        )
        for ((text, failure) in cases) {
            storage.remove("$path/.gitmodules")
            storage.create("$path/.gitmodules").also { it.write(text.encodeToByteArray()) }.close()
            val refused = assertFailsWith<GitException>(text) { repository.submodules.update(listOf("libs/sub"), SubmoduleUpdateOptions(init = true)) }
            assertEquals(failure, refused.failure, "$text: ${refused.message}")
            assertNull(storage.kind("$path/.git/modules"), text)
            assertTrue(storage.list("$path/libs/sub").isEmpty(), text)
            assertEquals(config, storage.text("$path/.git/config"), text)
        }
        repository.close()
    }
}
