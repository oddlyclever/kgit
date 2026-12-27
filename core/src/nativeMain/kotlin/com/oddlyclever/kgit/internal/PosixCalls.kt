package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.StorageKind

/**
 * The system calls kgit's files and text decoding are made of on Apple's systems and on Linux, which each has in its
 * own source set: the calls are the same, but not every type and field in them is, so code the two share cannot make
 * them. What is done with them is once, in [PosixDisk] and [iconvDecoder]. Windows has neither, and its own code for both.
 *
 * A call that fails gives its `errno`, read at once, below zero: nothing between the two can change it.
 */
internal interface PosixCalls {
    /** The path with every link followed, or null and [failed] told why. */
    fun realPath(path: String, failed: (Int) -> Unit): String?

    /** What is at [path]: a link itself, or with [follow], what it leads to. */
    fun stat(path: String, follow: Boolean): PosixStat
    fun stat(descriptor: Int): PosixStat

    /** The target of the link at [path], or null where it cannot be read. */
    fun linkTarget(path: String): String?

    /** The names in the directory at [path], `.` and `..` among them. */
    fun list(path: String): PosixNames

    fun openToRead(path: String): Int

    /** Creates a file that nothing may be in the place of, a link included, and opens it for writing. */
    fun createNew(path: String, mode: Int): Int
    fun makeDirectory(path: String, mode: Int): Int
    fun changeMode(path: String, mode: Int): Int
    fun link(path: String, target: String): Int
    fun rename(from: String, to: String): Int
    fun unlink(path: String): Int
    fun removeDirectory(path: String): Int

    /** Reads into [into] from [from] up to [to], from [position] in the file. How many bytes it read; 0 at the end. */
    fun read(descriptor: Int, position: Long, into: ByteArray, from: Int, to: Int): Int

    /** Writes [bytes] from [from] up to [to]. How many it wrote, which may be fewer. */
    fun write(descriptor: Int, bytes: ByteArray, from: Int, to: Int): Int
    fun sync(descriptor: Int): Int
    fun close(descriptor: Int): Int

    /** What the system says of an `errno`. */
    fun reason(error: Int): String?

    /** Whether iconv converts [encoding] to UTF-8. */
    fun decodes(encoding: String): Boolean

    /** [bytes] in [encoding] as UTF-8, or null where iconv cannot convert all of them. */
    fun decode(encoding: String, bytes: ByteArray): ByteArray?
}

/** What a `stat` call found. Only [error] means anything where it is not 0. */
internal class PosixStat(
    val error: Int = 0,
    /** The file's type and permissions, as `st_mode` has them. */
    val mode: Int = 0,
    val size: Long = 0,
    /** In nanoseconds since 1970, as is [changed]. */
    val modified: Long = 0,
    val changed: Long = 0,
    val device: Long = 0,
    val inode: Long = 0,
    val user: Int = 0,
    val group: Int = 0,
) {
    val kind: StorageKind
        get() = when (mode and TYPE) {
            FILE -> StorageKind.File
            DIRECTORY -> StorageKind.Directory
            LINK -> StorageKind.SymbolicLink
            else -> StorageKind.Other
        }

    // `S_IFMT` and the types within it, the same numbers on every system that has them.
    private companion object {
        const val TYPE = 0xF000
        const val FILE = 0x8000
        const val DIRECTORY = 0x4000
        const val LINK = 0xA000
    }
}

/** The names a directory holds, or the [error] that stopped them being read: [opened] says whether it came to that. */
internal class PosixNames(val names: List<String>, val error: Int = 0, val opened: Boolean = true)
