package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Pushes
import com.oddlyclever.kgit.fixtures.Scenarios
import com.oddlyclever.kgit.fixtures.SubmoduleScenarios
import com.oddlyclever.kgit.internal.SshAddress
import com.oddlyclever.kgit.server.GitServer
import com.oddlyclever.kgit.server.SshServer
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Cloning, fetching and pushing over what SSH gives, a stream to git's own `git-upload-pack` and `git-receive-pack`: in
 * version 2 of the protocol and, from a server that takes no `GIT_PROTOCOL`, in version 0, with what git says of each.
 */
class SshByGitTest {
    private val directory = Files.createTempDirectory("kgit-ssh").toRealPath().toFile()
    private val server = GitServer()
    private val served = SshServer(server, directory)
    private val storage = diskStorage()
    private val modes = listOf("git", "old")
    private val person = Person("C. Committer", "committer@example.com", kotlin.time.Instant.fromEpochSeconds(1_700_000_000), 0)

    @AfterTest
    fun after() {
        try {
            // Whatever happened, each connection was closed, and its command ended.
            for (process in served.processes) assertTrue(process.waitFor(20, TimeUnit.SECONDS), "A command was left running")
        } finally {
            server.close()
            directory.deleteRecursively()
        }
    }

    private fun run(at: File, vararg arguments: String, environment: Map<String, String> = served.environment): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
            environment().putAll(environment)
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trimEnd()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (status, output) = run(at, *arguments)
        check(status == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun inEach(check: suspend (mode: String, path: String) -> Unit) = runTest(timeout = 5.minutes) {
        for (mode in modes) check(mode, "$directory/$mode")
    }

    /** git finds nothing wrong, and can fetch into it from the same address. */
    private fun gitAgrees(path: String) {
        git(File(path), "fsck", "--strict", "--no-dangling")
        git(File(path), "fetch", "--quiet", "origin")
        git(File(path), "fsck", "--no-dangling")
    }

    @Test
    fun whole() = inEach { mode, path ->
        Scenarios(served, mode).whole(storage, path).close()
        gitAgrees(path)
        assertEquals(mapOf("GIT_PROTOCOL" to "version=2"), served.asked.last().environment)
    }

    @Test
    fun partial() = inEach { mode, path ->
        Scenarios(served, mode).partial(storage, path).close()
        gitAgrees(path)
    }

    @Test
    fun fetching() = inEach { mode, path ->
        for (contents in listOf(Contents.All, Contents.WhenOpened)) {
            val (repository, copy) = Scenarios(served, mode).fetch(storage, "$path-$contents", contents)
            repository.close()
            gitAgrees("$path-$contents")
            assertEquals(server.git(copy, "rev-parse", "refs/heads/side"), git(File("$path-$contents"), "rev-parse", "origin/side"))
        }
    }

    @Test
    fun shallow() = inEach { mode, path ->
        Scenarios(served, mode).shallow(storage, path)
        for (clone in File(path).listFiles()!!) git(clone, "fsck", "--strict", "--no-dangling")
        Scenarios(served, mode).shallowFetch(storage, "$path-fetched").first.close()
        gitAgrees("$path-fetched")
    }

    @Test
    fun pruning_and_an_empty_repository() = inEach { mode, path ->
        Scenarios(served, mode).pruning(storage, "$path/pruned")
        gitAgrees("$path/pruned")
        Scenarios(served, mode).empty(storage, "$path/empty")
    }

    @Test
    fun cancelled() = inEach { mode, path -> Scenarios(served, mode).cancelled(storage, path) }

    @Test
    fun submodules() = inEach { mode, path ->
        val scenarios = SubmoduleScenarios(served, mode)
        scenarios.cloned(storage, "$path/cloned")
        for (at in listOf("cloned", "cloned/libs/sub", "cloned/deps/nested", "cloned/deps/nested/sub")) git(File("$path/$at"), "fsck", "--strict", "--no-dangling")
        assertTrue(git(File("$path/cloned"), "submodule", "status", "--recursive").lines().all { it.startsWith(" ") })
        scenarios.added(storage, "$path/added")
        // From git's other form, the relative addresses are resolved in it.
        val short = Repository.clone(served.short(mode, "super.git"), "$path/short", served.network(), storage, CloneOptions(checkout = true, submodules = true))
        assertEquals(listOf(served.short(mode, "nested.git"), served.short(mode, "sub.git")), short.submodules.list().map { it.configuredUrl })
        short.close()
        git(directory, "clone", "--quiet", "--recurse-submodules", served.short(mode, "super.git"), "$path/theirs")
        assertEquals(git(File("$path/theirs"), "config", "--get-regexp", "^submodule"), git(File("$path/short"), "config", "--get-regexp", "^submodule"))
    }

    @Test
    fun pushing() = runTest(timeout = 5.minutes) {
        val pushes = Pushes(served)
        pushes.branchesAndTags(storage, "$directory/branches")
        gitAgrees("$directory/branches")
        pushes.refusedUnlessForced(storage, "$directory/forced")
        pushes.partialAndShallow(storage, "$directory/cut")
        assertTrue(served.asked.filter { it.command.startsWith("git-receive-pack ") }.also { assertTrue(it.isNotEmpty()) }.all { it.environment.isEmpty() })
    }

    /** A clone with a commit to push, of a copy whose hooks record what the server was told. */
    private suspend fun ready(name: String, url: (String) -> String = { served.url("git", it) }, hooks: Map<String, String> = emptyMap()): Pair<File, Repository> {
        val bare = File(server.root, server.copy("history.git"))
        for ((hook, script) in hooks) File(bare, "hooks/$hook").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\n$script\n")
            check(setExecutable(true))
        }
        val repository = Repository.clone(url(bare.name), "$directory/$name", served.network(), storage, CloneOptions(checkout = true))
        File("$directory/$name/pushed.txt").writeText("pushed\n")
        repository.index.stage("pushed.txt")
        repository.commits.create("To push", person, person)
        return bare to repository
    }

    @Test
    fun atomic_with_options() = runTest(timeout = 5.minutes) {
        val refusing = "[ \"\$1\" = refs/heads/no ] && echo \"\$GIT_PUSH_OPTION_0\" >&2 && exit 1; exit 0"
        val (bare, repository) = ready("atomic", hooks = mapOf("update" to refusing, "pre-receive" to "echo \"\$GIT_PUSH_OPTION_COUNT \$GIT_PUSH_OPTION_0\" > options"))
        val before = server.git(bare.name, "for-each-ref")
        val result = repository.push(Push.branch("main"), Push("main", "refs/heads/no"), atomic = true, pushOptions = listOf("say this"))
        assertTrue(result.references.none { it.status == PushStatus.FastForward || it.status == PushStatus.Created }, "$result")
        assertEquals(before, server.git(bare.name, "for-each-ref"))
        assertEquals("1 say this", File(bare, "options").readText().trim())
        assertEquals(PushStatus.FastForward, repository.push(Push.branch("main")).references.single().status)
        assertEquals(repository.resolve("main").toString(), server.git(bare.name, "rev-parse", "main"))
        repository.close()
    }

    /** The server runs its last hook after it has said how the push went, and kgit, as git, waits for it. */
    @Test
    fun the_servers_last_hook_is_not_cut_short() = runTest(timeout = 5.minutes) {
        val (bare, repository) = ready("hook", hooks = mapOf("post-receive" to "sleep 1; echo told; echo done > after"))
        assertEquals(PushStatus.FastForward, repository.push().references.single().status)
        assertEquals("done", File(bare, "after").readText().trim())
        repository.close()
    }

    /** The certificate of a signed push names the server as git's own does, in either form of address. */
    @Test
    fun a_signed_push_names_the_server_as_git_does() = runTest(timeout = 5.minutes) {
        val armour = "-----BEGIN PGP SIGNATURE-----\n\nnone\n-----END PGP SIGNATURE-----\n"
        val signing = File(directory, "sign.sh").apply {
            writeText("#!/bin/sh\ncat > /dev/null\necho '[GNUPG:] SIG_CREATED ' >&2\ncat <<'END'\n${armour}END\n")
            check(setExecutable(true))
        }
        val hooks = mapOf("pre-receive" to "[ -n \"\$GIT_PUSH_CERT\" ] && git cat-file blob \"\$GIT_PUSH_CERT\" > cert")
        for ((name, url) in listOf<Pair<String, (String) -> String>>("long" to { served.url("git", it) }, "short" to { served.short("git", it) })) {
            val (bare, repository) = ready("signed-$name", url, hooks)
            server.git(bare.name, "config", "receive.certNonceSeed", "a seed")
            val at = File("$directory/signed-$name")
            git(at, "config", "gpg.program", signing.path)
            git(at, "push", "--quiet", "--signed", "origin", "main:theirs")
            fun pushee() = File(bare, "cert").readLines().single { it.startsWith("pushee ") }
            val theirs = pushee()
            repository.signer = Signer { armour }
            assertEquals(PushStatus.Created, repository.push(Push("main", "refs/heads/ours"), signed = SignedPush.Always, person = person).references.single().status)
            assertEquals(theirs, pushee(), name)
            repository.close()
        }
    }

    @Test
    fun a_repository_that_is_not_there() = inEach { mode, path ->
        val thrown = assertFailsWith<GitException> { Repository.clone(served.url(mode, "nothing.git"), path, served.network(), storage) }
        assertEquals(GitFailure.Refused, thrown.failure)
        assertContains(thrown.message!!, "does not appear to be a git repository")
        assertTrue(!File(path).exists())
    }

    /** What git gives `ssh` for each address, against what kgit gives its provider. */
    @Test
    fun addresses_are_read_as_git_reads_them() {
        val recorder = File(directory, "record.sh").apply {
            writeText("#!/bin/sh\nfor a in \"$@\"; do printf '%s\\n' \"\$a\"; done > '$directory/said'\nexit 1\n")
            check(setExecutable(true))
        }
        val environment = mapOf("GIT_SSH" to recorder.path, "GIT_SSH_VARIANT" to "ssh")
        fun gitSays(address: String): List<String>? {
            val said = File(directory, "said").apply { delete() }
            run(directory, "ls-remote", "--", address, environment = environment)
            return if (said.exists()) said.readLines().dropWhile { it == "-o" || it == "SendEnv=GIT_PROTOCOL" } else null
        }
        fun kgitSays(address: String): List<String> = SshAddress.parse(address).run {
            listOfNotNull("-p".takeIf { port != null }, port?.toString(), user?.let { "$it@$host" } ?: host, "git-upload-pack ${SshAddress.quoted(path)}")
        }
        for (address in listOf(
            "git@example.com:acme/notes.git", "example.com:acme/notes.git", "host:/abs/notes.git", "host:~/notes.git", "host:/~/notes.git", "host:/~bob/notes.git",
            "host:a b's!.git", "host:a%20b", "host:a:b/c", "ssh://git@host/acme/notes.git", "ssh://git@host:2222/acme/notes.git", "ssh://host/~bob/notes.git",
            "ssh://host/a%20b%2Fc", "ssh://us%65r@host/a", "ssh://host/a%zz%4", "ssh://host:/a", "ssh://host/", "git+ssh://host/a", "ssh+git://host/a", "ssh://[::1]/a", "ssh://[::1]:22/a",
            "ssh://git@[::1]:22/a", "ssh://[git@::1]:22/a", "ssh://git@::1/a", "[::1]:a", "git@[::1]:a", "[git@::1]:a", "[host:2222]:a", "[git@host:2222]:a", "[host]:a",
            "git@[host:2222]:a", "a@b@host:x", "ssh://a@b@host/x", "ssh://host/-a", "ssh://host/a?x=1#y", "ssh://host//a", "ssh://host/a/", "h:a",
        )) {
            assertTrue(SshAddress.isOne(address), address)
            assertEquals(gitSays(address), kgitSays(address), address)
        }
        // What git blocks before it runs anything, kgit refuses too.
        for (address in listOf("-oProxyCommand=x:a", "ssh://-oProxyCommand=x/a", "ssh://-x@host/a", "-x@host:a", "host:-a")) {
            assertEquals(null, gitSays(address), address)
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { kgitSays(address) }.failure, address)
        }
    }
}
