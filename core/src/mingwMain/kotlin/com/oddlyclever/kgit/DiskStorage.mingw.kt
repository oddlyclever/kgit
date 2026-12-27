@file:OptIn(ExperimentalForeignApi::class)

package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Paths
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.windows.CREATE_NEW
import platform.windows.FILETIME
import platform.windows.GET_FILEEX_INFO_LEVELS
import platform.windows.GetFileAttributesExW
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.DELETE
import platform.windows.DeleteFileW
import platform.windows.ERROR_ALREADY_EXISTS
import platform.windows.ERROR_DIRECTORY
import platform.windows.ERROR_FILE_EXISTS
import platform.windows.ERROR_FILE_NOT_FOUND
import platform.windows.ERROR_HANDLE_EOF
import platform.windows.ERROR_INVALID_NAME
import platform.windows.ERROR_NO_MORE_FILES
import platform.windows.ERROR_PATH_NOT_FOUND
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_ATTRIBUTE_REPARSE_POINT
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.FlushFileBuffers
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetFileAttributesW
import platform.windows.GetFileSizeEx
import platform.windows.GetFullPathNameW
import platform.windows.GetLastError
import platform.windows.GetModuleHandleW
import platform.windows.GetProcAddress
import platform.windows.HANDLE
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.LARGE_INTEGER
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MOVEFILE_WRITE_THROUGH
import platform.windows.MoveFileExW
import platform.windows.OPEN_EXISTING
import platform.windows.OVERLAPPED
import platform.windows.ReadFile
import platform.windows.RemoveDirectoryW
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WriteFile

actual fun diskStorage(): WritableGitStorage = WindowsDisk

// The reparse points that lead somewhere else. Others, such as a cloud drive's files, are read like any file.
private const val SYMBOLIC_LINK = 0xA000000Cu
private const val MOUNT_POINT = 0xA0000003u

/** Windows' own limit on a path's length is lifted by this prefix, which needs the path whole and with backslashes. */
private const val LONG = "\\\\?\\"
private const val LONGEST_PLAIN = 240

private object WindowsDisk : WritableGitStorage {
    override suspend fun realPath(path: String): String? = reading(path) { full ->
        val (attributes, error) = attempt({ it == INVALID_FILE_ATTRIBUTES }) { GetFileAttributesW(native(full)) }
        if (attributes == INVALID_FILE_ATTRIBUTES) missing(path, error) else full.replace('\\', '/').trimEnd('/').let { if (it.endsWith(':')) "$it/" else it }
    }

    override suspend fun stat(path: String): FileStat? {
        val kind = kind(path) ?: return null
        return reading(path) { full ->
            memScoped {
                val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
                val (done, error) = attempt({ it == 0 }) { GetFileAttributesExW(native(full), GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) }
                if (done == 0) return@memScoped missing(path, error)
                fun FILETIME.nanos(): Long = (((dwHighDateTime.toLong() shl 32) or dwLowDateTime.toLong()) - EPOCH_FILETIME) * 100
                FileStat(
                    kind = kind,
                    size = if (kind == StorageKind.File) (data.nFileSizeHigh.toLong() shl 32) or data.nFileSizeLow.toLong() else 0,
                    modified = data.ftLastWriteTime.nanos(),
                    changed = data.ftCreationTime.nanos(),
                )
            }
        }
    }

    override suspend fun kind(path: String): StorageKind? = reading(path) { full ->
        memScoped {
            val (attributes, error) = attempt({ it == INVALID_FILE_ATTRIBUTES }) { GetFileAttributesW(native(full)) }
            if (attributes == INVALID_FILE_ATTRIBUTES) return@memScoped missing(path, error)
            if (attributes and FILE_ATTRIBUTE_REPARSE_POINT.convert() != 0u) {
                val found = alloc<WIN32_FIND_DATAW>()
                val (search, failure) = attempt({ it == INVALID_HANDLE_VALUE }) { FindFirstFileW(native(full), found.ptr) }
                if (search == INVALID_HANDLE_VALUE) return@memScoped missing(path, failure)
                FindClose(search)
                if (found.dwReserved0 == SYMBOLIC_LINK || found.dwReserved0 == MOUNT_POINT) return@memScoped StorageKind.SymbolicLink
            }
            if (attributes and FILE_ATTRIBUTE_DIRECTORY.convert() != 0u) StorageKind.Directory else StorageKind.File
        }
    }

    override suspend fun list(path: String): List<String> = reading(path) { full ->
        memScoped {
            val found = alloc<WIN32_FIND_DATAW>()
            val (search, error) = attempt({ it == INVALID_HANDLE_VALUE }) { FindFirstFileW(native(full.trimEnd('\\') + "\\*"), found.ptr) }
            if (search == INVALID_HANDLE_VALUE) return@memScoped missing(path, error)
            try {
                buildList {
                    while (true) {
                        val name = found.cFileName.toKString()
                        if (name != "." && name != "..") add(name)
                        val (more, error) = attempt({ it == 0 }) { FindNextFileW(search, found.ptr) }
                        if (more != 0) continue
                        if (error != ERROR_NO_MORE_FILES) unreadable(path, reason(error))
                        break
                    }
                }
            } finally {
                FindClose(search)
            }
        }
    }.orEmpty()

    override suspend fun open(path: String): GitFile? = reading(path) { full ->
        val (attributes, error) = attempt({ it == INVALID_FILE_ATTRIBUTES }) { GetFileAttributesW(native(full)) }
        if (attributes == INVALID_FILE_ATTRIBUTES) return@reading missing(path, error)
        if (attributes and FILE_ATTRIBUTE_DIRECTORY.convert() != 0u) return@reading null
        // Shared with everything, so git can replace or remove the file while it is open here.
        val shared = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt()
        val (handle, failure) = attempt({ it == INVALID_HANDLE_VALUE || it == null }) {
            CreateFileW(native(full), GENERIC_READ.convert(), shared, null, OPEN_EXISTING.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
        }
        if (handle == INVALID_HANDLE_VALUE || handle == null) return@reading missing(path, failure)
        memScoped {
            val size = alloc<LARGE_INTEGER>()
            val (sized, sizeError) = attempt({ it == 0 }) { GetFileSizeEx(handle, size.ptr) }
            if (sized == 0) {
                CloseHandle(handle)
                unreadable(path, reason(sizeError))
            }
            WindowsFile(path, handle, size.QuadPart)
        }
    }

    override suspend fun makeDirectory(path: String): Unit = writing(path) { full -> makeDirectories(path, full) }

    private fun makeDirectories(path: String, full: String) {
        val (made, error) = attempt({ it == 0 }) { CreateDirectoryW(native(full), null) }
        if (made != 0) return
        when (error) {
            ERROR_ALREADY_EXISTS -> if (directoryAt(full)) return else unwritable(path, "a file is there")
            ERROR_PATH_NOT_FOUND -> {
                val parent = full.trimEnd('\\').substringBeforeLast('\\', "")
                if (parent.isEmpty() || parent.endsWith(':')) unwritable(path, reason(error))
                makeDirectories(path, parent)
                val (again, failure) = attempt({ it == 0 }) { CreateDirectoryW(native(full), null) }
                if (again == 0 && !(failure == ERROR_ALREADY_EXISTS && directoryAt(full))) unwritable(path, reason(failure))
            }
            else -> unwritable(path, reason(error))
        }
    }

    private fun directoryAt(full: String): Boolean {
        val attributes = GetFileAttributesW(native(full))
        return attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_DIRECTORY.convert() != 0u
    }

    override suspend fun create(path: String): GitOutput = writing(path) { full ->
        // CREATE_NEW: only where nothing is, which is what makes a lock file a lock. Shared for reading and removing, as
        // git's own files are, so that a reader is never refused.
        val shared = (FILE_SHARE_READ or FILE_SHARE_DELETE).toUInt()
        val (handle, error) = attempt({ it == INVALID_HANDLE_VALUE || it == null }) {
            CreateFileW(native(full), GENERIC_WRITE.convert(), shared, null, CREATE_NEW.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
        }
        if (handle == INVALID_HANDLE_VALUE || handle == null) unwritable(path, if (error == ERROR_FILE_EXISTS) "something is there already" else reason(error))
        WindowsOutput(path, handle)
    }

    override suspend fun move(from: String, to: String): Unit = writing(to) { full ->
        if (renamedPosixLike(native(full(from)), native(full))) return@writing
        val (moved, error) = attempt({ it == 0 }) { MoveFileExW(native(full(from)), native(full), (MOVEFILE_REPLACE_EXISTING or MOVEFILE_WRITE_THROUGH).convert()) }
        if (moved == 0) unwritable(to, reason(error))
    }

    /**
     * Renames with POSIX semantics, as git for Windows does where it can: the file at [to] is replaced even while
     * another program has it open, which keeps reading what it had, as on every other system. Windows 10 1709 and later,
     * on NTFS; false where that is not to be had, for [MoveFileExW] to try.
     */
    private fun renamedPosixLike(from: String, to: String): Boolean = memScoped {
        val set = setFileInformation ?: return@memScoped false
        val shared = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt()
        val handle = CreateFileW(from, DELETE.convert(), shared, null, OPEN_EXISTING.convert(), FILE_ATTRIBUTE_NORMAL.convert(), null)
        if (handle == INVALID_HANDLE_VALUE || handle == null) return@memScoped false
        try {
            // FILE_RENAME_INFO for FileRenameInfoEx: flags, a root handle, the name's length in bytes, then the name.
            val name = to
            val nameBytes = name.length * 2
            val size = RENAME_NAME_AT + nameBytes + 2
            val info = allocArray<ByteVar>(size)
            for (i in 0 until size) info[i] = 0
            val flags = RENAME_REPLACE_IF_EXISTS or RENAME_POSIX_SEMANTICS
            for (i in 0 until 4) info[i] = (flags shr (8 * i)).toByte()
            for (i in 0 until 4) info[RENAME_LENGTH_AT + i] = (nameBytes shr (8 * i)).toByte()
            name.forEachIndexed { i, char ->
                info[RENAME_NAME_AT + 2 * i] = char.code.toByte()
                info[RENAME_NAME_AT + 2 * i + 1] = (char.code shr 8).toByte()
            }
            set(handle, FILE_RENAME_INFO_EX, info, size.toUInt()) != 0
        } finally {
            CloseHandle(handle)
        }
    }

    /** SetFileInformationByHandle, looked up rather than linked, as the class it is given here is newer than the headers Kotlin has. */
    private val setFileInformation: CPointer<CFunction<(HANDLE?, Int, COpaquePointer?, UInt) -> Int>>? by lazy {
        GetModuleHandleW("kernel32.dll")?.let { GetProcAddress(it, "SetFileInformationByHandle") }?.reinterpret()
    }

    override suspend fun remove(path: String): Unit = writing(path) { full ->
        val attributes = GetFileAttributesW(native(full))
        if (attributes == INVALID_FILE_ATTRIBUTES) return@writing
        val directory = attributes and FILE_ATTRIBUTE_DIRECTORY.convert() != 0u
        val (removed, error) = attempt({ it == 0 }) { if (directory) RemoveDirectoryW(native(full)) else DeleteFileW(native(full)) }
        if (removed == 0 && error != ERROR_FILE_NOT_FOUND && error != ERROR_PATH_NOT_FOUND) unwritable(path, reason(error))
    }

    private suspend fun <T> writing(path: String, write: (String) -> T): T = withContext(Dispatchers.IO) {
        if (Paths.namesWindowsDevice(path)) unwritable(path, "it names a device")
        write(full(path))
    }

    private suspend fun <T> reading(path: String, read: (String) -> T?): T? = withContext(Dispatchers.IO) {
        if (Paths.namesWindowsDevice(path)) null else read(full(path))
    }

    private fun full(path: String): String = memScoped {
        val text = path.replace('/', '\\')
        val length = GetFullPathNameW(text, 0u, null, null)
        if (length == 0u) return@memScoped text
        val buffer = allocArray<UShortVar>(length.toInt())
        GetFullPathNameW(text, length, buffer, null)
        buffer.toKString()
    }

    private fun native(full: String): String = when {
        full.length < LONGEST_PLAIN || full.startsWith(LONG) -> full
        full.startsWith("\\\\") -> LONG + "UNC" + full.substring(1)
        else -> LONG + full
    }

    /** Null when a call failed with [error] because nothing is at [path]; any other failure is thrown. */
    private fun <T> missing(path: String, error: Int): T? = when (error) {
        ERROR_FILE_NOT_FOUND, ERROR_PATH_NOT_FOUND, ERROR_INVALID_NAME, ERROR_DIRECTORY -> null
        else -> unreadable(path, reason(error))
    }
}

private class WindowsOutput(private val path: String, private var handle: HANDLE?) : GitOutput {
    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
        if (from == to) return
        withContext(Dispatchers.IO) {
            memScoped {
                val wrote = alloc<UIntVar>()
                bytes.usePinned { pinned ->
                    var done = from
                    while (done < to) {
                        val (written, error) = attempt({ it == 0 }) { WriteFile(handle, pinned.addressOf(done), (to - done).toUInt(), wrote.ptr, null) }
                        if (written == 0) unwritable(path, reason(error))
                        done += wrote.value.toInt()
                    }
                }
            }
        }
    }

    override suspend fun close() {
        val open = handle ?: return
        handle = null
        withContext(Dispatchers.IO) {
            val (flushed, error) = attempt({ it == 0 }) { FlushFileBuffers(open) }
            CloseHandle(open)
            if (flushed == 0) unwritable(path, reason(error))
        }
    }
}

private class WindowsFile(private val path: String, private var handle: HANDLE?, override val size: Long) : GitFile {
    override suspend fun read(position: Long, count: Int): ByteArray {
        val wanted = minOf(count.toLong(), maxOf(0, size - position)).toInt()
        if (wanted == 0) return ByteArray(0)
        return withContext(Dispatchers.IO) {
            val bytes = ByteArray(wanted)
            var done = 0
            memScoped {
                val got = alloc<UIntVar>()
                val where = alloc<OVERLAPPED>()
                bytes.usePinned { pinned ->
                    while (done < wanted) {
                        val from = position + done
                        where.Internal = 0u
                        where.InternalHigh = 0u
                        where.Offset = from.toUInt()
                        where.OffsetHigh = (from ushr 32).toUInt()
                        where.hEvent = null
                        val (read, error) = attempt({ it == 0 }) { ReadFile(handle, pinned.addressOf(done), (wanted - done).toUInt(), got.ptr, where.ptr) }
                        if (read == 0) {
                            if (error == ERROR_HANDLE_EOF) break
                            unreadable(path, reason(error))
                        }
                        if (got.value == 0u) break
                        done += got.value.toInt()
                    }
                }
            }
            if (done < wanted) bytes.copyOf(done) else bytes
        }
    }

    override suspend fun close() {
        val open = handle ?: return
        handle = null
        withContext(Dispatchers.IO) { CloseHandle(open) }
    }
}

private fun reason(error: Int): String = "Windows error $error"

/**
 * What [call] returned, and Windows' error for it when [failed] says it failed, read at once. Kotlin/Native's runtime
 * can clear that error between the call and the reading of it, when it stops the thread to collect memory; a failure
 * whose error reads as none is tried again, a few times at most, so that it is never taken for another.
 */
private inline fun <T> attempt(failed: (T) -> Boolean, call: () -> T): Pair<T, Int> {
    var tries = 0
    while (true) {
        val result = call()
        if (!failed(result)) return result to 0
        val error = GetLastError().toInt()
        if (error != 0 || ++tries == MOST_TRIES) return result to error
    }
}

private const val MOST_TRIES = 4

// FileRenameInfoEx, and its flags; FILE_RENAME_INFO as laid out for 64 bits.
private const val FILE_RENAME_INFO_EX = 22
private const val RENAME_REPLACE_IF_EXISTS = 0x1
private const val RENAME_POSIX_SEMANTICS = 0x2
private const val RENAME_LENGTH_AT = 16
private const val RENAME_NAME_AT = 20

/** 1970 in Windows' time, which counts tenths of a microsecond from 1601. */
private const val EPOCH_FILETIME = 116_444_736_000_000_000L
