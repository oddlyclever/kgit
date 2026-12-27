package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSshRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Which program is started, and with what. */
class ArgumentsTest {
    private class Computer(override val isWindows: Boolean, val variables: Map<String, String>, val programs: Set<String>) : Desktop {
        override fun variable(name: String) = variables[name]
        override fun isProgram(path: String) = path in programs
        override fun start(program: String, arguments: List<String>, variables: Map<String, String>) = error("Not started here")
    }

    private fun missing(named: String?, computer: Computer) {
        val thrown = assertFailsWith<GitException> { find(named, computer) }
        assertEquals(GitFailure.Unsupported, thrown.failure)
        assertEquals(SshProblem.NoProgram, (thrown.cause as SshException).problem)
    }

    @Test
    fun the_first_on_the_path() {
        val programs = setOf("/usr/bin/ssh", "/opt/bin/ssh", "./ssh", "bin/ssh", "/ssh")
        assertEquals("/opt/bin/ssh", find(null, Computer(false, mapOf("PATH" to "/none:/opt/bin/:/usr/bin"), programs)))
        // A folder that is not given in full is whichever one the application is in, and a repository can hold an ssh.
        assertEquals("/usr/bin/ssh", find(null, Computer(false, mapOf("PATH" to ".::bin:/usr/bin"), programs)))
        assertEquals("/usr/bin/ssh", find(null, Computer(false, emptyMap(), programs)))
        missing(null, Computer(false, mapOf("PATH" to ".:/none"), programs))
        assertEquals("/opt/bin/ssh", find("/opt/bin/ssh", Computer(false, emptyMap(), programs)))
        missing("bin/ssh", Computer(false, emptyMap(), programs))
        missing("/none/ssh", Computer(false, emptyMap(), programs))
    }

    @Test
    fun on_windows() {
        val system = "C:\\Windows\\System32\\OpenSSH\\ssh.exe"
        val programs = setOf(system, "D:\\Tools\\ssh.exe", "tools\\ssh.exe", "\\ssh.exe", "D:\\ssh.cmd", "D:\\SSH.BAT")
        val variables = mapOf("SystemRoot" to "C:\\Windows")
        assertEquals("D:\\Tools\\ssh.exe", find(null, Computer(true, variables + ("PATH" to "C:\\None;\"D:\\Tools\\\""), programs)))
        assertEquals(system, find(null, Computer(true, variables + ("PATH" to ".;tools;\\;C:\\None"), programs)))
        assertEquals(system, find(null, Computer(true, variables, programs)))
        missing(null, Computer(true, emptyMap(), programs))
        for (batch in listOf("D:\\ssh.cmd", "D:\\SSH.BAT", "tools\\ssh.exe")) missing(batch, Computer(true, variables, programs))
    }

    @Test
    fun options_then_the_host_then_the_command() {
        val command = "git-upload-pack '/a b.git'"
        assertEquals(
            listOf("-o", "BatchMode=yes", "-T", "-o", "SendEnv=GIT_PROTOCOL", "-p", "2222", "git@example.com", command),
            arguments(GitSshRequest("example.com", 2222, "git", command, mapOf("GIT_PROTOCOL" to "version=2")), windows = false),
        )
        assertEquals(listOf("-o", "BatchMode=yes", "-T", "::1", command), arguments(GitSshRequest("::1", null, null, command, emptyMap()), windows = true))
    }

    @Test
    fun what_could_be_an_option_is_refused() {
        fun refused(request: GitSshRequest, windows: Boolean = false) = assertEquals(GitFailure.Refused, assertFailsWith<GitException> { arguments(request, windows) }.failure)
        refused(GitSshRequest("-oProxyCommand=x", null, null, "c", emptyMap()))
        refused(GitSshRequest("h", null, "-l", "c", emptyMap()))
        // ssh goes on looking for options after the host.
        refused(GitSshRequest("h", null, null, "-oProxyCommand=x", emptyMap()))
        refused(GitSshRequest("", null, null, "c", emptyMap()))
        refused(GitSshRequest("h", null, null, "c\u0000d", emptyMap()))
        refused(GitSshRequest("h", null, null, "c", mapOf("A B" to "x")))
        val quoted = GitSshRequest("h", null, null, "git-upload-pack 'a\" -oProxyCommand=x \"'", emptyMap())
        refused(quoted, windows = true)
        assertEquals(quoted.command, arguments(quoted, windows = false).last())
    }

    @Test
    fun one_line_for_windows() {
        assertEquals("C:\\a\\ssh.exe -T \"C:\\b c\\\\\" \"\" d\\", windowsCommandLine(listOf("C:\\a\\ssh.exe", "-T", "C:\\b c\\", "", "d\\")))
        assertFailsWith<IllegalArgumentException> { windowsCommandLine(listOf("a\"b")) }
    }

    @Test
    fun what_ssh_says() {
        assertNull(problem("h", "ssh: connect to host h port 22: Connection refused"))
        assertNull(problem("h", "ssh: Could not resolve hostname h: nodename nor servname provided, or not known"))
        assertNull(problem("h", "Load key \"/k\": Permission denied\nConnection closed by 1.2.3.4 port 22"))
    }

    @Test
    fun only_the_end_of_what_is_said_is_kept() {
        val tail = Tail(10)
        for (text in listOf("abc", "defghijkl", "mn")) text.encodeToByteArray().let { tail.add(it + ByteArray(5), it.size) }
        assertEquals("efghijklmn", tail.text())
    }
}
