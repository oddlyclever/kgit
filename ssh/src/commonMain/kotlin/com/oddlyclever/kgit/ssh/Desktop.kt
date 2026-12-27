package com.oddlyclever.kgit.ssh

import kotlinx.coroutines.CoroutineDispatcher

/** What is needed of the computer, which each platform gives in its own way. Everything else is written once, on this. */
internal interface Desktop {
    val isWindows: Boolean

    /** An environment variable of this process. */
    fun variable(name: String): String?

    /** Whether [path] is a file this process may run. */
    fun isProgram(path: String): Boolean

    /**
     * Starts [program] directly, with [arguments] and this process's environment, [variables] set in it. It gets the three
     * streams of the [Child] and nothing else this process has open.
     *
     * @throws NotStarted when the system would not.
     */
    fun start(program: String, arguments: List<String>, variables: Map<String, String>): Child
}

internal expect fun desktop(): Desktop

/**
 * Whether [variable] is one that Windows' OpenSSH leaves for the programs it starts itself, saying what their streams are.
 * An `ssh` that finds it believes it, and hangs, when this process was itself started over SSH; so it is not passed on.
 */
internal fun isLeftByWindowsSsh(variable: String): Boolean = variable.endsWith("_POSIX_FD_STATE")

/** Where calls that block a thread are made. */
internal expect val blocking: CoroutineDispatcher

internal class NotStarted(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Nothing reads what is written any more. */
internal class Gone : Exception("The ssh program has ended")

/** A program that was started. Its calls may block a thread, and one of each kind is made at a time. */
internal interface Child {
    /** What it has written to its standard output, at least one byte, or -1 when there is no more or after [stop]. */
    fun output(into: ByteArray): Int

    /** The same of its standard error. */
    fun error(into: ByteArray): Int

    /** Writes some of [bytes] from [from], at least one, to its standard input, and returns how many. Throws [Gone] when it cannot, or after [stop]. */
    fun input(bytes: ByteArray, from: Int): Int

    /** Closes its standard input, which tells it there is no more. Never during [input]. */
    fun closeInput()

    /** How it ended, or null while it runs. Does not wait. */
    fun exit(): Exit?

    /** Asks it to end or, when [now], ends it. Nothing once it has ended. */
    fun end(now: Boolean)

    /** Has every call still waiting return, where the platform can. */
    fun stop()

    /** Frees what is held for it. Called once, last, after it has ended. */
    fun release()
}

/** How a program ended: its [status], or null when it was stopped by a signal. */
internal class Exit(val status: Int?)
