package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Scenarios
import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Cloning and fetching against git's own server, with what git itself says of the result: `git fsck` finds nothing
 * wrong, and git can fetch into each clone.
 */
class ServedByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val scenarios = Scenarios(served)
    private val older = Scenarios(served, "old")
    private val directory = Files.createTempDirectory("kgit-clones").toRealPath().toFile()
    private val storage = diskStorage()

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, input: File? = null): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            if (input != null) redirectInput(input)
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    /** git finds nothing wrong, and can fetch into it, from a server that has moved on meanwhile. */
    private fun gitAgrees(path: File) {
        git(path, "fsck", "--strict", "--no-dangling")
        git(path, "fetch", "--quiet", "origin")
        git(path, "fsck", "--no-dangling")
    }

    private fun run(check: suspend (String) -> Unit) = runTest(timeout = 5.minutes) { check(directory.path + "/clone") }

    @Test
    fun a_whole_clone_git_agrees_with() = run { path ->
        scenarios.whole(storage, path)
        gitAgrees(File(path))
        assertEquals("", git(File(path), "status", "--porcelain").lines().filter { !it.startsWith(" D") && !it.startsWith("D ") && it.isNotBlank() }.joinToString("\n"))
    }

    /** Each pack received has a reverse index, the same bytes `git index-pack --rev-index` writes for it. */
    private fun reverseIndexesAsGitWrites(path: File) {
        val packs = File(path, ".git/objects/pack").listFiles { f -> f.name.endsWith(".pack") }!!.toList()
        assertTrue(packs.isNotEmpty())
        for (pack in packs) {
            val ours = File(pack.path.removeSuffix(".pack") + ".rev")
            assertTrue(ours.exists(), "${ours.name} was not written")
            val copy = File(directory, "copy-${pack.name}").also { pack.copyTo(it, overwrite = true) }
            git(directory, "index-pack", "--rev-index", copy.path)
            assertContentEquals(File(copy.path.removeSuffix(".pack") + ".rev").readBytes(), ours.readBytes(), pack.name)
        }
        git(path, "verify-pack", *packs.map { it.path.removeSuffix(".pack") + ".idx" }.toTypedArray())
    }

    @Test
    fun received_packs_have_reverse_indexes_git_writes() = run { path ->
        scenarios.whole(storage, path).close()
        reverseIndexesAsGitWrites(File(path))
        val (fetched, _) = scenarios.fetch(storage, "$path-fetched", Contents.All)
        fetched.close()
        reverseIndexesAsGitWrites(File("$path-fetched"))
    }

    @Test
    fun a_single_branch_clone_git_agrees_with() = run { path ->
        scenarios.singleBranch(storage, path)
        gitAgrees(File(path))
    }

    @Test
    fun a_partial_clone_git_agrees_with() = run { path ->
        scenarios.partial(storage, path)
        gitAgrees(File(path))
        // git, too, fetches what the partial clone left out, as it is read.
        assertEquals("echo hi\n", git(File(path), "show", "HEAD:run.sh"))
        git(File(path), "fsck", "--no-dangling")
    }

    @Test
    fun housekeeping_in_a_partial_clone_git_agrees_with() = run { path ->
        scenarios.partialHousekeeping(storage, path)
        gitAgrees(File(path))
    }

    @Test
    fun fetching_git_agrees_with() = run { path ->
        for (contents in listOf(Contents.All, Contents.WhenOpened)) {
            val (_, copy) = scenarios.fetch(storage, "$path-$contents", contents)
            gitAgrees(File("$path-$contents"))
            assertEquals(server.git(copy, "rev-parse", "refs/heads/side"), git(File("$path-$contents"), "rev-parse", "origin/side").trim())
        }
    }

    @Test
    fun shallow_clones_git_agrees_with() = run { path ->
        scenarios.shallow(storage, path)
        for (clone in File(path).listFiles()!!) {
            git(clone, "fsck", "--strict", "--no-dangling")
            // git deepens what kgit cut.
            git(clone, "fetch", "--quiet", "--deepen=1", "origin")
            git(clone, "fsck", "--no-dangling")
        }
    }

    @Test
    fun fetching_into_a_shallow_clone_git_agrees_with() = run { path ->
        scenarios.shallowFetch(storage, path)
        gitAgrees(File(path))
    }

    @Test
    fun git_and_kgit_each_fetch_into_the_others_shallow_clone() = run { path ->
        val copy = server.copy("history.git")
        val url = "${server.url}/git/$copy"

        // kgit's shallow clone, which git fetches into and deepens, and kgit reads again afterwards.
        val ours = File("$path/kgit")
        Repository.clone(url, ours.path, served.network(), storage, CloneOptions(depth = Depth.Commits(1))).close()
        served.change(copy, 1)
        git(ours, "fetch", "--quiet", "origin")
        git(ours, "fetch", "--quiet", "--deepen=1", "origin")
        git(ours, "fsck", "--strict", "--no-dangling")
        sameHistory(ours)

        // git's shallow clone, which kgit fetches into and deepens, and git checks afterwards.
        val theirs = File("$path/git")
        git(File(path), "clone", "--quiet", "--no-checkout", "--depth=1", "--no-single-branch", url, theirs.name)
        served.change(copy, 2)
        val repository = Repository.open(theirs.path, storage, network = served.network())
        assertTrue(repository.fetch().updates.isNotEmpty())
        repository.deepen(1)
        repository.close()
        git(theirs, "fsck", "--strict", "--no-dangling")
        git(theirs, "fetch", "--quiet", "origin")
        sameHistory(theirs)
    }

    /** kgit finds the same commits as git from every reference, and git's record of where history stops is kgit's. */
    private suspend fun sameHistory(at: File) {
        val repository = Repository.open(at.path, storage)
        val commits = HashSet<String>()
        for (reference in repository.references.all().filter { it.symbolicTarget == null }) {
            repository.history.from(repository.objects.commit(reference.id).id).collect { commits += it.id.toString() }
        }
        assertEquals(git(at, "rev-list", "--all").lines().filter(String::isNotBlank).toSet(), commits)
        assertTrue(repository.isShallow())
        repository.close()
    }

    @Test
    fun a_clone_checked_out_git_agrees_with() = run { path ->
        scenarios.checkedOut(storage, path)
        for (name in listOf("out", "whole")) {
            val at = File("$path/$name")
            assertEquals("", git(at, "status", "--porcelain"))
            git(at, "fsck", "--no-dangling")
        }
    }

    @Test
    fun credentials_go_only_where_they_were_given() = run { path ->
        scenarios.credentials(storage, path)
        gitAgrees(File(path).also { git(it, "remote", "set-url", "origin", server.url("git", "history.git")) })
        scenarios.redirected(storage, "$path-redirected")
        assertTrue(server.seen.isNotEmpty())
        assertTrue(server.seen.none { it }, "credentials were sent after a redirect to another host")
    }

    @Test
    fun what_is_refused() = run { path -> scenarios.refusals(storage, path) }

    @Test
    fun version_0_clones_and_fetches_git_agrees_with() = run { path ->
        older.whole(storage, "$path/whole")
        gitAgrees(File("$path/whole"))
        older.singleBranch(storage, "$path/single")
        gitAgrees(File("$path/single"))
        older.partial(storage, "$path/partial")
        gitAgrees(File("$path/partial"))
        older.shallow(storage, "$path/shallow")
        for (clone in File("$path/shallow").listFiles()!!) git(clone, "fsck", "--strict", "--no-dangling")
        older.shallowFetch(storage, "$path/shallow-fetch")
        gitAgrees(File("$path/shallow-fetch"))
        val (_, copy) = older.fetch(storage, "$path/fetch", Contents.All)
        gitAgrees(File("$path/fetch"))
        assertEquals(server.git(copy, "rev-parse", "refs/heads/side"), git(File("$path/fetch"), "rev-parse", "origin/side").trim())
        older.empty(storage, "$path/empty")
        // Every request to fetch was written in version 0, as the server could read no other.
        assertTrue(server.fetches.isNotEmpty())
        assertEquals(setOf("old 0"), server.fetches.toSet())
    }

    @Test
    fun version_0_fetches_only_what_is_new() = run { path ->
        val copy = server.copy("history.git")
        val at = File(path)
        Repository.clone("${server.url}/old/$copy", path, served.network(), storage).close()
        fun objects() = git(at, "rev-list", "--objects", "--all").lines().count(String::isNotBlank)
        val before = objects()
        served.change(copy, 1)
        Repository.open(path, storage, network = served.network()).let { it.fetch(); it.close() }
        // The pack the fetch brought holds what is new and nothing the repository had: the server was told what was here.
        val newest = File(at, ".git/objects/pack").listFiles { f -> f.name.endsWith(".idx") }!!.maxBy { it.lastModified() }
        val brought = git(at, "show-index", input = newest).lines().count(String::isNotBlank)
        assertEquals(objects() - before, brought)
        assertTrue(brought in 1 until before)
        gitAgrees(at)
    }

    @Test
    fun version_2_is_used_where_the_server_offers_it() = run { path ->
        scenarios.whole(storage, path)
        assertTrue(server.fetches.isNotEmpty())
        assertEquals(setOf("git 2"), server.fetches.toSet())
    }

    @Test
    fun an_empty_repository() = run { path -> scenarios.empty(storage, path) }

    @Test
    fun a_clone_begins_the_reflogs_git_clone_begins() = run { path ->
        scenarios.reflogs(storage, path)
        // git's clone of the same address, by the same person at the same time, writes the same reflogs.
        val ours = File("$path/named")
        val theirs = File("$path-git")
        val process = ProcessBuilder("git", "clone", "-q", "--no-checkout", server.url("git", "history.git"), theirs.path).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment()["GIT_COMMITTER_DATE"] = "1700000000 -0500"
        }.redirectErrorStream(true).start()
        process.inputStream.readBytes()
        assertEquals(0, process.waitFor())
        val logs = { at: File -> File(at, ".git/logs").walkTopDown().filter { it.isFile }.associate { it.relativeTo(at).path to it.readText() } }
        assertEquals(logs(theirs), logs(ours))
        git(ours, "reflog", "--format=%H %gs")
    }

    @Test
    fun cancelling() = run { path -> scenarios.cancelled(storage, path) }

    @Test
    fun in_memory_too() = runTest(timeout = 5.minutes) {
        val memory = MemoryStorage()
        scenarios.whole(memory, "/whole")
        scenarios.partial(memory, "/partial")
        scenarios.fetch(memory, "/fetched", Contents.WhenOpened)
    }

    private fun GitServer.url(mode: String, repository: String) = "$url/$mode/$repository"
}
