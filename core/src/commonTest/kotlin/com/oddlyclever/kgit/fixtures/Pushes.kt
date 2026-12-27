package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.Contents
import com.oddlyclever.kgit.Depth
import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Push
import com.oddlyclever.kgit.PushStatus
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * What pushing must do, against the test server, which takes pushes to its copies of a repository. Every target runs
 * these, as it runs [Scenarios]; the JVM's tests besides ask git about each repository pushed to.
 */
internal class Pushes(private val served: Served) {
    private val me = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(1_700_100_000))

    /** The references git has in [repository] on the server, by name. */
    private suspend fun serverHas(repository: String): Map<String, String> =
        served.answers(repository).filter { it.startsWith("ref ") }.associate { line -> line.removePrefix("ref ").split(' ').let { it[0] to it[1] } }

    /** Writes [file] in [repository]'s working tree at [path], stages it and commits it. */
    private suspend fun commit(repository: Repository, storage: WritableGitStorage, path: String, file: String, text: String): ObjectId {
        storage.create("$path/$file").apply { write(text.encodeToByteArray()); close() }
        repository.index.stage(file)
        return repository.commits.create("Change $file", author = me).id
    }

    private suspend fun assertFsck(repository: String) = assertEquals("ok", served.text("fsck/$repository"))

    /** Branches, a new branch, a tag and a deletion pushed at once, one of them refused by the server's hook. */
    suspend fun branchesAndTags(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        served.text("hook/$copy")
        val repository = Repository.clone(served.url("git", copy), path, served.network(), storage, CloneOptions(checkout = true))
        val commit = commit(repository, storage, path, "pushed.txt", "pushed\n")
        repository.branches.create("topic")
        repository.branches.create("refused-one")
        val tag = repository.tags.create("v3.0", commit, "Version 3.0", me).id
        val before = serverHas(copy)

        val sent = mutableListOf<Long>()
        val result = repository.push(
            Push.branch("main"),
            Push.branch("topic"),
            Push.tag("v3.0"),
            Push.branch("refused-one"),
            Push.delete("refs/heads/feature/x"),
            progress = { sent += it.objectsSent },
        )
        assertEquals(
            listOf(PushStatus.FastForward, PushStatus.Created, PushStatus.Created, PushStatus.RefusedByServer, PushStatus.Deleted),
            result.references.map { it.status },
            "$result",
        )
        assertFalse(result.isAccepted)
        assertContains(result.references[3].reason!!, "hook")
        assertEquals(before["refs/heads/main"], result.references[0].before.toString())
        // The commit, its tree, the new file, and the tag: nothing the server had.
        assertEquals(4L, sent.last())

        val after = serverHas(copy)
        assertEquals(commit.toString(), after["refs/heads/main"])
        assertEquals(commit.toString(), after["refs/heads/topic"])
        assertEquals(tag.toString(), after["refs/tags/v3.0"])
        assertNull(after["refs/heads/refused-one"])
        assertNull(after["refs/heads/feature/x"])
        assertFsck(copy)

        // The remote branches here follow what the server took, and only that.
        assertEquals(commit, repository.references.find("refs/remotes/origin/main")?.id)
        assertEquals(commit, repository.references.find("refs/remotes/origin/topic")?.id)
        assertNull(repository.references.find("refs/remotes/origin/feature/x"))
        assertNull(repository.references.find("refs/remotes/origin/refused-one"))

        // Again, nothing is sent.
        assertEquals(PushStatus.UpToDate, repository.push().references.single().status)
        assertEquals(PushStatus.NothingToDelete, repository.push(Push.delete("refs/heads/no-such")).references.single().status)
        repository.close()
    }

    /**
     * What would leave the server's commits behind is refused before sending: not here at all, or not followed by what
     * is pushed; forced, only while the server has what was last fetched; and a tag the server has moves only when forced.
     */
    suspend fun refusedUnlessForced(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        val repository = Repository.clone(served.url("git", copy), path, served.network(), storage, CloneOptions(checkout = true))
        val first = commit(repository, storage, path, "one.txt", "one\n")
        assertEquals(PushStatus.FastForward, repository.push().references.single().status)

        served.change(copy, 1)
        val serverMain = serverHas(copy).getValue("refs/heads/main")
        val mine = commit(repository, storage, path, "two.txt", "two\n")
        assertEquals(PushStatus.FetchFirst, repository.push().references.single().status)
        repository.fetch()
        assertEquals(PushStatus.NotFastForward, repository.push().references.single().status)
        assertEquals(serverMain, serverHas(copy)["refs/heads/main"])

        val stale = repository.push(Push.branch("main", force = true, expected = first)).references.single()
        assertEquals(PushStatus.Stale, stale.status, "$stale")
        assertEquals(serverMain, serverHas(copy)["refs/heads/main"])
        assertEquals(PushStatus.Forced, repository.push(Push.branch("main", force = true)).references.single().status)
        assertEquals(mine.toString(), serverHas(copy)["refs/heads/main"])
        assertEquals(mine, repository.references.find("refs/remotes/origin/main")?.id)

        // A tag the server has, moved here, stays where it is there unless forced.
        val v1 = repository.resolve("refs/tags/v1.0")
        repository.tags.create("v1.0", mine, "Moved", me, force = true)
        assertEquals(PushStatus.AlreadyExists, repository.push(Push.tag("v1.0")).references.single().status)
        assertEquals(PushStatus.Stale, repository.push(Push.tag("v1.0", force = true)).references.single().status)
        val moved = repository.push(Push.tag("v1.0", force = true, expected = v1)).references.single()
        assertEquals(PushStatus.Forced, moved.status, "$moved")
        assertEquals(repository.resolve("refs/tags/v1.0").toString(), serverHas(copy)["refs/tags/v1.0"])
        assertFsck(copy)
        repository.close()
    }

    /** A partial clone and a shallow clone each push what they made, and the server takes it. */
    suspend fun partialAndShallow(storage: WritableGitStorage, path: String) {
        for ((name, options) in listOf(
            "partial" to CloneOptions(contents = Contents.WhenOpened, checkout = true),
            "shallow" to CloneOptions(depth = Depth.Commits(1), checkout = true),
        )) {
            val copy = served.copy("history.git")
            val at = "$path/$name"
            val repository = Repository.clone(served.url("git", copy), at, served.network(), storage, options)
            val commit = commit(repository, storage, at, "$name.txt", "$name\n")
            val pushed = repository.push().references.single()
            assertEquals(PushStatus.FastForward, pushed.status, "$name: $pushed")
            assertEquals(commit.toString(), serverHas(copy)["refs/heads/main"])
            assertFsck(copy)
            repository.close()
        }
    }

    /** Credentials as fetching asks for them; and a failure or cancelling leaves the repository as it was. */
    suspend fun failures(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        val credentials = mapOf("localhost" to GitCredentials("user", "secret"))
        val repository = Repository.clone(served.url("auth", copy), path, served.network(credentials), storage, CloneOptions(checkout = true))
        val commit = commit(repository, storage, path, "secret.txt", "kept\n")
        val before = repository.references.all()
        val serverBefore = serverHas(copy)

        assertEquals(GitFailure.Credentials, assertFailsWith<GitException> { repository.push(network = served.network()) }.failure)
        val nowhere = GitNetwork(served.client, proxy = { "http://localhost:9/nowhere" })
        assertEquals(GitFailure.Network, assertFailsWith<GitException> { repository.push(network = nowhere) }.failure)
        coroutineScope {
            val cancelled = async { repository.push(network = served.network(credentials)) { throw CancellationException("stopped") } }
            assertFailsWith<CancellationException> { cancelled.await() }
        }
        assertEquals(before, repository.references.all())
        assertEquals(serverBefore, serverHas(copy))

        val asked = mutableListOf<String>()
        assertTrue(repository.push(network = served.network(credentials, asked)).isAccepted)
        assertEquals(listOf("localhost"), asked)
        assertEquals(commit.toString(), serverHas(copy)["refs/heads/main"])
        assertFsck(copy)
        repository.close()
    }

    /**
     * An edit to a large file sends a delta of the server's copy, in a thin pack, and the whole file to a server that
     * takes no thin packs; git takes both.
     */
    suspend fun deltas(storage: WritableGitStorage, path: String) {
        suspend fun bytesPushed(mode: String, at: String): Pair<Long, Long> {
            val random = kotlin.random.Random(11)
            val lines = MutableList(1500) { (0 until 40).joinToString("") { random.nextInt(16).toString(16) } }
            val copy = served.copy("history.git")
            val repository = Repository.clone(served.url(mode, copy), at, served.network(), storage, CloneOptions(checkout = true))
            fun pushed(result: com.oddlyclever.kgit.PushResult) = assertEquals(PushStatus.FastForward, result.references.single().status, "$result")
            var bytes = 0L
            commit(repository, storage, at, "large.txt", lines.joinToString("\n"))
            pushed(repository.push(progress = { bytes = it.bytesSent }))
            val whole = bytes
            lines[700] = "changed"
            storage.remove("$at/large.txt")
            commit(repository, storage, at, "large.txt", lines.joinToString("\n"))
            pushed(repository.push(progress = { bytes = it.bytesSent }))
            assertFsck(copy)
            assertEquals(repository.resolve("main").toString(), serverHas(copy)["refs/heads/main"])
            repository.close()
            return whole to bytes
        }
        val (whole, edit) = bytesPushed("git", path)
        assertTrue(whole > 30_000, "the file is sent whole the first time: $whole bytes")
        assertTrue(edit < 2_000, "an edit sends a delta of the server's copy: $edit bytes")
        val (_, unthin) = bytesPushed("nothin", "$path-unthin")
        assertTrue(unthin > 30_000, "without thin packs, the file is sent whole again: $unthin bytes")
        println("Pushed a large file in $whole bytes, an edit to it in $edit, and the edit to a server without thin packs in $unthin")
    }
}
