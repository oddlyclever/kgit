package com.oddlyclever.kgit

/**
 * Where a repository's files are: the one thing kgit asks of the system it runs on.
 *
 * [diskStorage] is the files of the device, [MemoryStorage] is memory, and a browser has `BrowserStorage` as well, its
 * private storage for this site. All three can be written as well, as [WritableGitStorage]. An application can supply
 * its own, to read a repository out of an archive or a database for instance; cloning and fetching need it to be
 * writable.
 *
 * A path is text with `/` between its parts on every system, Windows among them: `/home/someone/notes` or
 * `C:/Users/someone/notes`. It may hold `.` and `..`, which mean what they always do.
 *
 * Every function may be called from any thread and several at once. One that cannot read what is there throws a
 * [GitException] whose failure is [GitFailure.Storage].
 */
interface GitStorage {
    /**
     * The full path of what is at [path], with no `.` or `..` and, where the system has them, no symbolic links; null
     * when nothing is there. Two paths to one thing give the same answer.
     */
    suspend fun realPath(path: String): String?

    /** What is at [path] itself, without following a symbolic link at its end, or null when nothing is there. */
    suspend fun kind(path: String): StorageKind?

    /** The names of everything in the directory at [path], in no order, without `.` and `..`. Empty when there is no directory there. */
    suspend fun list(path: String): List<String>

    /**
     * Opens the file at [path], or returns null when there is none. The caller closes it.
     *
     * A file opened here keeps reading the bytes it had, if the system can do that, when git replaces or removes it.
     */
    suspend fun open(path: String): GitFile?

    /**
     * What is at [path] itself, without following a symbolic link at its end, and what the system says of it: enough to
     * tell, as git does, whether a file changed since it was last looked at without reading it. Null when nothing is
     * there.
     *
     * Storage that cannot say when a file changed answers 0, and kgit then reads the file each time to know; that is
     * slower, never wrong. This one answers that way for any storage that does not say more.
     */
    suspend fun stat(path: String): FileStat? {
        val kind = kind(path) ?: return null
        val size = if (kind == StorageKind.File) open(path)?.let { file -> file.size.also { file.close() } } ?: 0L else 0L
        return FileStat(kind, size)
    }

    /**
     * The path the symbolic link at [path] leads to, as the link holds it, or null when there is no link there or the
     * storage cannot read one. kgit never follows it.
     */
    suspend fun linkTarget(path: String): String? = null
}

/**
 * What a file's system says of it; see [GitStorage.stat]. git keeps these for each file in its index, and a file whose
 * size and times are unchanged is taken to be unchanged. A value the storage cannot give is 0, or null for [executable].
 */
class FileStat(
    val kind: StorageKind,
    /** How many bytes it holds; for a symbolic link, how many its target has. */
    val size: Long,
    /** When its contents last changed, in nanoseconds since 1970. */
    val modified: Long = 0,
    /** When anything about it last changed, its contents or its permissions, in nanoseconds since 1970. */
    val changed: Long = 0,
    /** Whether its owner may run it; null on storage that does not keep it, as git's `core.filemode` false. */
    val executable: Boolean? = null,
    /** The device it is on and its number there, which tell a file replaced by another apart. */
    val device: Long = 0,
    val inode: Long = 0,
    /** Who owns it, by number. */
    val user: Int = 0,
    val group: Int = 0,
) {
    override fun toString(): String = "FileStat($kind, $size bytes, modified $modified)"
}

/**
 * Storage that kgit can also write to, which cloning and fetching need. [diskStorage], [MemoryStorage] and
 * `BrowserStorage` are.
 *
 * kgit writes as git does, so that git can use the same repository meanwhile: a new file under a name of its own, then
 * moved over the one it replaces. A program stopped partway leaves the old file or the new one, never half of one.
 *
 * Every function may be called from any thread and several at once. One that cannot do what it is asked throws a
 * [GitException] whose failure is [GitFailure.Storage].
 */
interface WritableGitStorage : GitStorage {
    /** Makes a directory at [path], and those it is in. Nothing happens when there is one already. */
    suspend fun makeDirectory(path: String)

    /**
     * Makes a new, empty file at [path] and opens it to be written. The caller closes it.
     *
     * Fails when something is already at [path]: git takes a lock by creating a file, and two programs must never both
     * think they hold it. The directory [path] is in must exist.
     */
    suspend fun create(path: String): GitOutput

    /** Moves the file at [from] to [to], replacing a file that is there, in one step where the system allows. */
    suspend fun move(from: String, to: String)

    /** Removes the file, symbolic link or empty directory at [path]. Nothing happens when nothing is there. */
    suspend fun remove(path: String)

    /**
     * Lets the file at [path] be run, or not, as git does for a file it checks out; false, with nothing done, where the
     * storage keeps no such thing. git then records `core.filemode` false. This one answers false for any storage that
     * does not say otherwise.
     */
    suspend fun setExecutable(path: String, executable: Boolean): Boolean = false

    /**
     * Makes a symbolic link at [path] that leads to [target], where nothing is; false, with nothing done, where the
     * storage cannot hold one. git then records `core.symlinks` false and writes a file holding the target instead.
     * This one answers false for any storage that does not say otherwise.
     */
    suspend fun makeLink(path: String, target: String): Boolean = false
}

/** A file being written; see [WritableGitStorage.create]. */
interface GitOutput {
    /** Adds the bytes of [bytes] from [from] until [to] to the end of the file. */
    suspend fun write(bytes: ByteArray, from: Int = 0, to: Int = bytes.size)

    /**
     * Finishes the file: what was written is on the storage, as far as the system can promise, when this returns.
     * Writing afterwards is a mistake, and closing it again does nothing.
     */
    suspend fun close()
}

/** A file being read; see [GitStorage.open]. */
interface GitFile {
    /** How many bytes it held when it was opened. */
    val size: Long

    /** The [count] bytes from [position], or as many as there are before the end: none when [position] is past it. */
    suspend fun read(position: Long, count: Int): ByteArray

    /** Lets go of the file. Reading it afterwards is a mistake, and closing it again does nothing. */
    suspend fun close()
}

/** What a path leads to; see [GitStorage.kind]. */
enum class StorageKind {
    File,
    Directory,

    /** A link to somewhere else, whether or not anything is there. */
    SymbolicLink,

    /** Something that is none of these, such as a device or a pipe. kgit never opens one. */
    Other,
}

/**
 * The files of the device kgit runs on: every path the application is allowed to read and write.
 *
 * On the JVM, Android, iOS, macOS, Linux and Windows. A relative path starts at the process's current directory.
 *
 * @throws GitException [GitFailure.Unsupported] in a browser, which has no file system a page can name paths in. Use
 *   `BrowserStorage` there, or [MemoryStorage].
 */
expect fun diskStorage(): WritableGitStorage

internal fun unreadable(path: String, why: String?, cause: Throwable? = null): Nothing =
    throw GitException(GitFailure.Storage, "$path could not be read" + if (why.isNullOrBlank()) "" else ": $why", cause)

internal fun unwritable(path: String, why: String?, cause: Throwable? = null): Nothing =
    throw GitException(GitFailure.Storage, "$path could not be written" + if (why.isNullOrBlank()) "" else ": $why", cause)
