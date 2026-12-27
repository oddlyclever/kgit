package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.FileStat
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/** Two housekeeping runs at once: only one may hold git's gc lock, however their steps interleave. */
class GcLockTest {
    /** [inner], with the first look at `gc.pid` held until [go] completes. */
    private class Paused(private val inner: WritableGitStorage, private val go: CompletableDeferred<Unit>) : WritableGitStorage by inner {
        private var first = true

        override suspend fun stat(path: String): FileStat? {
            if (path.endsWith("/gc.pid") && first) {
                first = false
                go.await()
            }
            return inner.stat(path)
        }
    }

    @Test
    fun only_one_run_holds_the_lock() = runTest {
        val memory = MemoryStorage()
        memory.makeDirectory("/repo")
        val go = CompletableDeferred<Unit>()
        val storage = Paused(memory, go)
        val first = async { runCatching { GcLock(storage, "/repo", GitLimits()).take() } }
        yield()
        // The other run, all the way through taking the lock, while the first is between its steps.
        val second = runCatching { GcLock(storage, "/repo", GitLimits()).take() }
        go.complete(Unit)
        val firstTook = first.await()
        val held = listOf(firstTook, second).count { it.isSuccess }
        assertEquals(1, held, "runs holding the lock: first ${firstTook.exceptionOrNull()}, second ${second.exceptionOrNull()}")
        listOf(firstTook, second).mapNotNull { it.exceptionOrNull() }.forEach { assertEquals(GitException::class, it::class) }
    }
}
