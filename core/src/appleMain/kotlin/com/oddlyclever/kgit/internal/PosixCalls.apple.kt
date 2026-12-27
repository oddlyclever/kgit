@file:OptIn(ExperimentalForeignApi::class)

package com.oddlyclever.kgit.internal

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.iconv.iconv
import platform.iconv.iconv_close
import platform.iconv.iconv_open
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.errno
import platform.posix.set_posix_errno
import platform.posix.size_tVar

/**
 * [PosixCalls] on Apple's systems. The other's are the same but for the names of the times in `stat`: a change to one is
 * most likely one to both.
 */
internal object AppleCalls : PosixCalls {
    override fun realPath(path: String, failed: (Int) -> Unit): String? {
        val real = platform.posix.realpath(path, null)
        if (real == null) {
            failed(errno)
            return null
        }
        return try {
            real.toKString()
        } finally {
            platform.posix.free(real)
        }
    }

    override fun stat(path: String, follow: Boolean): PosixStat = memScoped {
        val stat = alloc<platform.posix.stat>()
        val done = if (follow) platform.posix.stat(path, stat.ptr) else platform.posix.lstat(path, stat.ptr)
        if (done != 0) PosixStat(error = errno) else stat.read()
    }

    override fun stat(descriptor: Int): PosixStat = memScoped {
        val stat = alloc<platform.posix.stat>()
        if (platform.posix.fstat(descriptor, stat.ptr) != 0) PosixStat(error = errno) else stat.read()
    }

    private fun platform.posix.stat.read() = PosixStat(
        mode = st_mode.toInt(),
        size = st_size,
        modified = st_mtimespec.tv_sec * 1_000_000_000L + st_mtimespec.tv_nsec,
        changed = st_ctimespec.tv_sec * 1_000_000_000L + st_ctimespec.tv_nsec,
        device = st_dev.toLong(),
        inode = st_ino.toLong(),
        user = st_uid.toInt(),
        group = st_gid.toInt(),
    )

    override fun linkTarget(path: String): String? = memScoped {
        val buffer = allocArray<ByteVar>(MOST_LINK)
        val length = platform.posix.readlink(path, buffer, MOST_LINK.convert())
        if (length < 0) null else buffer.readBytes(length.toInt()).decodeToString()
    }

    override fun list(path: String): PosixNames {
        val directory = platform.posix.opendir(path) ?: return PosixNames(emptyList(), errno, opened = false)
        try {
            val names = mutableListOf<String>()
            while (true) {
                // The end and a failure both give null: only errno tells them apart.
                set_posix_errno(0)
                val entry = platform.posix.readdir(directory) ?: return PosixNames(names, errno)
                names += entry.pointed.d_name.toKString()
            }
        } finally {
            platform.posix.closedir(directory)
        }
    }

    override fun openToRead(path: String): Int = orError(platform.posix.open(path, O_RDONLY or O_CLOEXEC))

    override fun createNew(path: String, mode: Int): Int = orError(platform.posix.open(path, O_WRONLY or O_CREAT or O_EXCL or O_CLOEXEC, mode))

    override fun makeDirectory(path: String, mode: Int): Int = orError(platform.posix.mkdir(path, mode.convert()))

    override fun changeMode(path: String, mode: Int): Int = orError(platform.posix.chmod(path, mode.convert()))

    override fun link(path: String, target: String): Int = orError(platform.posix.symlink(target, path))

    override fun rename(from: String, to: String): Int = orError(platform.posix.rename(from, to))

    override fun unlink(path: String): Int = orError(platform.posix.unlink(path))

    override fun removeDirectory(path: String): Int = orError(platform.posix.rmdir(path))

    override fun read(descriptor: Int, position: Long, into: ByteArray, from: Int, to: Int): Int =
        into.usePinned { orError(platform.posix.pread(descriptor, it.addressOf(from), (to - from).convert(), position).toInt()) }

    override fun write(descriptor: Int, bytes: ByteArray, from: Int, to: Int): Int =
        bytes.usePinned { orError(platform.posix.write(descriptor, it.addressOf(from), (to - from).convert()).toInt()) }

    override fun sync(descriptor: Int): Int = orError(platform.posix.fsync(descriptor))

    override fun close(descriptor: Int): Int = orError(platform.posix.close(descriptor))

    override fun reason(error: Int): String? = platform.posix.strerror(error)?.toKString()

    override fun decodes(encoding: String): Boolean {
        val handle = iconv_open("UTF-8", encoding)
        if (handle.toLong() == -1L) return false
        iconv_close(handle)
        return true
    }

    override fun decode(encoding: String, bytes: ByteArray): ByteArray? {
        val handle = iconv_open("UTF-8", encoding)
        if (handle.toLong() == -1L) return null
        try {
            // UTF-8 takes at most four bytes for each character, and no encoding iconv knows takes fewer than one.
            val out = ByteArray(bytes.size * 4)
            val left = bytes.usePinned { input ->
                out.usePinned { output ->
                    memScoped {
                        val from = alloc<CPointerVar<ByteVar>>().apply { value = input.addressOf(0) }
                        val fromLeft = alloc<size_tVar>().apply { value = bytes.size.convert() }
                        val to = alloc<CPointerVar<ByteVar>>().apply { value = output.addressOf(0) }
                        val toLeft = alloc<size_tVar>().apply { value = out.size.convert() }
                        val result = iconv(handle, from.ptr, fromLeft.ptr, to.ptr, toLeft.ptr)
                        if (result.toLong() == -1L || fromLeft.value.toLong() != 0L) return null
                        toLeft.value.toInt()
                    }
                }
            }
            return out.copyOf(out.size - left)
        } finally {
            iconv_close(handle)
        }
    }

    private fun orError(result: Int): Int = if (result < 0) -errno else result

    /** The longest target a symbolic link can have that kgit reads. */
    private const val MOST_LINK = 4096
}
