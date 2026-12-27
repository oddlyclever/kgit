package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.server.GitServer
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Signing against git signing the same things with the same SSH key: commits, tags, the commits merges, picks,
 * reverts, rebases and stashes make, and pushes, each byte for byte where git's are, and each accepted by git's own
 * verification. The signer here runs `ssh-keygen`, as an application's might reach its key; kgit itself runs nothing.
 * Ed25519 signatures are deterministic, so the same payload gives git and kgit the same signature.
 */
class SigningByGitTest {
    private val root = Files.createTempDirectory("kgit-signing").toRealPath().toFile()
    private val key = File(root, "key")
    private val allowed = File(root, "allowed_signers")
    private var server: GitServer? = null
    private val time = 1_700_000_000L
    private val person = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(time), 0)

    init {
        check(ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "signer", "-f", key.path).start().waitFor() == 0)
        allowed.writeText("committer@example.com ${File(key.path + ".pub").readText()}")
    }

    @AfterTest
    fun after() {
        server?.close()
        root.deleteRecursively()
    }

    private val signer = object : Signer {
        override suspend fun sign(request: SigningRequest): String {
            assertEquals(SignatureFormat.Ssh, request.format)
            val payload = File.createTempFile("payload", "", root).apply { writeBytes(request.payload) }
            val process = ProcessBuilder("ssh-keygen", "-Y", "sign", "-f", key.path, "-n", "git", payload.path).redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { said }
            return File(payload.path + ".sig").readText()
        }

        override suspend fun keyId(format: SignatureFormat, key: String?): String {
            val process = ProcessBuilder("ssh-keygen", "-l", "-f", this@SigningByGitTest.key.path).redirectErrorStream(true).start()
            return process.inputStream.bufferedReader().readText().split(' ')[1].also { process.waitFor() }
        }
    }

    private fun run(at: File, vararg arguments: String): Pair<Int, String> {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_EDITOR"] = "true"
            environment()["GIT_AUTHOR_NAME"] = person.name
            environment()["GIT_AUTHOR_EMAIL"] = person.email
            environment()["GIT_COMMITTER_NAME"] = person.name
            environment()["GIT_COMMITTER_EMAIL"] = person.email
            environment()["GIT_AUTHOR_DATE"] = "@$time +0000"
            environment()["GIT_COMMITTER_DATE"] = "@$time +0000"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output.trim()
    }

    private fun git(at: File, vararg arguments: String): String {
        val (code, output) = run(at, *arguments)
        check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun configure(at: File, sign: Boolean) {
        git(at, "config", "gpg.format", "ssh")
        git(at, "config", "user.signingkey", key.path)
        git(at, "config", "gpg.ssh.allowedSignersFile", allowed.path)
        git(at, "config", "user.name", person.name)
        git(at, "config", "user.email", person.email)
        if (sign) git(at, "config", "commit.gpgsign", "true")
    }

    /** A repository with main and topic diverged, unsigned, and then configured to sign. */
    private fun history(name: String, sign: Boolean): File {
        val at = File(root, name).also { it.mkdirs() }
        git(at, "init", "-q", "-b", "main")
        configure(at, sign = false)
        File(at, "a.txt").writeText("a\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "base")
        git(at, "checkout", "-q", "-b", "topic")
        File(at, "t.txt").writeText("t\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "on topic")
        git(at, "checkout", "-q", "main")
        File(at, "m.txt").writeText("m\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "on main")
        if (sign) git(at, "config", "commit.gpgsign", "true")
        return at
    }

    private suspend fun <T> kgit(at: File, block: suspend (Repository) -> T): T {
        val repository = Repository.open(at.path)
        repository.signer = signer
        repository.verifier = Verifier { signature ->
            val payload = File.createTempFile("verify", "", root).apply { writeBytes(signature.payload) }
            val sig = File(payload.path + ".sig").apply { writeText(signature.signature) }
            val process = ProcessBuilder("ssh-keygen", "-Y", "verify", "-f", allowed.path, "-I", person.email, "-n", "git", "-s", sig.path)
                .redirectInput(payload).redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText().trim()
            Verification(process.waitFor() == 0, person.email, said)
        }
        return try {
            block(repository)
        } finally {
            repository.close()
        }
    }

    private fun head(at: File) = git(at, "rev-parse", "HEAD")

    @Test
    fun a_signed_commit_is_gits_and_git_verifies_it() = runTest(timeout = 5.minutes) {
        val theirs = history("git", sign = false)
        val ours = history("kgit", sign = false)
        File(theirs, "s.txt").writeText("s\n")
        git(theirs, "add", "-A")
        git(theirs, "commit", "-q", "-S", "-m", "signed")
        File(ours, "s.txt").writeText("s\n")
        git(ours, "add", "-A")
        val made = kgit(ours) { it.commits.create("signed", person, person, sign = true) }
        assertEquals(head(theirs), made.id.toString())
        git(ours, "verify-commit", "HEAD")
        kgit(ours) { repository ->
            val signature = assertNotNull(repository.signatures.of(made.id))
            assertEquals(SignatureFormat.Ssh, signature.format)
            val raw = git(ours, "cat-file", "commit", "HEAD") + "\n"
            val withoutSignature = raw.lines().let { lines ->
                val start = lines.indexOfFirst { it.startsWith("gpgsig ") }
                val end = (start + 1 until lines.size).first { !lines[it].startsWith(" ") }
                (lines.subList(0, start) + lines.subList(end, lines.size)).joinToString("\n")
            }
            assertEquals(withoutSignature, signature.payload.decodeToString())
            assertTrue(repository.signatures.verify(made.id)!!.valid)
            // Unsigned commits have none.
            assertEquals(null, repository.signatures.of(repository.resolve("HEAD~1")))
        }
    }

    @Test
    fun the_configuration_signs_and_no_signer_refuses() = runTest(timeout = 5.minutes) {
        val theirs = history("git", sign = true)
        val ours = history("kgit", sign = true)
        File(theirs, "s.txt").writeText("s\n")
        git(theirs, "add", "-A")
        git(theirs, "commit", "-q", "-m", "by configuration")
        File(ours, "s.txt").writeText("s\n")
        git(ours, "add", "-A")
        val made = kgit(ours) { it.commits.create("by configuration", person, person) }
        assertEquals(head(theirs), made.id.toString())
        val repository = Repository.open(ours.path)
        File(ours, "u.txt").writeText("u\n")
        git(ours, "add", "-A")
        val refused = assertFailsWith<GitException> { repository.commits.create("no signer", person, person) }
        assertEquals(GitFailure.Refused, refused.failure)
        repository.close()
    }

    @Test
    fun signed_tags_are_gits_and_git_verifies_them() = runTest(timeout = 5.minutes) {
        val theirs = history("git", sign = false)
        val ours = history("kgit", sign = false)
        git(theirs, "tag", "-s", "v1", "-m", "release one")
        git(theirs, "config", "tag.gpgsign", "true")
        git(theirs, "tag", "-a", "v2", "-m", "release two")
        git(ours, "config", "tag.gpgsign", "true")
        kgit(ours) { repository ->
            val at = repository.resolve("HEAD")
            repository.tags.create("v1", at, "release one", person, sign = true)
            repository.tags.create("v2", at, "release two", person)
            for (tag in listOf("v1", "v2")) {
                assertEquals(git(theirs, "rev-parse", tag), git(ours, "rev-parse", tag))
                git(ours, "verify-tag", tag)
                assertTrue(repository.signatures.verify(repository.resolve(tag))!!.valid)
                val raw = git(ours, "cat-file", "tag", tag) + "\n"
                assertEquals(raw.substringBefore("-----BEGIN SSH SIGNATURE-----"), repository.signatures.of(repository.resolve(tag))!!.payload.decodeToString())
            }
            assertEquals(GitFailure.Refused, assertFailsWith<GitException> { repository.tags.create("v3", at, sign = true) }.failure)
        }
    }

    @Test
    fun merges_picks_reverts_rebases_and_stashes_sign_as_gits_do() = runTest(timeout = 5.minutes) {
        // Merge.
        val mergeTheirs = history("merge-git", sign = true)
        git(mergeTheirs, "merge", "-q", "--no-ff", "--no-edit", "topic")
        val mergeOurs = history("merge-kgit", sign = true)
        kgit(mergeOurs) { it.merges.merge("topic", MergeOptions(fastForward = FastForward.Never, committer = person)) }
        assertEquals(head(mergeTheirs), head(mergeOurs))
        git(mergeOurs, "verify-commit", "HEAD")

        // Cherry-pick and revert.
        val pickTheirs = history("pick-git", sign = true)
        git(pickTheirs, "cherry-pick", "topic")
        git(pickTheirs, "revert", "--no-edit", "HEAD")
        val pickOurs = history("pick-kgit", sign = true)
        kgit(pickOurs) {
            it.picks.cherryPick("topic", options = PickOptions(committer = person))
            it.picks.revert("HEAD", options = PickOptions(committer = person))
        }
        assertEquals(git(pickTheirs, "rev-parse", "HEAD~1"), git(pickOurs, "rev-parse", "HEAD~1"))
        assertEquals(head(pickTheirs), head(pickOurs))

        // Rebase.
        val rebaseTheirs = history("rebase-git", sign = true)
        git(rebaseTheirs, "checkout", "-q", "topic")
        git(rebaseTheirs, "rebase", "-q", "main")
        val rebaseOurs = history("rebase-kgit", sign = true)
        git(rebaseOurs, "checkout", "-q", "topic")
        kgit(rebaseOurs) { it.rebases.rebase("main", options = RebaseOptions(committer = person)) }
        assertEquals(head(rebaseTheirs), head(rebaseOurs))

        // Stash, which git signs or not by its own rule.
        val stashTheirs = history("stash-git", sign = true)
        File(stashTheirs, "a.txt").writeText("changed\n")
        git(stashTheirs, "stash", "-q")
        val stashOurs = history("stash-kgit", sign = true)
        File(stashOurs, "a.txt").writeText("changed\n")
        kgit(stashOurs) { it.stash.push(person = person) }
        assertEquals(git(stashTheirs, "rev-parse", "stash@{0}"), git(stashOurs, "rev-parse", "stash@{0}"))
    }

    /** A served copy that takes signed pushes, as git's receive-pack does with a nonce seed, recording what it saw. */
    private fun signingServer(server: GitServer, copy: String, nonce: Boolean): File {
        val bare = File(server.root, copy)
        if (nonce) git(bare, "config", "receive.certNonceSeed", "a seed")
        git(bare, "config", "gpg.format", "ssh")
        git(bare, "config", "gpg.ssh.allowedSignersFile", allowed.path)
        val seen = File(bare, "cert-seen")
        val hook = File(bare, "hooks/pre-receive")
        hook.parentFile.mkdirs()
        hook.writeText(
            "#!/bin/sh\n{ echo \"status=\$GIT_PUSH_CERT_STATUS nonce=\$GIT_PUSH_CERT_NONCE_STATUS\"; " +
                "[ -n \"\$GIT_PUSH_CERT\" ] && git cat-file blob \"\$GIT_PUSH_CERT\"; } > \"${seen.path}\"\nexit 0\n",
        )
        check(hook.setExecutable(true))
        return seen
    }

    private fun clone(server: GitServer, copy: String, name: String): File {
        val at = File(root, name)
        git(root, "clone", "-q", "${server.url}/git/$copy", at.path)
        configure(at, sign = false)
        File(at, "pushed.txt").writeText("pushed\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "to push")
        return at
    }

    @Test
    fun a_signed_push_sends_gits_certificate() = runTest(timeout = 5.minutes) {
        val served = GitServer().also { server = it }
        val network = Served(served.url).network()
        val ours = served.copy("history.git")
        val theirs = served.copy("history.git")
        val oursSeen = signingServer(served, ours, nonce = true)
        val theirsSeen = signingServer(served, theirs, nonce = true)
        git(clone(served, theirs, "git"), "push", "-q", "--signed", "origin", "main")
        val path = clone(served, ours, "kgit")
        val repository = Repository.open(path.path, diskStorage(), network = network)
        repository.signer = signer
        val result = repository.push(Push.branch("main"), signed = SignedPush.Always, person = person)
        repository.close()
        assertEquals(PushStatus.FastForward, result.references.single().status, "$result")
        val seen = oursSeen.readText()
        // Over HTTP the nonce comes from one request and is checked in the next, so git calls it SLOP when the second has
        // passed in between, for its own push as for this one.
        val good = setOf("status=G nonce=OK", "status=G nonce=SLOP")
        assertTrue(seen.lines().first() in good, seen)
        assertTrue(theirsSeen.readText().lines().first() in good, theirsSeen.readText())
        // The same certificate git sends, after the line about its status, but for the nonce, which the server makes afresh for each push.
        // The pusher's time is the push's own, so only its key id is compared.
        fun certificate(text: String) = text.substringBefore("-----BEGIN SSH SIGNATURE-----").lines().drop(1).filter { !it.startsWith("nonce ") }
            .joinToString("\n") { if (it.startsWith("pusher ")) it.split(' ').take(2).joinToString(" ") else it }
        assertEquals(certificate(theirsSeen.readText()).replace(theirs, ours), certificate(seen))
    }

    @Test
    fun a_server_without_certificates() = runTest(timeout = 5.minutes) {
        val served = GitServer().also { server = it }
        val network = Served(served.url).network()
        val copy = served.copy("history.git")
        signingServer(served, copy, nonce = false)
        val path = clone(served, copy, "kgit")
        val repository = Repository.open(path.path, diskStorage(), network = network)
        repository.signer = signer
        val before = git(File(served.root, copy), "rev-parse", "main")
        assertEquals(GitFailure.Unsupported, assertFailsWith<GitException> { repository.push(Push.branch("main"), signed = SignedPush.Always, person = person) }.failure)
        assertEquals(before, git(File(served.root, copy), "rev-parse", "main"))
        val result = repository.push(Push.branch("main"), signed = SignedPush.IfAsked, person = person)
        assertEquals(PushStatus.FastForward, result.references.single().status)
        repository.close()
    }
}
