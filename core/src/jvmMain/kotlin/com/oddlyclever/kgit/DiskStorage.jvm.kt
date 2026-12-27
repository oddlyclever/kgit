package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Paths
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

actual fun diskStorage(): WritableGitStorage = JvmDisk

private object JvmDisk : WritableGitStorage {
    private val windows = java.io.File.separatorChar == '\\'

    override suspend fun realPath(path: String): String? = reading(path) {
        val real = it.toRealPath().toString()
        if (windows) real.replace('\\', '/') else real
    }

    override suspend fun kind(path: String): StorageKind? = reading(path, ::kindOf)

    override suspend fun list(path: String): List<String> = reading(path) { directory ->
        Files.newDirectoryStream(directory).use { entries -> entries.map { it.fileName.toString() } }
    }.orEmpty()

    override suspend fun open(path: String): GitFile? = reading(path) {
        // Asked first, and following links, because opening a pipe would wait for whoever writes to it.
        if (Files.readAttributes(it, BasicFileAttributes::class.java).isRegularFile) JvmFile(path, FileChannel.open(it, StandardOpenOption.READ)) else null
    }

    override suspend fun stat(path: String): FileStat? = reading(path) { file ->
        val kind = kindOf(file)
        if (unix) {
            val a = Files.readAttributes(file, "unix:size,lastModifiedTime,ctime,ino,dev,uid,gid,mode", LinkOption.NOFOLLOW_LINKS)
            FileStat(
                kind = kind,
                size = a["size"] as Long,
                modified = (a["lastModifiedTime"] as FileTime).nanos(),
                changed = (a["ctime"] as FileTime).nanos(),
                executable = if (kind == StorageKind.File) (a["mode"] as Int) and 0b001_000_000 != 0 else null,
                device = a["dev"] as Long,
                inode = a["ino"] as Long,
                user = a["uid"] as Int,
                group = a["gid"] as Int,
            )
        } else {
            val a = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            FileStat(kind, a.size(), a.lastModifiedTime().nanos(), a.creationTime().nanos())
        }
    }

    override suspend fun linkTarget(path: String): String? = reading(path) { file ->
        if (Files.isSymbolicLink(file)) Files.readSymbolicLink(file).toString().let { if (windows) it.replace('\\', '/') else it } else null
    }

    private val unix = "unix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()

    private fun FileTime.nanos(): Long = toInstant().let { it.epochSecond * 1_000_000_000L + it.nano }

    override suspend fun makeDirectory(path: String) = writing(path) { Files.createDirectories(it); Unit }

    override suspend fun create(path: String): GitOutput = writing(path) {
        JvmOutput(path, FileChannel.open(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
    }

    override suspend fun move(from: String, to: String) = writing(to) {
        try {
            Files.move(Path.of(from), it, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(Path.of(from), it, StandardCopyOption.REPLACE_EXISTING)
        }
        Unit
    }

    override suspend fun remove(path: String) = writing(path) { Files.deleteIfExists(it); Unit }

    override suspend fun setExecutable(path: String, executable: Boolean): Boolean = if (!unix) false else writing(path) {
        val now = Files.getPosixFilePermissions(it, LinkOption.NOFOLLOW_LINKS)
        val next = now.toMutableSet()
        // As git does: run by whoever may read it.
        val pairs = listOf(
            PosixFilePermission.OWNER_READ to PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ to PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ to PosixFilePermission.OTHERS_EXECUTE,
        )
        for ((read, run) in pairs) if (executable && read in now) next += run else if (!executable) next -= run
        if (next != now) Files.setPosixFilePermissions(it, next)
        true
    }

    override suspend fun makeLink(path: String, target: String): Boolean = writing(path) {
        try {
            Files.createSymbolicLink(it, Path.of(target))
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (e: java.nio.file.FileSystemException) {
            // Windows without the privilege to make links.
            if (windows && e !is FileAlreadyExistsException) false else throw e
        }
    }

    private suspend fun <T> writing(path: String, write: (Path) -> T): T = withContext(Dispatchers.IO) {
        if (windows && Paths.namesWindowsDevice(path)) unwritable(path, "it names a device")
        try {
            write(Path.of(path))
        } catch (e: java.nio.file.InvalidPathException) {
            unwritable(path, e.message, e)
        } catch (e: FileAlreadyExistsException) {
            unwritable(path, "something is there already", e)
        } catch (e: IOException) {
            unwritable(path, e.message?.removePrefix("$path: "), e)
        }
    }

    private fun kindOf(path: Path): StorageKind {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return when {
            attributes.isSymbolicLink -> StorageKind.SymbolicLink
            attributes.isDirectory -> StorageKind.Directory
            attributes.isRegularFile -> StorageKind.File
            else -> StorageKind.Other
        }
    }

    private suspend fun <T> reading(path: String, read: (Path) -> T): T? = withContext(Dispatchers.IO) {
        if (windows && Paths.namesWindowsDevice(path)) return@withContext null
        try {
            read(Path.of(path))
        } catch (_: NoSuchFileException) {
            null
        } catch (_: NotDirectoryException) {
            null
        } catch (_: java.nio.file.InvalidPathException) {
            null
        } catch (e: IOException) {
            // A path through a file, `notes.txt/HEAD`, is a plain "Not a directory" here and not an exception of its own.
            if (throughFile(path)) null else unreadable(path, e.message?.removePrefix("$path: "), e)
        }
    }

    private fun throughFile(path: String): Boolean =
        generateSequence(Path.of(path).parent) { it.parent }.firstOrNull { Files.exists(it) }?.let { !Files.isDirectory(it) } ?: false
}

private class JvmOutput(private val path: String, private val channel: FileChannel) : GitOutput {
    override suspend fun write(bytes: ByteArray, from: Int, to: Int) = withContext(Dispatchers.IO) {
        try {
            val buffer = ByteBuffer.wrap(bytes, from, to - from)
            while (buffer.hasRemaining()) channel.write(buffer)
        } catch (e: IOException) {
            unwritable(path, e.message, e)
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        if (!channel.isOpen) return@withContext
        try {
            channel.force(true)
        } catch (e: IOException) {
            unwritable(path, e.message, e)
        } finally {
            channel.close()
        }
    }
}

private class JvmFile(private val path: String, private val channel: FileChannel) : GitFile {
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

    override suspend fun close() = withContext(Dispatchers.IO) { channel.close() }
}
