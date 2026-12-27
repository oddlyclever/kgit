package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Served
import com.oddlyclever.kgit.fixtures.SubmoduleScenarios
import com.oddlyclever.kgit.fixtures.configuredTestServer
import com.oddlyclever.kgit.fixtures.writableEverywhere
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Submodules on this target, against the test server KGIT_TEST_SERVER named when the tests were built; passed over
 * without one. The JVM's tests start a server of their own and run the same, with git's checks besides.
 */
class SubmodulesTest {
    private fun served(check: suspend (SubmoduleScenarios, WritableGitStorage, String) -> Unit) = runTest(timeout = 5.minutes) {
        val address = configuredTestServer ?: return@runTest println("No KGIT_TEST_SERVER: submodules are not tried on this target")
        val scenarios = SubmoduleScenarios(Served(address))
        writableEverywhere { storage, path -> check(scenarios, storage, path) }
    }

    @Test fun a_clone_with_its_submodules() = served { s, storage, path -> s.cloned(storage, path) }

    @Test fun initialising_and_updating_step_by_step() = served { s, storage, path -> s.stepByStep(storage, path) }

    @Test fun a_submodule_moved_and_updated() = served { s, storage, path -> s.movedAndUpdated(storage, path) }

    @Test fun changes_inside_a_submodule() = served { s, storage, path -> s.changedInside(storage, path) }

    @Test fun taken_out_of_use_and_back() = served { s, storage, path -> s.deinitAndBack(storage, path) }

    @Test fun a_submodule_added() = served { s, storage, path -> s.added(storage, path) }

    @Test fun what_gitmodules_says_that_is_refused() = served { s, storage, path -> s.hostile(storage, path) }
}
