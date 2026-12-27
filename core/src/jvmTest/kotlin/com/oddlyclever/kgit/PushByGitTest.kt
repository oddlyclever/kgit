package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Pushes
import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.internal.ByteSink
import com.oddlyclever.kgit.internal.toSend
import com.oddlyclever.kgit.internal.writePack
import com.oddlyclever.kgit.server.GitServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Pushing to git's own server, which checks every object it is sent and keeps each push with `git index-pack`, and what
 * git itself then says of the repository pushed from and the one pushed to.
 */
class PushByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val pushes = Pushes(served)
    private val directory = Files.createTempDirectory("kgit-pushes").toRealPath().toFile()
    private val storage = diskStorage()

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, input: ByteArray? = null): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
        }.start()
        if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun run(check: suspend (String) -> Unit) = runTest(timeout = 5.minutes) { check(directory.path + "/clone") }

    @Test
    fun branches_tags_and_a_hook_git_agrees_with() = run { path ->
        pushes.branchesAndTags(storage, path)
        git(File(path), "fsck", "--strict", "--no-dangling")
        // git sees the remote branches kgit moved where the server has them.
        git(File(path), "fetch", "--quiet", "origin")
        assertEquals("", git(File(path), "status", "--porcelain"))
    }

    @Test
    fun refused_unless_forced_git_agrees_with() = run { path ->
        pushes.refusedUnlessForced(storage, path)
        git(File(path), "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun partial_and_shallow_clones_git_agrees_with() = run { path ->
        pushes.partialAndShallow(storage, path)
        for (clone in File(path).listFiles()!!) git(clone, "fsck", "--strict", "--no-dangling")
    }

    @Test
    fun failures_git_agrees_with() = run { path ->
        pushes.failures(storage, path)
        git(File(path), "fsck", "--strict", "--no-dangling")
    }

    /** Into a repository with nothing, everything is sent, and the server holds what git says the branch leads to. */
    @Test
    fun into_an_empty_repository() = run { path ->
        val source = server.copy("history.git")
        val empty = server.copy("empty.git")
        Repository.clone("${server.url}/git/$source", path, served.network(), storage).close()
        git(File(path), "remote", "add", "empty", "${server.url}/git/$empty")
        val repository = Repository.open(path, storage, network = served.network())
        val sent = mutableListOf<Long>()
        val result = repository.push(Push.branch("main"), Push.tag("v1.0"), remote = "empty") { sent += it.objectsSent }
        assertEquals(listOf(PushStatus.Created, PushStatus.Created), result.references.map { it.status })
        val wanted = server.git(source, "rev-list", "--objects", "main", "v1.0").lines().filter(String::isNotBlank).size
        assertEquals(wanted.toLong(), sent.last())
        assertEquals(server.git(source, "rev-parse", "main"), server.git(empty, "rev-parse", "main"))
        assertEquals(server.git(source, "rev-parse", "v1.0"), server.git(empty, "rev-parse", "v1.0"))
        server.git(empty, "fsck", "--strict", "--no-dangling")
        repository.close()
    }

    /** The pack kgit writes is one `git index-pack --strict` takes, and only what was asked for is in it. */
    @Test
    fun deltas_git_takes() = run { path -> pushes.deltas(storage, path) }

    @Test
    fun index_pack_takes_the_pack() = run { path ->
        val repository = Repository.clone("${server.url}/git/history.git", path, served.network(), storage)
        val main = repository.resolve("main")
        val third = repository.resolve("v1.0")
        val items = toSend(repository.objects, listOf(main), listOf(third), emptySet())
        val ids = items.map { it.id }
        val expected = git(File(path), "rev-list", "--objects", "main", "^v1.0").lines().filter(String::isNotBlank).map { it.substringBefore(' ') }
        assertEquals(expected.toSet(), ids.map { it.toString() }.toSet())
        val bytes = ByteArrayOutputStream()
        writePack(repository.objects, items, ByteSink { data, from, to -> bytes.write(data, from, to - from) }, null)
        // Into a repository that has what the pack leaves out, as the server would.
        val target = File(directory, "indexed.git")
        git(directory, "init", "--quiet", "--bare", target.name)
        git(target, "fetch", "--quiet", File(server.root, "history.git").path, "refs/tags/v1.0:refs/tags/v1.0")
        val pack = git(target, "index-pack", "--stdin", "--strict", input = bytes.toByteArray()).trim().substringAfter('\t')
        val index = File(target, "objects/pack/pack-$pack.idx")
        assertEquals(ids.size, git(target, "show-index", input = index.readBytes()).lines().count(String::isNotBlank))
        git(target, "update-ref", "refs/heads/main", main.toString())
        git(target, "fsck", "--strict", "--no-dangling")
        repository.close()
    }
}
