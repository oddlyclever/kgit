package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.fixtures.SubmoduleScenarios
import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.Repositories
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Submodules from git's own server, against git's `submodule` commands on the same repositories: the same layout on
 * disk, the same configuration, the same status, and each able to carry on with what the other set up.
 */
class SubmoduleByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val scenarios = SubmoduleScenarios(served)
    private val directory = Files.createTempDirectory("kgit-submodules").toRealPath().toFile()
    private val storage = diskStorage()
    private val superUrl = served.url("git", "super.git")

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

    private fun submoduleConfig(at: File) = git(at, "config", "--get-regexp", "^submodule\\.", check = false)

    /** `git submodule status` without the description of each commit at the end of its line. */
    private fun status(at: File, vararg more: String) = git(at, "submodule", "status", *more).lines().map { it.substringBefore(" (") }

    // The scenarios every target runs, here on the disk and in memory, with git's checks after some.

    @Test fun cloned() = run {
        scenarios.cloned(storage, "$directory/disk")
        scenarios.cloned(MemoryStorage(), "/clones/memory")
        for (at in listOf("disk", "disk/libs/sub", "disk/deps/nested", "disk/deps/nested/sub")) git(File(directory, at), "fsck", "--strict", "--no-dangling")
    }

    @Test fun step_by_step() = run {
        scenarios.stepByStep(storage, "$directory/disk")
        scenarios.stepByStep(MemoryStorage(), "/clones/memory")
        assertEquals("", git(File(directory, "disk"), "status", "--porcelain"))
    }

    @Test fun moved_and_updated() = run {
        scenarios.movedAndUpdated(storage, "$directory/disk")
        scenarios.movedAndUpdated(MemoryStorage(), "/clones/memory")
        assertTrue(status(File(directory, "disk")).all { it.startsWith(" ") })
    }

    @Test fun changed_inside() = run {
        scenarios.changedInside(storage, "$directory/disk")
        scenarios.changedInside(MemoryStorage(), "/clones/memory")
    }

    @Test fun deinit_and_back() = run {
        scenarios.deinitAndBack(storage, "$directory/disk")
        scenarios.deinitAndBack(MemoryStorage(), "/clones/memory")
    }

    @Test fun added() = run {
        scenarios.added(storage, "$directory/disk")
        scenarios.added(MemoryStorage(), "/clones/memory")
        git(File(directory, "disk"), "fsck", "--strict", "--no-dangling")
    }

    @Test fun hostile() = run {
        scenarios.hostile(storage, "$directory/disk")
        scenarios.hostile(MemoryStorage(), "/clones/memory")
    }

    // Against git.

    @Test
    fun a_clone_as_git_clones_it() = run {
        Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true)).close()
        git(directory, "clone", "-q", "--recurse-submodules", superUrl, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")
        assertEquals(git(theirs, "submodule", "status", "--recursive"), git(ours, "submodule", "status", "--recursive"))
        assertEquals(submoduleConfig(theirs), submoduleConfig(ours))
        assertEquals(submoduleConfig(File(theirs, "deps/nested")), submoduleConfig(File(ours, "deps/nested")))
        for (path in listOf("libs/sub", "deps/nested", "deps/nested/sub")) {
            assertEquals(File(theirs, "$path/.git").readText(), File(ours, "$path/.git").readText(), path)
            assertEquals(git(File(theirs, path), "config", "core.worktree"), git(File(ours, path), "config", "core.worktree"), path)
            assertEquals(git(File(theirs, path), "rev-parse", "--absolute-git-dir").removePrefix(theirs.path), git(File(ours, path), "rev-parse", "--absolute-git-dir").removePrefix(ours.path), path)
            assertEquals(git(File(theirs, path), "status", "--porcelain"), git(File(ours, path), "status", "--porcelain"), path)
            git(File(ours, path), "fsck", "--strict", "--no-dangling")
        }
        assertEquals("", git(ours, "status", "--porcelain"))
        // kgit's list says what git's status says.
        val repository = Repository.open(ours.path, storage)
        assertEquals(status(theirs), repository.submodules.list().map { it.toString() })
        repository.close()
    }

    @Test
    fun git_updates_what_kgit_initialised() = run {
        val repository = Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true))
        repository.submodules.init()
        repository.close()
        git(directory, "clone", "-q", superUrl, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")
        git(theirs, "submodule", "init")
        assertEquals(submoduleConfig(theirs), submoduleConfig(ours))
        git(ours, "submodule", "update", "--recursive")
        assertTrue(status(ours).all { it.startsWith(" ") }, status(ours).toString())
        assertEquals("two\n", File(ours, "libs/sub/lib.txt").readText())
    }

    @Test
    fun partial_submodules_as_git_filters_them() = run {
        val made = listOf("theirs", "ours").map { name -> File(directory, "partial-$name").also { git(directory, "clone", "-q", superUrl, it.path) } }
        val (theirs, ours) = made
        git(theirs, "submodule", "update", "-q", "--init", "--recursive", "--filter=blob:none")
        val repository = Repository.open(ours.path, storage, network = served.network())
        repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true, contents = Contents.WhenOpened))
        repository.close()
        assertEquals(status(theirs, "--recursive"), status(ours, "--recursive"))
        fun files(at: File) = at.walkTopDown().onEnter { it.name != ".git" }.filter { it.isFile && it.name != ".git" }
            .associate { it.relativeTo(at).path to it.readText() }
        assertEquals(files(theirs), files(ours))
        for (path in listOf("libs/sub", "deps/nested", "deps/nested/sub")) {
            // kgit's partial clones also write `extensions.partialclone`, which git 2.56 no longer writes and still reads.
            for (key in listOf("remote.origin.promisor", "remote.origin.partialclonefilter")) {
                assertEquals(git(File(theirs, path), "config", "--get", key, check = false), git(File(ours, path), "config", "--get", key, check = false), "$path $key")
            }
            git(File(ours, path), "fsck", "--no-dangling")
            // Each is partial: some file's contents are left on the server until wanted.
            assertTrue(git(File(ours, path), "rev-list", "--objects", "--all", "--missing=print").lines().any { it.startsWith("?") } ||
                git(File(theirs, path), "rev-list", "--objects", "--all", "--missing=print").lines().none { it.startsWith("?") }, path)
        }
    }

    @Test
    fun kgit_updates_what_git_initialised() = run {
        git(directory, "clone", "-q", superUrl, "theirs")
        val theirs = File(directory, "theirs")
        git(theirs, "submodule", "init")
        val repository = Repository.open(theirs.path, storage, network = served.network())
        val updated = repository.submodules.update(options = SubmoduleUpdateOptions(init = true, recursive = true))
        assertEquals(listOf("deps/nested", "deps/nested/sub", "libs/sub"), updated.map { it.path })
        assertEquals(status(theirs), repository.submodules.list().map { it.toString() })
        assertTrue(git(theirs, "submodule", "status", "--recursive").lines().all { it.startsWith(" ") })
        for (path in listOf("libs/sub", "deps/nested", "deps/nested/sub")) git(File(theirs, path), "fsck", "--strict", "--no-dangling")
        // And git carries on: brings one back after kgit took it out of use, and kgit one git took out.
        repository.submodules.deinit(listOf("libs/sub"))
        git(theirs, "submodule", "update", "--init", "libs/sub")
        git(theirs, "submodule", "deinit", "-q", "deps/nested")
        repository.submodules.update(listOf("deps/nested"), SubmoduleUpdateOptions(init = true))
        assertTrue(status(theirs).all { it.startsWith(" ") }, status(theirs).toString())
        repository.close()
    }

    @Test
    fun deinit_as_git_does() = run {
        Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true)).let { repository ->
            repository.submodules.deinit(listOf("libs/sub"))
            repository.close()
        }
        git(directory, "clone", "-q", "--recurse-submodules", superUrl, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")
        git(theirs, "submodule", "deinit", "-q", "libs/sub")
        assertEquals(submoduleConfig(theirs), submoduleConfig(ours))
        assertEquals(status(theirs), status(ours))
        assertEquals(File(theirs, "libs/sub").list()!!.toList(), File(ours, "libs/sub").list()!!.toList())
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
    }

    @Test
    fun add_as_git_does() = run {
        val historyUrl = served.url("git", "history.git")
        Repository.clone(historyUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true)).let { repository ->
            repository.submodules.add("../sub.git", "vendor/sub")
            repository.close()
        }
        git(directory, "clone", "-q", historyUrl, "theirs")
        val ours = File(directory, "ours")
        val theirs = File(directory, "theirs")
        git(theirs, "submodule", "add", "-q", "../sub.git", "vendor/sub")
        assertEquals(File(theirs, ".gitmodules").readText(), File(ours, ".gitmodules").readText())
        assertEquals(submoduleConfig(theirs), submoduleConfig(ours))
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
        assertEquals(File(theirs, "vendor/sub/.git").readText(), File(ours, "vendor/sub/.git").readText())
        assertEquals(git(File(theirs, "vendor/sub"), "config", "core.worktree"), git(File(ours, "vendor/sub"), "config", "core.worktree"))
        assertEquals(git(File(theirs, "vendor/sub"), "symbolic-ref", "HEAD"), git(File(ours, "vendor/sub"), "symbolic-ref", "HEAD"))
        assertEquals(status(theirs), status(ours))
        git(File(ours, "vendor/sub"), "fsck", "--strict", "--no-dangling")
        // A commit of kgit's addition is one git reads back as its own.
        git(ours, "commit", "-q", "-m", "Add a library")
        assertEquals(status(theirs), status(ours))
    }

    @Test
    fun status_and_differences_as_git_shows_them() = run {
        val repository = Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        val ours = File(directory, "ours")
        val sub = File(ours, "libs/sub")
        suspend fun same() {
            val porcelain = repository.index.status().files.joinToString("\n") { "${it.staged.letter}${it.unstaged.letter} ${it.path}".replace('.', ' ') }
            assertEquals(git(ours, "status", "--porcelain").lines().filter { !it.startsWith("??") }.joinToString("\n"), porcelain)
            // git's porcelain v2 says what changed inside: S, then C for new commits, M for modified, U for untracked.
            val v2 = git(ours, "status", "--porcelain=v2").lines().filter { it.startsWith("1 ") || it.startsWith("2 ") }.map { it.split(' ')[2] }
            val mine = repository.index.status().files.map { file ->
                file.submodule.let { "S${if (it?.newCommits == true) 'C' else '.'}${if (it?.modifiedContent == true) 'M' else '.'}${if (it?.untrackedContent == true) 'U' else '.'}" }
            }
            assertEquals(v2, mine)
            assertEquals(git(ours, "diff").let { if (it.isEmpty()) it else "$it\n" }, repository.differences.patch(repository.differences.unstaged()))
        }
        File(sub, "untracked.txt").writeText("new\n")
        same()
        File(sub, "lib.txt").writeText("changed\n")
        same()
        git(sub, "checkout", "-q", "HEAD~1", "--", ".")
        git(sub, "checkout", "-q", "HEAD~1")
        same()
        File(sub, "untracked.txt").delete()
        same()
        // Ignored as .gitmodules says, as git ignores it.
        File(sub, "lib.txt").writeText("changed again\n")
        git(ours, "config", "submodule.libs/sub.ignore", "dirty")
        same()
        git(ours, "config", "submodule.libs/sub.ignore", "all")
        same()
        repository.close()
    }

    @Test
    fun a_conflict_as_git_lists_it() = run {
        Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true)).close()
        val ours = File(directory, "ours")
        val sub = File(ours, "libs/sub")
        // The library's first commit had another commit made after it, which a branch of the repository records.
        git(sub, "checkout", "-q", "HEAD~1")
        git(sub, "commit", "-q", "--allow-empty", "-m", "Elsewhere")
        val elsewhere = git(sub, "rev-parse", "HEAD")
        git(ours, "checkout", "-q", "-b", "other", "HEAD~1")
        git(ours, "update-index", "--cacheinfo", "160000,$elsewhere,libs/sub")
        git(ours, "commit", "-q", "-m", "Another library")
        git(ours, "checkout", "-q", "main")
        git(ours, "merge", "-q", "other", check = false)
        val repository = Repository.open(ours.path, storage)
        val listed = repository.submodules.list()
        assertEquals(status(ours), listed.map { it.toString() })
        assertEquals(SubmoduleState.Conflicted, listed.first { it.path == "libs/sub" }.state)
        assertEquals(listOf("libs/sub"), repository.index.status().conflicted)
        val refused = assertFailsWith<GitException> { repository.submodules.update(listOf("libs/sub")) }
        assertEquals(GitFailure.Refused, refused.failure)
        repository.close()
    }

    @Test
    fun an_update_command_in_gitmodules_is_refused_as_git_refuses_it() = run {
        val repository = Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true))
        val ours = File(directory, "ours")
        File(ours, ".gitmodules").writeText("[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ../sub.git\n\tupdate = !touch owned\n")
        val before = File(ours, ".git/config").readText()
        assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.submodules.init() }.failure)
        assertEquals(before, File(ours, ".git/config").readText())
        assertTrue(git(ours, "submodule", "init", check = false).contains("invalid value"))
        assertTrue(!File(ours, "owned").exists())
        // A mode that is not a command is copied as git copies it, and carried out when updating.
        File(ours, ".gitmodules").writeText("[submodule \"libs/sub\"]\n\tpath = libs/sub\n\turl = ../sub.git\n\tupdate = rebase\n")
        repository.submodules.init(listOf("libs/sub"))
        val ourConfig = submoduleConfig(ours)
        File(ours, ".git/config").writeText(before)
        git(ours, "submodule", "init", "libs/sub")
        assertEquals(submoduleConfig(ours), ourConfig)
        // Just cloned, it is checked out whatever its mode, as git does.
        assertEquals(listOf("libs/sub"), repository.submodules.update().map { it.path })
        repository.close()
    }

    @Test
    fun in_a_linked_worktree_where_git_keeps_them() = run {
        Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true)).close()
        val ours = File(directory, "ours")
        git(ours, "worktree", "add", "-q", "../linked")
        git(ours, "worktree", "add", "-q", "../theirs")
        val linked = File(directory, "linked")
        val repository = Repository.open(linked.path, storage, network = served.network())
        repository.submodules.update(listOf("libs/sub"), SubmoduleUpdateOptions(init = true))
        repository.close()
        git(File(directory, "theirs"), "submodule", "update", "-q", "--init", "deps/nested")
        // Each worktree keeps its own, in its own part of .git, as git 2.56 does.
        assertEquals("gitdir: ../../../ours/.git/worktrees/linked/modules/libs/sub\n", File(linked, "libs/sub/.git").readText())
        assertEquals("gitdir: ../../../ours/.git/worktrees/theirs/modules/nested\n", File(directory, "theirs/deps/nested/.git").readText())
        assertEquals(" ", status(linked).first { it.endsWith("libs/sub") }.take(1))
        git(File(linked, "libs/sub"), "fsck", "--strict", "--no-dangling")
        assertEquals("", git(linked, "status", "--porcelain"))
    }

    @Test
    fun through_a_symbolic_link_is_refused() = run {
        val repository = Repository.clone(superUrl, "$directory/ours", served.network(), storage, CloneOptions(checkout = true))
        val outside = File(directory, "outside").apply { mkdirs() }
        val libs = File(directory, "ours/libs")
        libs.deleteRecursively()
        Files.createSymbolicLink(libs.toPath(), outside.toPath())
        val refused = assertFailsWith<GitException> { repository.submodules.update(options = SubmoduleUpdateOptions(init = true)) }
        assertEquals(GitFailure.Refused, refused.failure, refused.message)
        assertEquals(emptyList(), outside.list()!!.toList())
        assertTrue(!File(directory, "ours/.git/modules").exists())
        repository.close()
    }

    @Test
    fun a_commit_the_submodule_has_not_fetched() = run {
        // Repositories of this test's own, which it moves on.
        val root = server.root
        val library = File(root, "lone-library.git")
        Repositories.git(root, "init", "-q", "--bare", "-b", "main", library.name)
        val first = Repositories.commit(library, "main", mapOf("a.txt" to "a\n".toByteArray()), "A")
        val app = File(root, "lone-app.git")
        Repositories.git(root, "init", "-q", "--bare", "-b", "main", app.name)
        val modules = "[submodule \"library\"]\n\tpath = library\n\turl = ../lone-library.git\n"
        Repositories.commit(app, "main", mapOf(".gitmodules" to modules.toByteArray()), "App", links = mapOf("library" to first))
        val repository = Repository.clone(served.url("git", app.name), "$directory/ours", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        // The library moves on, and the app records it; then a commit on no branch at all.
        val second = Repositories.commit(library, "main", mapOf("a.txt" to "b\n".toByteArray()), "B")
        Repositories.commit(app, "main", emptyMap(), "Newer library", links = mapOf("library" to second))
        repository.fetch()
        repository.checkout.switchTo(repository.resolve("origin/main").toString())
        val moved = repository.submodules.update()
        assertEquals(listOf(first), moved.map { it.before.toString() })
        assertEquals("b\n", File(directory, "ours/library/a.txt").readText())
        val loose = Repositories.commit(library, "elsewhere", mapOf("a.txt" to "c\n".toByteArray()), "C", parent = "main")
        Repositories.git(library, "update-ref", "refs/hidden/c", loose)
        Repositories.git(library, "update-ref", "-d", "refs/heads/elsewhere")
        Repositories.commit(app, "main", emptyMap(), "A library commit on no branch", links = mapOf("library" to loose))
        repository.fetch()
        repository.checkout.switchTo(repository.resolve("origin/main").toString())
        repository.submodules.update()
        assertEquals("c\n", File(directory, "ours/library/a.txt").readText())
        git(File(directory, "ours/library"), "fsck", "--strict", "--no-dangling")
        repository.close()
    }
}
