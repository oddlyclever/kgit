package com.oddlyclever.kgit.ssh

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference

/** The system calls macOS and Linux need, each a thin wrapper, so that what is done with them is written once. */
internal interface PosixCalls {
    fun variable(name: String): String?

    /** Whether it is a file, and one this process may run. */
    fun isProgram(path: String): Boolean

    /** This process's environment, each as `NAME=value`. */
    fun environment(): List<String>

    /**
     * Starts a program with posix_spawn, and no fork, which could deadlock a process with several threads. In a session of
     * its own, so it has no terminal to ask on; with every signal as a program expects it; and with nothing open but its
     * three streams. This end of its input does not block, and writing to it when it has ended raises no signal.
     */
    fun spawn(program: String, arguments: List<String>, environment: List<String>): PosixStreams

    /** Waits up to [millis] until [fd] can be read or, when [writing], written, or has been closed at the other end. */
    fun ready(fd: Int, writing: Boolean, millis: Int): Boolean

    /** How many were read, 0 at the end, or [AGAIN]. */
    fun read(fd: Int, into: ByteArray): Int

    /** How many were written, or [AGAIN]; -1 when nothing reads them any more. */
    fun write(fd: Int, bytes: ByteArray, from: Int): Int

    fun close(fd: Int)

    fun signal(pid: Int, signal: Int)

    /** What waitpid gives for [pid] without waiting: null while it runs. */
    fun exit(pid: Int): Exit?

    companion object {
        const val AGAIN = -2
    }
}

/** A started program: this process's ends of its input, output and error. */
internal class PosixStreams(val pid: Int, val input: Int, val output: Int, val error: Int)

/** Decodes a waitpid status, which macOS and Linux lay out the same way. */
internal fun exitOf(status: Int): Exit = Exit(if (status and 0x7f == 0) (status shr 8) and 0xff else null)

internal class PosixDesktop(private val calls: PosixCalls) : Desktop {
    override val isWindows: Boolean get() = false

    override fun variable(name: String): String? = calls.variable(name)

    override fun isProgram(path: String): Boolean = calls.isProgram(path)

    override fun start(program: String, arguments: List<String>, variables: Map<String, String>): Child {
        val environment = calls.environment().filterNot { it.substringBefore('=') in variables } + variables.map { "${it.key}=${it.value}" }
        return PosixChild(calls, calls.spawn(program, arguments, environment))
    }
}

private class PosixChild(private val calls: PosixCalls, private val streams: PosixStreams) : Child {
    @Volatile
    private var stopped = false
    private val exit = AtomicReference<Exit?>(null)
    private val asking = AtomicBoolean(false)
    private var inputOpen = true

    override fun output(into: ByteArray): Int = read(streams.output, into)

    override fun error(into: ByteArray): Int = read(streams.error, into)

    // Waits a little at a time, so [stop] is noticed even when something the program started holds the stream open.
    private fun read(fd: Int, into: ByteArray): Int {
        while (!stopped) {
            if (!calls.ready(fd, writing = false, WAIT_MILLIS)) continue
            val count = calls.read(fd, into)
            if (count == 0) return -1
            if (count != PosixCalls.AGAIN) return count
        }
        return -1
    }

    override fun input(bytes: ByteArray, from: Int): Int {
        while (!stopped) {
            if (!calls.ready(streams.input, writing = true, WAIT_MILLIS)) continue
            val count = calls.write(streams.input, bytes, from)
            if (count > 0) return count
            if (count != PosixCalls.AGAIN) break
        }
        throw Gone()
    }

    override fun closeInput() {
        if (inputOpen) calls.close(streams.input)
        inputOpen = false
    }

    override fun exit(): Exit? {
        // One asks at a time: a program is reaped once, and another asking then would be told it was never there.
        if (exit.load() == null && asking.compareAndSet(expectedValue = false, newValue = true)) {
            if (exit.load() == null) calls.exit(streams.pid)?.let(exit::store)
            asking.store(false)
        }
        return exit.load()
    }

    override fun end(now: Boolean) {
        // Not once it is reaped: its number may be another program's by then.
        if (exit() == null) calls.signal(streams.pid, if (now) SIGNAL_KILL else SIGNAL_TERMINATE)
    }

    override fun stop() {
        stopped = true
    }

    override fun release() {
        closeInput()
        calls.close(streams.output)
        calls.close(streams.error)
    }

    private companion object {
        const val WAIT_MILLIS = 100
        const val SIGNAL_KILL = 9
        const val SIGNAL_TERMINATE = 15
    }
}
