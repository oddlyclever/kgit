package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.GitSsh
import com.oddlyclever.kgit.GitSshConnection
import com.oddlyclever.kgit.GitSshEnd
import com.oddlyclever.kgit.GitSshRequest
import com.oddlyclever.kgit.refused
import com.oddlyclever.kgit.unreachable
import com.oddlyclever.kgit.unsupported
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What was to be sent could not be: the connection's failure, and not of what was writing. */
internal class Unsent(cause: Throwable) : Exception(cause)

/**
 * git's protocol over a stream both ways, as an SSH server's `git-upload-pack` or `git-receive-pack` speaks it: one
 * conversation, each message following the last answer, until the server is told there is nothing more.
 */
internal class SshWire private constructor(private val host: String, private val connection: GitSshConnection) : Wire {
    private var ended = false

    private val input = Input(Source { into, from, to ->
        var count: Int
        do {
            count = try {
                connection.read(into, from, to)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GitException) {
                throw e
            } catch (e: Throwable) {
                unreachable("The connection to $host failed${said(e)}", e)
            }
        } while (count == 0)
        if (count < 0) ended = true
        count
    })

    override fun older() {}

    override suspend fun <T> open(read: suspend (Input) -> T): T = explained(null) { read(input) }

    override suspend fun <T> ask(message: ByteArray, more: (suspend (ByteSink) -> Unit)?, read: suspend (Input) -> T): T {
        var broken: Unsent? = null
        val sink = ByteSink { bytes, from, to ->
            try {
                connection.write(bytes, from, to)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw Unsent(e)
            }
        }
        return explained({ broken }) {
            coroutineScope {
                // At the same time as reading: a server that has something to say may not take more until it is heard.
                val writing = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        sink.write(message, 0, message.size)
                        more?.invoke(sink)
                    } catch (e: Unsent) {
                        // The server has gone, and may have said why first, which is what is read.
                        broken = e
                    }
                }
                val answer = read(input)
                // The server has answered, so it wants no more than it took.
                writing.cancelAndJoin()
                answer
            }
        }
    }

    /**
     * Runs [block], and where it finds the server's answer cut short because the command ended, says why the command
     * ended instead, as far as its exit status and what it said on its error stream tell.
     */
    private suspend fun <T> explained(broken: (() -> Unsent?)?, block: suspend () -> T): T = try {
        block()
    } catch (e: GitException) {
        if (e.failure != GitFailure.Damaged || !ended) throw e
        (broken?.invoke()?.cause as? GitException)?.let { throw it }
        val end = try {
            connection.end()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: GitException) {
            throw failure
        } catch (failure: Throwable) {
            unreachable("The connection to $host failed${said(failure)}", failure)
        }
        // A command that ended well and said too little is a server that does not speak git's protocol.
        if (end.status == 0) throw e
        val error = clean(end.error)
        val lost = end.status == null || end.status == SSH_FAILED
        val what = if (lost) "The connection to $host failed" else "The server at $host refused"
        val why = error.ifEmpty { if (lost) "it ended before the server had answered" else "its command ended with status ${end.status}" }
        throw GitException(if (lost) GitFailure.Network else GitFailure.Refused, "$what: $why", e)
    }

    override suspend fun close(awaited: Boolean) {
        try {
            if (awaited && !ended) FLUSH.let { connection.write(it, 0, it.size) }
        } finally {
            connection.close()
        }
    }

    companion object {
        /** What `ssh` exits with for a failure of its own, and not the command's. */
        private const val SSH_FAILED = 255
        private val FLUSH = "0000".encodeToByteArray()

        /** Connects to [address] for [service], through the application's provider. */
        suspend fun open(network: GitNetwork, address: SshAddress, service: Service): SshWire {
            val ssh = network.ssh ?: unsupported("The repository is on ${address.host} over SSH, and kgit needs a GitSsh to connect with: give GitNetwork one")
            // As git asks: version 2 for fetching. There is no version 2 of pushing.
            val environment = if (service == Service.UploadPack) mapOf("GIT_PROTOCOL" to "version=2") else emptyMap()
            val request = GitSshRequest(address.host, address.port, address.user, "${service.text} ${SshAddress.quoted(address.path)}", environment)
            return SshWire(address.host, connect(ssh, request))
        }

        private suspend fun connect(ssh: GitSsh, request: GitSshRequest): GitSshConnection = failing("${request.host} could not be reached") { ssh.connect(request) }

        /** Runs [block], with what a provider throws that is no [GitException] reported as [what]. */
        private suspend fun <T> failing(what: String, block: suspend () -> T): T = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GitException) {
            throw e
        } catch (e: Throwable) {
            unreachable("$what${said(e)}", e)
        }

        /** Runs [command] on [address]'s server, and gives how it ended and what it wrote, which may be at most [most] bytes. */
        suspend fun run(network: GitNetwork, address: SshAddress, command: String, most: Int): Pair<GitSshEnd, ByteArray> {
            val ssh = network.ssh ?: unsupported("The server at ${address.host} is reached over SSH, and kgit needs a GitSsh to connect with: give GitNetwork one")
            val connection = connect(ssh, GitSshRequest(address.host, address.port, address.user, command, emptyMap()))
            val what = "The connection to ${address.host} failed"
            try {
                var out = ByteArray(8192)
                var size = 0
                while (true) {
                    if (size == out.size) out = out.copyOf(size * 2)
                    val count = failing(what) { connection.read(out, size, out.size) }
                    if (count < 0) break
                    size += count
                    if (size > most) refused("The server at ${address.host} answered with more than kgit takes")
                }
                val end = failing(what) { connection.end() }
                if (end.status == null || end.status == SSH_FAILED) unreachable("$what: ${clean(end.error).ifEmpty { "it ended before the server had answered" }}")
                return GitSshEnd(end.status, clean(end.error)) to out.copyOf(size)
            } finally {
                withContext(NonCancellable) { bestEffort { connection.close() } }
            }
        }

        private fun said(cause: Throwable): String = cause.message?.let(::clean)?.takeIf(String::isNotEmpty)?.let { ": $it" }.orEmpty()

        /** The end of [text], where a program says what went wrong, on one line and without what would upset a terminal. */
        private fun clean(text: String): String = text.takeLast(4 * PacketReader.MOST_SHOWN)
            .map { if (it.isISOControl() || it.isWhitespace() || it.category == CharCategory.FORMAT) ' ' else it }
            .joinToString("").split(' ').filter(String::isNotEmpty).joinToString(" ").takeLast(PacketReader.MOST_SHOWN)
    }
}
