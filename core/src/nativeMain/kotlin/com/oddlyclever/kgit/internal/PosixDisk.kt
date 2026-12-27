package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.FileStat
import com.oddlyclever.kgit.GitFile
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.unreadable
import com.oddlyclever.kgit.unwritable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EISDIR
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.EPERM

/** The device's files through [calls], on Apple's systems and on Linux. */
internal class PosixDisk(private val calls: PosixCalls) : WritableGitStorage {
    override suspend fun realPath(path: String): String? = withContext(Dispatchers.IO) {
        var error = 0
        calls.realPath(path) { error = it } ?: missing(path, error)
    }

    override suspend fun kind(path: String): StorageKind? = withContext(Dispatchers.IO) {
        val stat = calls.stat(path, follow = false)
        if (stat.error != 0) missing(path, stat.error) else stat.kind
    }

    override suspend fun stat(path: String): FileStat? = withContext(Dispatchers.IO) {
        val stat = calls.stat(path, follow = false)
        if (stat.error != 0) return@withContext missing(path, stat.error)
        val kind = stat.kind
        FileStat(
            kind = kind,
            size = stat.size,
            modified = stat.modified,
            changed = stat.changed,
            executable = if (kind == StorageKind.File) stat.mode and 0b001_000_000 != 0 else null,
            device = stat.device,
            inode = stat.inode,
            user = stat.user,
            group = stat.group,
        )
    }

    override suspend fun linkTarget(path: String): String? = withContext(Dispatchers.IO) { calls.linkTarget(path) }

    override suspend fun list(path: String): List<String> = withContext(Dispatchers.IO) {
        val found = calls.list(path)
        when {
            !found.opened -> missing<List<String>>(path, found.error).orEmpty()
            found.error != 0 -> unreadable(path, calls.reason(found.error))
            else -> found.names.filter { it != "." && it != ".." }
        }
    }

    override suspend fun open(path: String): GitFile? = withContext(Dispatchers.IO) {
        // Asked first, and following links, because opening a pipe would wait for whoever writes to it.
        val there = calls.stat(path, follow = true)
        if (there.error != 0) return@withContext missing(path, there.error)
        if (there.kind != StorageKind.File) return@withContext null
        val descriptor = calls.openToRead(path)
        if (descriptor < 0) return@withContext missing(path, -descriptor)
        val opened = calls.stat(descriptor)
        if (opened.error != 0) {
            calls.close(descriptor)
            unreadable(path, calls.reason(opened.error))
        }
        PosixFile(calls, path, descriptor, opened.size)
    }

    override suspend fun makeDirectory(path: String): Unit = withContext(Dispatchers.IO) { makeDirectories(path) }

    private fun makeDirectories(path: String) {
        when (val error = -calls.makeDirectory(path, MODE_DIRECTORY)) {
            0 -> return
            EEXIST -> if (directoryAt(path)) return else unwritable(path, "a file is there")
            ENOENT -> {
                val parent = Paths.parent(path) ?: unwritable(path, calls.reason(ENOENT))
                makeDirectories(parent)
                val again = -calls.makeDirectory(path, MODE_DIRECTORY)
                if (again != 0 && !(again == EEXIST && directoryAt(path))) unwritable(path, calls.reason(again))
            }
            else -> unwritable(path, calls.reason(error))
        }
    }

    private fun directoryAt(path: String): Boolean =
        calls.stat(path, follow = true).let { it.error == 0 && it.kind == StorageKind.Directory }

    override suspend fun create(path: String): GitOutput = withContext(Dispatchers.IO) {
        // Only where nothing is, links among what is: that is what makes a lock file a lock.
        val descriptor = calls.createNew(path, MODE_FILE)
        if (descriptor < 0) unwritable(path, thereAlready(-descriptor))
        PosixOutput(calls, path, descriptor)
    }

    override suspend fun setExecutable(path: String, executable: Boolean): Boolean = withContext(Dispatchers.IO) {
        val stat = calls.stat(path, follow = false)
        if (stat.error != 0) unwritable(path, calls.reason(stat.error))
        val mode = stat.mode and 0b111_111_111
        // As git does: run by whoever may read it.
        val next = if (executable) mode or ((mode and 0b100_100_100) shr 2) else mode and 0b001_001_001.inv()
        if (next != mode) {
            val error = -calls.changeMode(path, next)
            if (error != 0) unwritable(path, calls.reason(error))
        }
        true
    }

    override suspend fun makeLink(path: String, target: String): Boolean = withContext(Dispatchers.IO) {
        val error = -calls.link(path, target)
        if (error != 0) unwritable(path, thereAlready(error))
        true
    }

    override suspend fun move(from: String, to: String): Unit = withContext(Dispatchers.IO) {
        val error = -calls.rename(from, to)
        if (error != 0) unwritable(to, calls.reason(error))
    }

    override suspend fun remove(path: String): Unit = withContext(Dispatchers.IO) {
        val error = -calls.unlink(path)
        when {
            error == 0 || error == ENOENT || error == ENOTDIR -> {}
            (error == EISDIR || error == EPERM) && directoryAt(path) -> {
                val failure = -calls.removeDirectory(path)
                if (failure != 0) unwritable(path, calls.reason(failure))
            }
            else -> unwritable(path, calls.reason(error))
        }
    }

    private fun thereAlready(error: Int): String? = if (error == EEXIST) "something is there already" else calls.reason(error)

    /** Null when a call failed with [error] because nothing is at [path]; any other failure is thrown. */
    private fun <T> missing(path: String, error: Int): T? =
        if (error == ENOENT || error == ENOTDIR) null else unreadable(path, calls.reason(error))

    // Whatever the process's umask leaves of these, as git's own files.
    private companion object {
        const val MODE_FILE = 0b110_110_110
        const val MODE_DIRECTORY = 0b111_111_111
    }
}

private class PosixOutput(private val calls: PosixCalls, private val path: String, private var descriptor: Int) : GitOutput {
    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
        if (from == to) return
        withContext(Dispatchers.IO) {
            var done = from
            while (done < to) {
                val wrote = calls.write(descriptor, bytes, done, to)
                if (wrote > 0) done += wrote else if (wrote != -EINTR) unwritable(path, calls.reason(-wrote))
            }
        }
    }

    override suspend fun close() {
        val open = descriptor
        descriptor = -1
        if (open < 0) return
        withContext(Dispatchers.IO) {
            val error = -calls.sync(open)
            calls.close(open)
            if (error != 0) unwritable(path, calls.reason(error))
        }
    }
}

private class PosixFile(private val calls: PosixCalls, private val path: String, private var descriptor: Int, override val size: Long) : GitFile {
    override suspend fun read(position: Long, count: Int): ByteArray {
        val wanted = minOf(count.toLong(), maxOf(0, size - position)).toInt()
        if (wanted == 0) return ByteArray(0)
        return withContext(Dispatchers.IO) {
            val bytes = ByteArray(wanted)
            var done = 0
            while (done < wanted) {
                val got = calls.read(descriptor, position + done, bytes, done, wanted)
                if (got == 0) break
                if (got > 0) done += got else if (got != -EINTR) unreadable(path, calls.reason(-got))
            }
            if (done < wanted) bytes.copyOf(done) else bytes
        }
    }

    override suspend fun close() {
        val open = descriptor
        descriptor = -1
        if (open >= 0) withContext(Dispatchers.IO) { calls.close(open) }
    }
}

/** Decodes [encoding] with the system's iconv, or null where it does not know it: tried, as git's own conversion tries it. */
internal fun iconvDecoder(encoding: String, calls: PosixCalls): ((ByteArray) -> String?)? =
    if (!calls.decodes(encoding)) null else { bytes -> if (bytes.isEmpty()) "" else calls.decode(encoding, bytes)?.decodeToString() }
