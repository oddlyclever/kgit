package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.ConflictKind
import com.oddlyclever.kgit.MergeOptions
import com.oddlyclever.kgit.MergeResult
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * What pulling must do, against the test server, whose copies of a repository move on as [Served.change] asks. Every
 * target runs these, as it runs [Scenarios]; the JVM's tests besides compare each pull with git's.
 */
internal class Pulls(private val served: Served) {
    private val me = Person("A. Author", "author@example.com", Instant.fromEpochSeconds(1_700_100_000))
    private val options = MergeOptions(committer = me)

    private suspend fun read(storage: WritableGitStorage, path: String): String? =
        storage.open(path)?.let { file -> file.read(0, file.size.toInt()).decodeToString().also { file.close() } }

    /** Nothing new, then the server's branch moved forward, then both moved: up to date, a fast-forward, a merge commit. */
    suspend fun forwardAndMerged(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        val url = served.url("git", copy)
        val repository = Repository.clone(url, "$path/forward", served.network(), storage, CloneOptions(checkout = true))
        assertIs<MergeResult.UpToDate>(repository.pull(options = options).merge)
        served.change(copy, 1)
        val forward = repository.pull(options = options)
        assertIs<MergeResult.FastForwarded>(forward.merge)
        assertEquals("new\n", read(storage, "$path/forward/new.txt"))
        assertEquals(repository.resolve("origin/main"), repository.resolve("main"))
        repository.close()

        val second = served.copy("history.git")
        val diverging = Repository.clone(served.url("git", second), "$path/merged", served.network(), storage, CloneOptions(checkout = true))
        storage.create("$path/merged/mine.txt").apply { write("mine\n".encodeToByteArray()); close() }
        diverging.index.stage("mine.txt")
        val mine = diverging.commits.create("Mine", author = me).id
        served.change(second, 1)
        val merged = diverging.pull(options = options).merge
        assertIs<MergeResult.Merged>(merged)
        assertEquals(listOf(mine, diverging.resolve("origin/main")), merged.commit.parents)
        assertEquals("Merge branch 'main' of ${served.url("git", second).removeSuffix(".git")}\n", merged.commit.message)
        assertEquals("new\n", read(storage, "$path/merged/new.txt"))
        assertEquals("mine\n", read(storage, "$path/merged/mine.txt"))
        assertEquals(true, diverging.index.status().isClean)
        diverging.close()
    }

    /** Both added the same file differently: the pull stops with the conflict, and is abandoned. */
    suspend fun conflicted(storage: WritableGitStorage, path: String) {
        val copy = served.copy("history.git")
        val repository = Repository.clone(served.url("git", copy), path, served.network(), storage, CloneOptions(checkout = true))
        storage.create("$path/new.txt").apply { write("mine\n".encodeToByteArray()); close() }
        repository.index.stage("new.txt")
        val mine = repository.commits.create("Mine", author = me).id
        served.change(copy, 1)
        val pulled = repository.pull(options = options).merge
        assertIs<MergeResult.Conflicted>(pulled)
        assertEquals(listOf("new.txt" to ConflictKind.BothAdded), pulled.conflicts.map { it.path to it.kind })
        assertEquals(listOf(repository.resolve("origin/main")), repository.merges.inProgress()!!.heads)
        repository.merges.abort()
        assertNull(repository.merges.inProgress())
        assertEquals(mine, repository.resolve("main"))
        assertEquals("mine\n", read(storage, "$path/new.txt"))
        repository.close()
    }
}
