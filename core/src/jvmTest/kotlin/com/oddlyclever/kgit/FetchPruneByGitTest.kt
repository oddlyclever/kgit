package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Scenarios
import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Pruning and tags in a fetch, against git fetching into a copy of the same clone from the same server with the same
 * options: the same references afterwards, and the same reflog lines for each, but for who and when.
 */
class FetchPruneByGitTest {
    private val server = GitServer()
    private val served = Served(server.url)
    private val directory = Files.createTempDirectory("kgit-prune").toRealPath().toFile()

    @AfterTest
    fun after() {
        server.close()
        directory.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String): String = run(at, *arguments).let { (code, output) ->
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        output
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_COMMITTER_NAME"] = "C. Committer"
            environment()["GIT_COMMITTER_EMAIL"] = "committer@example.com"
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output
    }

    private val person = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_800_000_000), 0)

    /** What the references are, and each reflog line under `refs` but for who and when. */
    private fun state(at: File): String = buildString {
        appendLine(git(at, "for-each-ref", "--format=%(refname) %(objectname) %(symref)").trim())
        val logs = File(at, ".git/logs/refs")
        logs.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
            for (line in file.readLines()) appendLine("${file.relativeTo(logs)} ${line.substring(0, 81)} ${line.substringAfter('\t')}")
        }
    }

    /**
     * A clone made before the server deleted `fresh` and `v2.0`, rewrote `side` and moved `light`, and a copy of it for
     * git; then the setup each needs before fetching.
     */
    private suspend fun twins(name: String, setup: (File) -> Unit, inner: Boolean): Pair<File, File> {
        val copy = served.copy("history.git")
        val ours = File(directory, "$name-kgit")
        Repository.clone(served.url("git", copy), ours.path, served.network(), diskStorage()).close()
        served.change(copy, 1)
        Repository.open(ours.path, network = served.network()).let { it.fetch(person = person); it.close() }
        served.change(copy, 2)
        served.change(copy, 3)
        if (inner) served.change(copy, 4)
        val theirs = File(directory, "$name-git")
        ours.copyRecursively(theirs)
        setup(ours)
        setup(theirs)
        return ours to theirs
    }

    /** [inner] adds `fresh/inner`, which only a fetch that prunes `fresh` first can make. */
    private fun compare(name: String, gitArguments: List<String>, setup: (File) -> Unit = {}, inner: Boolean = false, fetch: suspend (Repository) -> Unit) = runTest(timeout = 5.minutes) {
        val (ours, theirs) = twins(name, setup, inner)
        val repository = Repository.open(ours.path, network = served.network())
        try {
            fetch(repository)
        } finally {
            repository.close()
        }
        // git's fetch ends with 1 when it rejects a tag, as kgit reports it rather than failing.
        val (code, output) = run(theirs, "fetch", *gitArguments.toTypedArray(), "origin")
        check(code == 0 || "would clobber existing tag" in output) { output }
        assertEquals(state(theirs), state(ours), name)
    }

    @Test
    fun aPlainFetchPrunesNothing() = compare("plain", emptyList()) { it.fetch(person = person) }

    @Test
    fun pruning() = compare("prune", listOf("--prune"), inner = true) { it.fetch(prune = true, person = person) }

    @Test
    fun pruningTags() = compare("prune-tags", listOf("--prune", "--prune-tags"), inner = true) { it.fetch(prune = true, pruneTags = true, person = person) }

    @Test
    fun tagsWithoutPruning() = compare("tags-only", listOf("--prune-tags")) { it.fetch(pruneTags = true, person = person) }

    @Test
    fun forcingTags() = compare("force", listOf("--force", "--tags")) { it.fetch(tags = true, force = true, person = person) }

    @Test
    fun theRemotesSettingComesFirst() = compare(
        "remote-setting",
        emptyList(),
        setup = { git(it, "config", "remote.origin.prune", "true"); git(it, "config", "fetch.prune", "false") },
    ) { it.fetch(person = person) }

    @Test
    fun theRepositorysSettingWhenTheRemoteHasNone() = compare(
        "fetch-setting",
        emptyList(),
        setup = { git(it, "config", "fetch.prune", "true"); git(it, "config", "fetch.pruneTags", "true") },
    ) { it.fetch(person = person) }

    @Test
    fun theOptionOverridesTheSettings() = compare(
        "no-prune",
        listOf("--no-prune"),
        setup = { git(it, "config", "fetch.prune", "true") },
    ) { it.fetch(prune = false, person = person) }

    @Test
    fun aClashingBranchIsRefusedAloneAndTheRestUpdated() = runTest(timeout = 5.minutes) {
        // Without pruning, `fresh` is still here, so `fresh/inner` cannot be made: git refuses that one and updates the rest.
        val (ours, theirs) = twins("clash", {}, inner = true)
        val repository = Repository.open(ours.path, network = served.network())
        val result = try {
            repository.fetch(person = person)
        } finally {
            repository.close()
        }
        val (code, output) = run(theirs, "fetch", "origin")
        check(code == 1 && "unable to update local ref" in output) { output }
        assertEquals(state(theirs), state(ours))
        val refused = result.updates.single { it.name == "refs/remotes/origin/fresh/inner" }
        assertEquals(UpdateKind.Refused, refused.kind)
        assertEquals("unable to update local ref", refused.reason)
    }

    @Test
    fun theScenarioOnTheTestServer() = runTest(timeout = 5.minutes) {
        Scenarios(served).pruning(diskStorage(), File(directory, "scenario").path)
    }
}
