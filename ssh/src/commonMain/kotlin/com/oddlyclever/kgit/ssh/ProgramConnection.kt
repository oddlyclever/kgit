package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSshConnection
import com.oddlyclever.kgit.GitSshEnd
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A running `ssh`. What it writes is taken as it arrives, a little ahead of what is asked for, and its error stream all
 * the time, so that it never waits to be heard. Calls that block are made on threads of this connection's own, so a
 * caller that is cancelled is let go at once, whatever the program does; [close] then ends the program.
 */
internal class ProgramConnection(private val child: Child, private val host: String) : GitSshConnection {
    // One each for its output, its error stream, writing to it and waiting for it.
    private val threads = blocking.limitedParallelism(4)
    private val work = SupervisorJob()
    private val scope = CoroutineScope(work + threads)

    private val arriving = Channel<ByteArray>(2)
    private var chunk = ByteArray(0)
    private var at = 0

    @Volatile
    private var heard = false

    @Volatile
    private var abandoned = false
    private val writing = Mutex()

    private val said = Tail(MOST_KEPT)

    private val listening = scope.launch {
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = child.error(buffer)
            if (count < 0) break
            said.add(buffer, count)
        }
    }

    init {
        scope.launch {
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = child.output(buffer)
                    if (count < 0) break
                    heard = true
                    arriving.send(buffer.copyOf(count))
                }
            } finally {
                arriving.close()
            }
        }
    }

    override suspend fun read(into: ByteArray, from: Int, to: Int): Int {
        if (from >= to) return 0
        if (at == chunk.size) {
            chunk = try {
                arriving.receiveCatching().getOrNull() ?: return -1
            } catch (e: CancellationException) {
                abandoned = true
                throw e
            }
            at = 0
        }
        val count = minOf(chunk.size - at, to - from)
        chunk.copyInto(into, from, at, at + count)
        at += count
        return count
    }

    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
        // A copy, since it may still be being sent after a caller that is cancelled has gone on.
        val sent = bytes.copyOfRange(from, to)
        scope.async {
            writing.withLock {
                var done = 0
                while (done < sent.size) done += child.input(sent, done)
            }
        }.await()
    }

    override suspend fun end(): GitSshEnd = withContext(threads) {
        while (child.exit() == null) delay(LOOK_AGAIN)
        // Something ssh started may still hold its error stream open, and will say nothing more that matters.
        withTimeoutOrNull(1.seconds) { listening.join() }
        val status = child.exit()?.status
        val error = said.text()
        // Once anything has come from the server's command, ssh had connected, and this is not about connecting.
        if (status == SSH_FAILED && !heard) problem(host, error)?.let { throw it }
        GitSshEnd(status, error)
    }

    override suspend fun close(): Unit = withContext(NonCancellable + threads) {
        // Kept locked, so nothing more is written. If something still is, the program is not reading, and is ended.
        if (writing.tryLock()) {
            child.closeInput()
            // One that was told everything ends by itself, as it does for git: it may be sharing its connection with
            // others of the person's, which would lose theirs if it were stopped.
            @OptIn(ExperimentalCoroutinesApi::class)
            ended(2.seconds) { abandoned || !arriving.isEmpty }
        }
        if (child.exit() == null) {
            child.end(now = false)
            if (!ended(1.seconds)) {
                child.end(now = true)
                ended(Duration.INFINITE)
            }
        }
        child.stop()
        // On the JVM a thread may be left waiting for something ssh started that holds a stream open, until that ends.
        withTimeoutOrNull(1.seconds) { work.cancelAndJoin() }
        child.release()
    }

    /** Waits [atMost] for the program to have ended, or until [unless], and says whether it has. */
    private suspend fun ended(atMost: Duration, unless: () -> Boolean = { false }): Boolean {
        val since = TimeSource.Monotonic.markNow()
        while (child.exit() == null) {
            if (unless() || since.elapsedNow() > atMost) return false
            delay(LOOK_AGAIN)
        }
        return true
    }

    private companion object {
        /** What `ssh` exits with for a failure of its own, and not the command's. */
        const val SSH_FAILED = 255
        const val MOST_KEPT = 8 * 1024
        val LOOK_AGAIN = 5.milliseconds
    }
}

/** The last [most] bytes of what was added: a server may write to the error stream without end. */
internal class Tail(private val most: Int) {
    @Volatile
    private var kept = ByteArray(0)

    /** Called by one at a time; [text] may be asked for meanwhile. */
    fun add(bytes: ByteArray, count: Int) {
        val all = kept + bytes.copyOf(count)
        kept = if (all.size > most) all.copyOfRange(all.size - most, all.size) else all
    }

    fun text(): String = kept.decodeToString()
}

/**
 * What `ssh` said of why it could not connect to [host], where it is something to act on. It says these in English on
 * every system. Null when it is anything else, such as no network, which is told in its own words.
 */
internal fun problem(host: String, error: String): GitException? {
    fun of(problem: SshProblem, failure: GitFailure, message: String) = GitException(failure, message, SshException(problem, message))
    return when {
        "REMOTE HOST IDENTIFICATION HAS CHANGED" in error || "REVOKED HOST KEY DETECTED" in error -> of(
            SshProblem.ChangedHostKey, GitFailure.Refused,
            "$host did not show the host key ssh knows for it, so another server may be in its place. Nothing was sent to it. Find out why its key changed before removing the old one from ~/.ssh/known_hosts",
        )
        "Host key verification failed" in error -> of(
            SshProblem.UnknownHost, GitFailure.Refused,
            "ssh does not know the host key of $host, and nobody can be asked here. Connect to it once with ssh in a terminal, check the key it shows, and accept it",
        )
        "Permission denied (" in error || "Too many authentication failures" in error -> of(
            SshProblem.RefusedKey, GitFailure.Credentials,
            "$host accepted none of the keys ssh could offer. Either it does not know them, or a key has a passphrase and no agent holds it, since nobody can be asked for it here",
        )
        else -> null
    }
}
