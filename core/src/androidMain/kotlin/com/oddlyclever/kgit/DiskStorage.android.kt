package com.oddlyclever.kgit

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

actual fun diskStorage(): WritableGitStorage = AndroidDisk

/** Over `java.io`, since `java.nio.file` reached Android only in version 8. */
private object AndroidDisk : WritableGitStorage {
    override suspend fun realPath(path: String): String? = reading(path) { file ->
        file.canonicalPath.takeIf { file.exists() }
    }

    override suspend fun stat(path: String): FileStat? {
        val kind = kind(path) ?: return null
        return reading(path) { file ->
            posix?.let { lstat ->
                try {
                    lstat(file, kind)
                } catch (e: android.system.ErrnoException) {
                    if (e.errno == android.system.OsConstants.ENOENT) null else unreadable(path, e.message, e)
                }
            } ?: FileStat(
                kind = kind,
                size = if (kind == StorageKind.File) file.length() else 0,
                modified = file.lastModified() * 1_000_000L,
                executable = if (kind == StorageKind.File) file.canExecute() else null,
            )
        }
    }

    override suspend fun linkTarget(path: String): String? = reading(path) { file ->
        if (kindOf(file) == StorageKind.SymbolicLink) runCatching { android.system.Os.readlink(file.path) }.getOrNull() else null
    }

    /** The system's own `lstat`, which a test on the JVM, with Android's classes as stubs, does not have. */
    private val posix: ((File, StorageKind) -> FileStat)? = try {
        android.system.Os.lstat("/")
        val read: (File, StorageKind) -> FileStat = { file, kind ->
            val s = android.system.Os.lstat(file.path)
            val nanos = android.os.Build.VERSION.SDK_INT >= 27
            FileStat(
                kind = kind,
                size = s.st_size,
                modified = if (nanos) s.st_mtim.tv_sec * 1_000_000_000L + s.st_mtim.tv_nsec else s.st_mtime * 1_000_000_000L,
                changed = if (nanos) s.st_ctim.tv_sec * 1_000_000_000L + s.st_ctim.tv_nsec else s.st_ctime * 1_000_000_000L,
                executable = if (kind == StorageKind.File) s.st_mode and 0b001_000_000 != 0 else null,
                device = s.st_dev,
                inode = s.st_ino,
                user = s.st_uid,
                group = s.st_gid,
            )
        }
        read
    } catch (_: Throwable) {
        null
    }

    private fun kindOf(file: File): StorageKind? = when {
        isLink(file) -> StorageKind.SymbolicLink
        file.isDirectory -> StorageKind.Directory
        file.isFile -> StorageKind.File
        file.exists() -> StorageKind.Other
        else -> null
    }

    override suspend fun kind(path: String): StorageKind? = reading(path) { file ->
        when {
            isLink(file) -> StorageKind.SymbolicLink
            file.isDirectory -> StorageKind.Directory
            file.isFile -> StorageKind.File
            file.exists() -> StorageKind.Other
            // Listed and not there: a link to nothing, which a canonical path does not always show.
            file.absoluteFile.parentFile?.list()?.contains(file.name) == true -> StorageKind.SymbolicLink
            else -> null
        }
    }

    override suspend fun list(path: String): List<String> = reading(path) { file ->
        file.list()?.toList() ?: if (file.isDirectory) unreadable(path, "the directory could not be listed") else null
    }.orEmpty()

    override suspend fun open(path: String): GitFile? = reading(path) { file ->
        // Asked first, because opening a pipe would wait for whoever writes to it.
        if (file.isFile) AndroidFile(path, FileInputStream(file)) else null
    }

    override suspend fun makeDirectory(path: String) = writing(path) { file ->
        if (!file.isDirectory && !file.mkdirs() && !file.isDirectory) unwritable(path, if (file.exists()) "a file is there" else "the directory could not be made")
    }

    override suspend fun create(path: String): GitOutput = writing(path) { file ->
        // Made first, and only when nothing is there, which opening alone cannot promise.
        if (!file.createNewFile()) unwritable(path, "something is there already")
        AndroidOutput(path, FileOutputStream(file))
    }

    // rename(2) beneath, which replaces what is at the other end in one step.
    override suspend fun move(from: String, to: String) = writing(to) { file ->
        if (!File(from).renameTo(file)) unwritable(to, "$from could not be moved there")
    }

    override suspend fun setExecutable(path: String, executable: Boolean): Boolean = withContext(Dispatchers.IO) {
        val file = File(path)
        if (!file.exists()) unwritable(path, "nothing is there")
        file.setExecutable(executable, false) || file.canExecute() == executable
    }

    override suspend fun makeLink(path: String, target: String): Boolean = withContext(Dispatchers.IO) {
        try {
            android.system.Os.symlink(target, path)
            true
        } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.EEXIST) unwritable(path, "something is there already", e) else unwritable(path, e.message, e)
        } catch (_: RuntimeException) {
            // Android's classes as stubs, in a test on the JVM.
            false
        }
    }

    override suspend fun remove(path: String) = writing(path) { file ->
        if (!file.delete() && (file.exists() || isLink(file))) unwritable(path, if (file.isDirectory) "the directory is not empty" else null)
    }

    private suspend fun <T> writing(path: String, write: (File) -> T): T = withContext(Dispatchers.IO) {
        try {
            write(File(path))
        } catch (e: IOException) {
            unwritable(path, e.message, e)
        }
    }

    /**
     * Whether [file] is a symbolic link: the system's `lstat` says where it can be called, and otherwise a link's
     * canonical path is not its own name in its directory's canonical path. A link that leads to itself, which newer
     * Android refuses to make canonical, is a link.
     */
    private fun isLink(file: File): Boolean {
        if (posix != null) {
            try {
                return android.system.OsConstants.S_ISLNK(android.system.Os.lstat(file.path).st_mode)
            } catch (_: android.system.ErrnoException) {
                // Not there: the checks below say what they can.
            }
        }
        return try {
            isLinkByPath(file)
        } catch (_: java.io.IOException) {
            true
        }
    }

    /** `java.io` cannot ask, but a link's canonical path is not its own name in its directory's canonical path. */
    private fun isLinkByPath(file: File): Boolean {
        val parent = file.absoluteFile.parentFile ?: return false
        if (file.name == "." || file.name == "..") return false
        val here = File(parent.canonicalFile, file.name)
        // Storage that ignores case answers with the name as it was written, which is no link.
        return !here.canonicalPath.equals(here.absolutePath, ignoreCase = true)
    }

    private suspend fun <T> reading(path: String, read: (File) -> T?): T? = withContext(Dispatchers.IO) {
        try {
            read(File(path))
        } catch (e: IOException) {
            unreadable(path, e.message, e)
        }
    }
}

private class AndroidOutput(private val path: String, private val stream: FileOutputStream) : GitOutput {
    private var closed = false

    override suspend fun write(bytes: ByteArray, from: Int, to: Int) = withContext(Dispatchers.IO) {
        try {
            stream.write(bytes, from, to - from)
        } catch (e: IOException) {
            unwritable(path, e.message, e)
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        if (closed) return@withContext
        closed = true
        try {
            stream.fd.sync()
        } catch (e: IOException) {
            unwritable(path, e.message, e)
        } finally {
            stream.close()
        }
    }
}

private class AndroidFile(private val path: String, private val stream: FileInputStream) : GitFile {
    private val channel = stream.channel
    override val size: Long = channel.size()

    override suspend fun read(position: Long, count: Int): ByteArray {
        val wanted = minOf(count.toLong(), maxOf(0, size - position)).toInt()
        if (wanted == 0) return ByteArray(0)
        return withContext(Dispatchers.IO) {
            val buffer = ByteBuffer.allocate(wanted)
            try {
                while (buffer.hasRemaining()) if (channel.read(buffer, position + buffer.position()) < 0) break
            } catch (e: IOException) {
                unreadable(path, e.message, e)
            }
            if (buffer.hasRemaining()) buffer.array().copyOf(buffer.position()) else buffer.array()
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) { stream.close() }
}
