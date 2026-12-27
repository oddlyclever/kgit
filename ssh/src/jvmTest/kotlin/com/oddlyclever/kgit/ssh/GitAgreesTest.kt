package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Push
import com.oddlyclever.kgit.Repository
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/** git finds nothing wrong with a clone on disk, nor with what was pushed to the server's repository. */
class GitAgreesTest {
    @Test
    fun with_a_clone_and_a_push() = runTest(timeout = 2.minutes) {
        // On Windows the server, and its repositories, are on another computer.
        val server = testServer()?.takeIf { File(it.repositories).isDirectory } ?: return@runTest
        val directory = Files.createTempDirectory("kgit").toRealPath().toFile()
        try {
            val ssh = InstalledSsh(null, listOf("-F", server.settings), desktop())
            for (host in listOf("known", "old")) {
                val at = File(directory, host)
                val repository = Repository.clone("$host:${server.repositories}/notes.git", at.path, network(ssh), options = CloneOptions(checkout = true))
                File(at, "more.txt").writeText("more\n")
                repository.index.stage("more.txt")
                val person = Person("C. Committer", "committer@example.com", Instant.fromEpochSeconds(1_700_000_000), 0)
                val commit = repository.commits.create("More", person, person).id
                repository.push(Push("main", "refs/heads/checked-$host"))
                repository.close()
                git(at, "fsck", "--strict", "--no-dangling")
                val bare = File(server.repositories, "notes.git")
                assertEquals(commit.toString(), git(bare, "rev-parse", "refs/heads/checked-$host"))
                git(bare, "fsck", "--strict", "--no-dangling")
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
