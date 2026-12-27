package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.Repositories
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Submodules carried along with what the repository does, against git doing the same in a clone of the same served
 * repositories: checking out, merging, pulling and fetching with recursion, following a submodule's branch, updating by
 * rebase and merge, shallow submodules, and absorbing a submodule's own git directory.
 */
class SubmoduleRecursionByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val directory = Files.createTempDirectory("kgit-submodule-recursion").toRealPath().toFile()
    private val storage = diskStorage()

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, check: Boolean = true): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "A. Author"
            environment()["GIT_AUTHOR_EMAIL"] = "author@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (check) check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output.trimEnd()
    }

    private fun run(check: suspend () -> Unit) = runTest(timeout = 5.minutes) { check() }

    private val person = Person("C. Committer", "committer@example.com", kotlin.time.Instant.fromEpochSeconds(1_700_000_000), 0)

    /** `git submodule status` without the description of each commit at the end of its line. */
    private fun status(at: File) = git(at, "submodule", "status", "--recursive").lines().map { it.substringBefore(" (") }

    /**
     * A library with three commits on main and one on `stable`, and an app on main recording its first, with a branch
     * `newer` recording its second; served as `<name>-library.git` and `<name>-app.git`.
     */
    private class Served2(val first: String, val second: String, val third: String, val stable: String, val app: String, val library: File, val appBare: File)

    private fun repositories(name: String, gitmodulesExtra: String = ""): Served2 {
        val root = server.root
        val library = File(root, "$name-library.git")
        Repositories.git(root, "init", "-q", "--bare", "-b", "main", library.name)
        val first = Repositories.commit(library, "main", mapOf("a.txt" to "one\n".toByteArray()), "One")
        val second = Repositories.commit(library, "main", mapOf("a.txt" to "two\n".toByteArray()), "Two")
        val third = Repositories.commit(library, "main", mapOf("a.txt" to "three\n".toByteArray()), "Three")
        val stable = Repositories.commit(library, "stable", mapOf("b.txt" to "stable\n".toByteArray()), "Stable", parent = first)
        val app = File(root, "$name-app.git")
        Repositories.git(root, "init", "-q", "--bare", "-b", "main", app.name)
        val modules = "[submodule \"library\"]\n\tpath = library\n\turl = ../${library.name}\n$gitmodulesExtra"
        Repositories.commit(app, "main", mapOf(".gitmodules" to modules.toByteArray(), "app.txt" to "app\n".toByteArray()), "App", links = mapOf("library" to first))
        Repositories.commit(app, "newer", mapOf("app.txt" to "newer\n".toByteArray()), "Newer library", parent = "main", links = mapOf("library" to second))
        return Served2(first, second, third, stable, served.url("git", app.name), library, app)
    }

    private fun head(at: File) = git(at, "rev-parse", "HEAD")

    @Test
    fun checkout_and_merge_carry_submodules_as_git_does() = run {
        val r = repositories("checkout")
        val repository = Repository.clone(r.app, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        git(directory, "clone", "-q", "--recurse-submodules", r.app, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")

        // A switch with recursion, and one by submodule.recurse.
        repository.checkout.switchTo("origin/newer", recurseSubmodules = true)
        git(theirs, "checkout", "-q", "--recurse-submodules", "origin/newer")
        assertEquals(status(theirs), status(ours))
        assertEquals(r.second, head(File(ours, "library")))
        git(ours, "config", "submodule.recurse", "true")
        git(theirs, "config", "submodule.recurse", "true")
        repository.checkout.switchTo("main")
        git(theirs, "checkout", "-q", "main")
        assertEquals(status(theirs), status(ours))
        assertEquals(r.first, head(File(ours, "library")))

        // A merge leaves submodules where they were even with submodule.recurse set, as git's does; asked, it updates them.
        repository.merges.merge("origin/newer", MergeOptions(committer = person))
        git(theirs, "merge", "-q", "origin/newer")
        assertEquals(status(theirs), status(ours))
        assertEquals(r.first, head(File(ours, "library")))
        repository.checkout.switchTo("main", discardChanges = true)
        git(ours, "reset", "-q", "--hard", "origin/main")
        repository.merges.merge("origin/newer", MergeOptions(committer = person, recurseSubmodules = true))
        assertEquals(r.second, head(File(ours, "library")))

        // Without recursion, the submodule stays where it was, as git's does.
        git(ours, "config", "submodule.recurse", "false")
        repository.checkout.switchTo("main")
        assertEquals(r.second, head(File(ours, "library")))
        repository.close()
    }

    @Test
    fun pull_and_fetch_fetch_submodules_on_demand_as_git_does() = run {
        val r = repositories("fetch")
        val repository = Repository.clone(r.app, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        val ours = File(directory, "ours")
        // The library moves on, and the app records a commit of it the clone has not seen.
        val fourth = Repositories.commit(r.library, "main", mapOf("a.txt" to "four\n".toByteArray()), "Four")
        Repositories.commit(r.appBare, "main", emptyMap(), "Library four", links = mapOf("library" to fourth))

        // No: the submodule is not fetched into.
        repository.fetch(recurseSubmodules = SubmoduleFetch.No)
        assertFalse(git(File(ours, "library"), "cat-file", "-e", fourth, check = false).isEmpty() && git(File(ours, "library"), "rev-parse", "--verify", "-q", "$fourth^{commit}", check = false) == fourth)

        // On demand, git's default: fetched, since the new commit is not there; then a pull checks it out.
        git(ours, "update-ref", "-d", "refs/remotes/origin/main")
        git(ours, "update-ref", "refs/remotes/origin/main", git(ours, "rev-parse", "main"))
        repository.fetch()
        assertEquals(fourth, git(File(ours, "library"), "rev-parse", "--verify", "$fourth^{commit}"))
        val pulled = repository.pull(options = MergeOptions(recurseSubmodules = true, committer = person))
        assertTrue(pulled.merge is MergeResult.FastForwarded, "${pulled.merge}")
        assertEquals(fourth, head(File(ours, "library")))
        assertTrue(status(ours).all { it.startsWith(" ") }, status(ours).toString())
        repository.close()
    }

    @Test
    fun update_with_remote_follows_the_branch_as_git_does() = run {
        val r = repositories("remote")
        val repository = Repository.clone(r.app, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        git(directory, "clone", "-q", "--recurse-submodules", r.app, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")
        repository.submodules.update(options = SubmoduleUpdateOptions(remote = true))
        git(theirs, "submodule", "update", "-q", "--remote")
        assertEquals(head(File(theirs, "library")), head(File(ours, "library")))
        assertEquals(r.third, head(File(ours, "library")))
        // A branch named in the configuration.
        git(ours, "config", "submodule.library.branch", "stable")
        git(theirs, "config", "submodule.library.branch", "stable")
        repository.submodules.update(options = SubmoduleUpdateOptions(remote = true))
        git(theirs, "submodule", "update", "-q", "--remote")
        assertEquals(head(File(theirs, "library")), head(File(ours, "library")))
        assertEquals(r.stable, head(File(ours, "library")))
        repository.close()
    }

    @Test
    fun rebase_and_merge_update_modes_as_git_does() = run {
        for (mode in listOf("rebase", "merge")) {
            val r = repositories("mode-$mode")
            val sides = listOf("ours-$mode", "theirs-$mode").map { name ->
                git(directory, "clone", "-q", "--recurse-submodules", r.app, name)
                val at = File(directory, name)
                val library = File(at, "library")
                // Local work on a branch in the submodule.
                git(library, "checkout", "-q", "-b", "work")
                File(library, "local.txt").writeText("local\n")
                git(library, "add", "local.txt")
                git(library, "-c", "user.name=A", "-c", "user.email=a@example.com", "commit", "-q", "-m", "Local")
                git(at, "config", "submodule.library.update", mode)
                git(at, "checkout", "-q", "origin/newer")
                at
            }
            val (ours, theirs) = sides
            val repository = Repository.open(ours.path, storage, network = served.network())
            repository.submodules.update(options = SubmoduleUpdateOptions(person = person))
            repository.close()
            git(theirs, "-c", "user.name=C. Committer", "-c", "user.email=committer@example.com", "submodule", "update", "-q")
            val ourLibrary = File(ours, "library")
            val theirLibrary = File(theirs, "library")
            assertEquals(git(theirLibrary, "symbolic-ref", "-q", "HEAD"), git(ourLibrary, "symbolic-ref", "-q", "HEAD"), mode)
            assertEquals(git(theirLibrary, "rev-parse", "HEAD^{tree}"), git(ourLibrary, "rev-parse", "HEAD^{tree}"), mode)
            assertEquals(git(theirLibrary, "log", "--format=%s %P", "-3").lines().size, git(ourLibrary, "log", "--format=%s %P", "-3").lines().size, mode)
            assertEquals(git(theirLibrary, "rev-list", "--parents", "-1", "HEAD").split(' ').size, git(ourLibrary, "rev-list", "--parents", "-1", "HEAD").split(' ').size, mode)
            assertTrue(git(ourLibrary, "merge-base", "--is-ancestor", r.second, "HEAD", check = false).isEmpty(), mode)
        }
    }

    @Test
    fun shallow_submodules_as_git_clones_them() = run {
        val r = repositories("shallow", gitmodulesExtra = "\tshallow = true\n")
        val repository = Repository.clone(r.app, "$directory/ours", served.network(), storage, CloneOptions(checkout = true))
        repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recommendShallow = true))
        repository.close()
        git(directory, "clone", "-q", r.app, "theirs")
        val theirs = File(directory, "theirs")
        git(theirs, "submodule", "update", "-q", "--init", "--recommend-shallow")
        val ours = File(directory, "ours")
        assertEquals(git(File(theirs, "library"), "rev-list", "--count", "HEAD"), git(File(ours, "library"), "rev-list", "--count", "HEAD"))
        assertEquals("true", git(File(ours, "library"), "rev-parse", "--is-shallow-repository"))
        git(File(ours, "library"), "fsck", "--no-dangling")

        // A depth asked for, on a submodule .gitmodules does not mark.
        val plain = repositories("depth")
        val other = Repository.clone(plain.app, "$directory/deep", served.network(), storage, CloneOptions(checkout = true))
        other.submodules.update(options = SubmoduleUpdateOptions(init = true, depth = 1))
        other.close()
        assertEquals("1", git(File(directory, "deep/library"), "rev-list", "--count", "HEAD"))
    }

    @Test
    fun absorbing_a_submodule_git_directory_as_git_does() = run {
        val r = repositories("absorb")
        val sides = listOf("ours", "theirs").map { name ->
            git(directory, "clone", "-q", r.app, name)
            val at = File(directory, name)
            // A repository cloned into the submodule's folder by hand, with its git directory inside.
            File(at, "library").delete()
            git(at, "clone", "-q", served.url("git", r.library.name), "library")
            git(File(at, "library"), "checkout", "-q", r.first)
            git(at, "submodule", "init")
            at
        }
        val (ours, theirs) = sides
        val repository = Repository.open(ours.path, storage, network = served.network())
        assertEquals(listOf("library"), repository.submodules.absorbGitDirectories())
        assertEquals(emptyList(), repository.submodules.absorbGitDirectories())
        repository.close()
        git(theirs, "submodule", "absorbgitdirs")
        assertEquals(File(theirs, "library/.git").readText(), File(ours, "library/.git").readText())
        assertEquals(git(File(theirs, "library"), "config", "core.worktree"), git(File(ours, "library"), "config", "core.worktree"))
        assertEquals(status(theirs), status(ours))
        git(File(ours, "library"), "fsck", "--no-dangling")
        // Taken out of use and brought back, as git does with an absorbed one.
        git(ours, "submodule", "deinit", "-q", "library")
        git(ours, "submodule", "update", "-q", "--init")
        assertEquals(r.first, head(File(ours, "library")))
    }
}
