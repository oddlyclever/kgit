package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.internal.readWhole
import com.oddlyclever.kgit.internal.replace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlinx.coroutines.test.runTest

/**
 * Reflog expiry on every target and in memory: old entries go, unreachable ones sooner, `HEAD`'s judged against every
 * reference, and housekeeping then prunes what only an expired entry named.
 */
class ReflogExpiryTest {
    private val day = 24L * 60 * 60

    @Test
    fun old_entries_go_and_housekeeping_prunes_what_they_named() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val git = "$top/.git"
            val writable = storage as WritableGitStorage
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            val main = repository.resolve("main")
            val tree = repository.objects.commit(main).tree
            val now = Clock.System.now().epochSeconds

            suspend fun commit(message: String, parent: ObjectId) = repository.objects.insert(
                ObjectKind.Commit,
                "tree $tree\nparent $parent\nauthor A <a@example.com> 1700000000 +0000\ncommitter A <a@example.com> 1700000000 +0000\n\n$message\n".encodeToByteArray(),
            )
            // A branch with a commit main does not have, and two commits nothing names but a reflog.
            val side = commit("side", main)
            writable.makeDirectory("$git/refs/heads")
            writable.replace("$git/refs/heads/side-only", "$side\n".encodeToByteArray())
            val gone40 = commit("amended away long ago", main)
            val gone20 = commit("amended away lately", main)
            val zero = "0".repeat(40)
            fun line(old: Any, new: Any, ageDays: Long, message: String) = "$old $new A <a@example.com> ${now - ageDays * day} +0000\t$message\n"

            writable.makeDirectory("$git/logs/refs/heads")
            writable.replace(
                "$git/logs/refs/heads/main",
                (line(zero, main, 100, "older than every expiry") + line(main, main, 50, "reachable") + line(main, gone40, 40, "unreachable and old") +
                    line(gone40, main, 39, "from unreachable and old") + line(main, gone20, 20, "unreachable, lately") + line(gone20, main, 10, "back")).encodeToByteArray(),
            )
            writable.replace("$git/logs/HEAD", (line(main, side, 40, "reached by another branch") + line(side, main, 39, "back")).encodeToByteArray())
            writable.replace("$git/logs/refs/heads/gone", (line(zero, side, 40, "its branch is gone") + line(side, side, 5, "lately")).encodeToByteArray())

            assertEquals(4, repository.housekeeping.expireReflogs())
            suspend fun messages(path: String) = storage.readWhole("$git/logs/$path", GitLimits())!!.decodeToString().lines().filter { it.isNotEmpty() }.map { it.substringAfter('\t') }
            assertEquals(listOf("reachable", "unreachable, lately", "back"), messages("refs/heads/main"))
            assertEquals(listOf("reached by another branch", "back"), messages("HEAD"))
            assertEquals(listOf("lately"), messages("refs/heads/gone"))
            assertEquals(0, repository.housekeeping.expireReflogs(), "nothing more to expire")

            val result = repository.housekeeping.run(pruneOlderThan = Duration.ZERO)
            assertEquals(0, result.reflogEntriesExpired)
            assertFalse(repository.objects.contains(gone40), "what only an expired entry named is pruned")
            assertTrue(repository.objects.contains(gone20), "what a kept entry names stays")
            assertTrue(repository.objects.contains(side))
            repository.close()
        }
    }

    @Test
    fun never_keeps_every_entry_and_patterns_speak_for_their_references() = runTest {
        everyday.everywhere { storage, root ->
            val top = if (root.isEmpty()) "" else root.trimEnd('/')
            val git = "$top/.git"
            val writable = storage as WritableGitStorage
            val config = storage.readWhole("$git/config", GitLimits())!!.decodeToString()
            writable.replace(
                "$git/config",
                (config + "[gc]\n\treflogExpire = never\n\treflogExpireUnreachable = never\n[gc \"refs/remotes/*\"]\n\treflogExpire = 10.days.ago\n").encodeToByteArray(),
            )
            val repository = Repository.open(top.ifEmpty { "/" }, storage)
            val main = repository.resolve("main")
            val now = Clock.System.now().epochSeconds
            val old = "${"0".repeat(40)} $main A <a@example.com> ${now - 400 * day} +0000\told\n"
            writable.makeDirectory("$git/logs/refs/remotes/origin")
            writable.replace("$git/logs/refs/heads/main", old.encodeToByteArray())
            writable.replace("$git/logs/refs/remotes/origin/main", old.encodeToByteArray())
            // Housekeeping asked not to expire leaves every entry.
            assertEquals(0, repository.housekeeping.run(expireReflogs = false).reflogEntriesExpired)
            assertEquals(old, storage.readWhole("$git/logs/refs/remotes/origin/main", GitLimits())!!.decodeToString())
            assertEquals(1, repository.housekeeping.expireReflogs())
            assertEquals(old, storage.readWhole("$git/logs/refs/heads/main", GitLimits())!!.decodeToString())
            assertEquals("", storage.readWhole("$git/logs/refs/remotes/origin/main", GitLimits())!!.decodeToString(), "the file stays, empty")
            repository.close()
        }
    }
}
