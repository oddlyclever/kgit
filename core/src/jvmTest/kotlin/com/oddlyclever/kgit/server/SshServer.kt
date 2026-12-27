package com.oddlyclever.kgit.server

import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.GitSsh
import com.oddlyclever.kgit.GitSshConnection
import com.oddlyclever.kgit.GitSshEnd
import com.oddlyclever.kgit.GitSshRequest
import com.oddlyclever.kgit.fixtures.Served
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * The repositories of a [GitServer] over what an SSH server gives: the command, run by a shell, with git's own
 * `git-upload-pack` and `git-receive-pack` at the other end of its streams. The same program stands in for `ssh` for
 * git, through `GIT_SSH`, so git and kgit speak to the same server.
 *
 * The host names what the server is: `git`, which takes `GIT_PROTOCOL`, or `old`, which does not, as an ordinary sshd
 * does not, and so speaks version 0. Each allows partial clones.
 */
internal class SshServer(private val server: GitServer, directory: File) : Served(server.url) {
    private val program = File(directory, "ssh.sh").apply {
        writeText(
            """
            #!/bin/sh
            # The host and the command are last, whatever options come before.
            while [ ${'$'}# -gt 2 ]; do shift; done
            case "${'$'}1" in *old) unset GIT_PROTOCOL ;; esac
            export GIT_CONFIG_COUNT=6
            export GIT_CONFIG_KEY_0=uploadpack.allowFilter GIT_CONFIG_VALUE_0=true
            export GIT_CONFIG_KEY_1=uploadpack.allowReachableSHA1InWant GIT_CONFIG_VALUE_1=true
            export GIT_CONFIG_KEY_2=receive.unpackLimit GIT_CONFIG_VALUE_2=1
            export GIT_CONFIG_KEY_3=receive.fsckObjects GIT_CONFIG_VALUE_3=true
            export GIT_CONFIG_KEY_4=receive.autogc GIT_CONFIG_VALUE_4=false
            export GIT_CONFIG_KEY_5=receive.advertisePushOptions GIT_CONFIG_VALUE_5=true
            exec sh -c "${'$'}2"
            """.trimIndent() + "\n",
        )
        check(setExecutable(true))
    }

    /** What git needs in its environment to connect as kgit does here. */
    val environment = mapOf("GIT_SSH" to program.path, "GIT_SSH_VARIANT" to "ssh")

    /** Each connection asked for. */
    val asked = ConcurrentLinkedQueue<GitSshRequest>()

    /** The processes started, none of which may be left. */
    val processes = ConcurrentLinkedQueue<Process>()

    override fun url(mode: String, repository: String) = "ssh://git@$mode${server.root.path}/$repository"

    /** [url] in git's other form. */
    fun short(mode: String, repository: String) = "git@$mode:${server.root.path}/$repository"

    override fun network(credentials: Map<String, GitCredentials>, asked: MutableList<String>?, direct: Boolean) = GitNetwork(
        client,
        ssh = GitSsh { request ->
            requests += request.toString()
            this.asked += request
            withContext(Dispatchers.IO) { connect(request) }
        },
        credentials = { error("Credentials for $it were asked for over SSH") },
    )

    override fun nowhere() = GitNetwork(client, ssh = GitSsh { throw java.io.IOException("no route to host") })

    private fun connect(request: GitSshRequest): GitSshConnection {
        val process = ProcessBuilder(program.path, "${request.user}@${request.host}", request.command).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().putAll(request.environment)
        }.start()
        processes += process
        val error = ByteArrayOutputStream()
        val listening = thread(isDaemon = true) { runCatching { process.errorStream.copyTo(error) } }
        return object : GitSshConnection {
            override suspend fun read(into: ByteArray, from: Int, to: Int) = runInterruptible(Dispatchers.IO) { process.inputStream.read(into, from, to - from) }

            override suspend fun write(bytes: ByteArray, from: Int, to: Int) = runInterruptible(Dispatchers.IO) {
                process.outputStream.write(bytes, from, to - from)
                process.outputStream.flush()
            }

            override suspend fun end() = runInterruptible(Dispatchers.IO) {
                val status = process.waitFor()
                listening.join()
                GitSshEnd(status, error.toString())
            }

            override suspend fun close() {
                process.descendants().forEach { it.destroy() }
                process.destroy()
            }
        }
    }
}
