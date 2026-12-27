package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.GitNetwork
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * A running `fixtures/server.sh`: a real `sshd` of the tests' own. [settings] stands in for the person's `~/.ssh/config`,
 * which `ssh` finds by the account and not by anything a test can set; [repositories] is the server's folder of them.
 */
internal class TestServer(val settings: String, val repositories: String)

/**
 * The server to test with. The JVM starts one. A native test is given one by KGIT_SSH_TEST, the folder made by
 * `server.sh`, and KGIT_SSH_REPOSITORIES when the server's folder of repositories is not in it; without them the tests
 * that need a server are passed over, and say so.
 */
internal expect fun testServer(): TestServer?

internal fun testServerGiven(): TestServer? {
    val folder = desktop().variable("KGIT_SSH_TEST") ?: return null
    return TestServer("$folder/config", desktop().variable("KGIT_SSH_REPOSITORIES") ?: "$folder/repositories")
}

/** The computer, with every program started kept, to see that none is left. */
internal class Watched(private val real: Desktop = desktop()) : Desktop by real {
    private class Seen(private val child: Child) : Child by child {
        var ended: Exit? = null
        var released = false

        override fun release() {
            ended = child.exit()
            released = true
            child.release()
        }
    }

    private val seen = MutableStateFlow<List<Seen>>(emptyList())

    override fun start(program: String, arguments: List<String>, variables: Map<String, String>): Child {
        val child = Seen(real.start(program, arguments, variables))
        seen.update { it + child }
        return child
    }

    fun assertNoneLeft(atLeast: Int = 1) {
        assertTrue(seen.value.size >= atLeast, "${seen.value.size} programs were started")
        for (child in seen.value) {
            assertTrue(child.released, "A program was not let go")
            assertNotNull(child.ended, "A program was left running")
        }
    }
}

/** What kgit is given: SSH through [ssh], and nothing over HTTP. */
internal fun network(ssh: InstalledSsh) = GitNetwork(HttpClient(MockEngine { error("HTTP was used") }), ssh = ssh)
