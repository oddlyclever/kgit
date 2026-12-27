package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Pulls
import com.oddlyclever.kgit.fixtures.Pushes
import com.oddlyclever.kgit.fixtures.Scenarios
import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.fixtures.configuredTestServer
import com.oddlyclever.kgit.fixtures.writableEverywhere
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Cloning, fetching, pulling and pushing on this target, against the test server KGIT_TEST_SERVER named when the tests were
 * built; passed over without one. The JVM's tests start a server of their own and run the same, with git's checks
 * besides.
 */
class NetworkTest {
    private fun served(mode: String = "git", check: suspend (Scenarios, WritableGitStorage, String) -> Unit) = runTest(timeout = 5.minutes) {
        val address = configuredTestServer ?: return@runTest println("No KGIT_TEST_SERVER: cloning is not tried on this target")
        val scenarios = Scenarios(Served(address), mode)
        writableEverywhere { storage, path -> check(scenarios, storage, path) }
    }

    /** The same, from a server that speaks only version 0 of git's protocol. */
    private fun older(check: suspend (Scenarios, WritableGitStorage, String) -> Unit) = served("old", check)

    @Test fun a_whole_clone() = served { s, storage, path -> s.whole(storage, path) }

    @Test fun a_single_branch() = served { s, storage, path -> s.singleBranch(storage, path) }

    @Test fun a_partial_clone() = served { s, storage, path -> s.partial(storage, path) }

    @Test fun housekeeping_in_a_partial_clone() = served { s, storage, path -> s.partialHousekeeping(storage, path) }

    @Test fun fetching() = served { s, storage, path ->
        s.fetch(storage, "$path/whole", Contents.All)
        s.fetch(storage, "$path/partial", Contents.WhenOpened)
    }

    @Test fun pruning() = served { s, storage, path -> s.pruning(storage, path) }

    @Test fun shallow_clones() = served { s, storage, path -> s.shallow(storage, path) }

    @Test fun fetching_into_a_shallow_clone() = served { s, storage, path -> s.shallowFetch(storage, path) }

    @Test fun a_clone_checked_out() = served { s, storage, path -> s.checkedOut(storage, path) }

    @Test fun credentials() = served { s, storage, path -> s.credentials(storage, path) }

    @Test fun redirects() = served { s, storage, path -> s.redirected(storage, path) }

    @Test fun what_is_refused() = served { s, storage, path -> s.refusals(storage, path) }

    @Test fun an_empty_repository() = served { s, storage, path -> s.empty(storage, path) }

    @Test fun a_clone_begins_reflogs() = served { s, storage, path -> s.reflogs(storage, path) }

    @Test fun cancelling() = served { s, storage, path -> s.cancelled(storage, path) }

    @Test fun in_a_browser() = served { s, storage, path -> s.browser(storage, path) }

    @Test fun a_whole_clone_over_version_0() = older { s, storage, path -> s.whole(storage, path) }

    @Test fun a_single_branch_over_version_0() = older { s, storage, path -> s.singleBranch(storage, path) }

    @Test fun a_partial_clone_over_version_0() = older { s, storage, path -> s.partial(storage, path) }

    @Test fun fetching_over_version_0() = older { s, storage, path ->
        s.fetch(storage, "$path/whole", Contents.All)
        s.fetch(storage, "$path/partial", Contents.WhenOpened)
    }

    @Test fun shallow_clones_over_version_0() = older { s, storage, path -> s.shallow(storage, path) }

    @Test fun fetching_into_a_shallow_clone_over_version_0() = older { s, storage, path -> s.shallowFetch(storage, path) }

    @Test fun an_empty_repository_over_version_0() = older { s, storage, path -> s.empty(storage, path) }

    private fun pushing(check: suspend (Pushes, WritableGitStorage, String) -> Unit) = runTest(timeout = 5.minutes) {
        val address = configuredTestServer ?: return@runTest println("No KGIT_TEST_SERVER: pushing is not tried on this target")
        val pushes = Pushes(Served(address))
        writableEverywhere { storage, path -> check(pushes, storage, path) }
    }

    @Test fun pushing_branches_and_tags() = pushing { p, storage, path -> p.branchesAndTags(storage, path) }

    @Test fun pushing_refused_unless_forced() = pushing { p, storage, path -> p.refusedUnlessForced(storage, path) }

    @Test fun pushing_from_partial_and_shallow_clones() = pushing { p, storage, path -> p.partialAndShallow(storage, path) }

    @Test fun pushing_fails_cleanly() = pushing { p, storage, path -> p.failures(storage, path) }

    @Test fun pushing_deltas() = pushing { p, storage, path -> p.deltas(storage, path) }

    private fun pulling(check: suspend (Pulls, WritableGitStorage, String) -> Unit) = runTest(timeout = 5.minutes) {
        val address = configuredTestServer ?: return@runTest println("No KGIT_TEST_SERVER: pulling is not tried on this target")
        val pulls = Pulls(Served(address))
        writableEverywhere { storage, path -> check(pulls, storage, path) }
    }

    @Test fun pulling_forward_and_merged() = pulling { p, storage, path -> p.forwardAndMerged(storage, path) }

    @Test fun pulling_into_a_conflict() = pulling { p, storage, path -> p.conflicted(storage, path) }
}
