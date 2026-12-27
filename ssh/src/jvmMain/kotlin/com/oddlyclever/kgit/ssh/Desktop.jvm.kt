package com.oddlyclever.kgit.ssh

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual fun desktop(): Desktop = JvmDesktop

internal actual val blocking: CoroutineDispatcher get() = Dispatchers.IO

private object JvmDesktop : Desktop {
    override val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

    override fun variable(name: String): String? = System.getenv(name)

    override fun isProgram(path: String): Boolean = File(path).let { it.isFile && it.canExecute() }

    override fun start(program: String, arguments: List<String>, variables: Map<String, String>): Child = try {
        val builder = ProcessBuilder(listOf(program) + arguments)
        if (isWindows) builder.environment().keys.removeIf(::isLeftByWindowsSsh)
        builder.environment().putAll(variables)
        JvmChild(builder.start())
    } catch (e: IOException) {
        throw NotStarted(e.message ?: "the system refused", e)
    }
}

private class JvmChild(private val process: Process) : Child {
    override fun output(into: ByteArray): Int = read(process.inputStream, into)

    override fun error(into: ByteArray): Int = read(process.errorStream, into)

    // A stream closed under a read, by [release], is at its end.
    private fun read(stream: InputStream, into: ByteArray): Int = try {
        stream.read(into)
    } catch (_: IOException) {
        -1
    }

    override fun input(bytes: ByteArray, from: Int): Int = try {
        process.outputStream.write(bytes, from, bytes.size - from)
        process.outputStream.flush()
        bytes.size - from
    } catch (_: IOException) {
        throw Gone()
    }

    override fun closeInput() {
        // Closing it writes what is held back first, and nothing is.
        runCatching { process.outputStream.close() }
    }

    override fun exit(): Exit? = if (process.isAlive) null else Exit(process.exitValue())

    override fun end(now: Boolean) {
        // Through its handle: Process.destroy also closes its input, and waits for a write that is still blocked in it.
        val handle = process.toHandle()
        if (now) handle.destroyForcibly() else handle.destroy()
    }

    /** Nothing can end a read here but the end of the stream, which has come unless something `ssh` started holds it open. */
    override fun stop() {}

    override fun release() {
        // Not waited for: on Windows, closing a stream that is still being read waits for that read.
        thread(isDaemon = true, name = "kgit-ssh close") {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
