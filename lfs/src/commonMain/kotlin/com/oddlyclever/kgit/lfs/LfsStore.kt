package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.FilteredRepository
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitFile
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Where a repository keeps the files its pointers stand for: the folder `git-lfs` keeps them in, laid out as it lays it
 * out, so that each finds what the other put there. It is `lfs` in git's own directory, or where `lfs.storage` says.
 */
internal class LfsStore private constructor(private val repository: FilteredRepository, private val directory: String) {
    private fun place(pointer: LfsPointer) = "$directory/objects/${pointer.oid.substring(0, 2)}/${pointer.oid.substring(2, 4)}/${pointer.oid}"

    /** Whether a file of [pointer]'s size is there under its name. What it holds is checked when it is used. */
    suspend fun has(pointer: LfsPointer): Boolean = repository.storage.stat(place(pointer))?.let { it.kind == StorageKind.File && it.size == pointer.size } == true

    /**
     * Copies the file [pointer] stands for into [into]. False when it is not there, or what is there is something else,
     * which is found only once it has been copied.
     */
    suspend fun copy(pointer: LfsPointer, into: GitOutput): Boolean {
        if (!has(pointer)) return false
        val file = repository.storage.open(place(pointer)) ?: return false
        val read = try {
            file.pointer { into.write(it) }
        } finally {
            withContext(NonCancellable) { file.close() }
        }
        return read == pointer
    }

    /** Keeps the contents of [file], and gives the pointer that stands for them. */
    suspend fun keep(file: GitFile): LfsPointer = keep { write -> file.pointer(write) }

    /**
     * Begins to receive the file [pointer] stands for, with the most that an earlier download left of it, `git-lfs`'s
     * among them. [count] is told of bytes had, those included, and of bytes given up as a negative number.
     */
    suspend fun begin(pointer: LfsPointer, count: suspend (Long) -> Unit): LfsPart {
        val storage = writable()
        val folder = "$directory/incomplete"
        storage.makeDirectory(folder)
        // What another program is still writing may be read as well: it only ever grows.
        val earlier = storage.list(folder).filter { it == "${pointer.oid}.part" || it.startsWith("${pointer.oid}-") }
            .mapNotNull { name -> storage.stat("$folder/$name")?.takeIf { it.kind == StorageKind.File }?.let { "$folder/$name" to it } }
        val place = place(pointer)
        return LfsPart.of(storage, pointer, "$folder/${pointer.oid}-${name()}.part", place, earlier, count)
    }

    /** Refuses the file kept for [pointer] unless it is that file, all of which is read to tell. */
    suspend fun check(pointer: LfsPointer) = reading(pointer) { file ->
        if (file.pointer() != pointer) throw GitException(GitFailure.Damaged, "it is damaged on this device")
    }

    /** Gives the file [pointer] stands for to [write], a part at a time. */
    suspend fun send(pointer: LfsPointer, write: suspend (ByteArray) -> Unit) = reading(pointer) { file ->
        var at = 0L
        while (at < pointer.size) {
            val part = file.read(at, PART)
            if (part.isEmpty()) throw GitException(GitFailure.Storage, "it was cut short on this device while it was being sent")
            write(part)
            at += part.size
        }
    }

    private suspend fun reading(pointer: LfsPointer, use: suspend (GitFile) -> Unit) {
        val file = repository.storage.open(place(pointer)) ?: throw GitException(GitFailure.Storage, "it is no longer on this device")
        try {
            use(file)
        } finally {
            withContext(NonCancellable) { file.close() }
        }
    }

    /** Writes a file through what it gives [fill], and keeps it as the one [fill] says it is. */
    private suspend fun keep(fill: suspend (suspend (ByteArray) -> Unit) -> LfsPointer): LfsPointer {
        val storage = writable()
        val temporary = "$directory/tmp/kgit-${name()}"
        storage.makeDirectory("$directory/tmp")
        val output = storage.create(temporary)
        try {
            val pointer = fill { output.write(it) }
            output.close()
            val place = place(pointer)
            storage.makeDirectory(place.substringBeforeLast('/'))
            // Over one that is there already, which may have been damaged since.
            storage.move(temporary, place)
            return pointer
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                runCatching { output.close() }
                runCatching { storage.remove(temporary) }
            }
            throw e
        }
    }

    private fun writable(): WritableGitStorage = repository.storage as? WritableGitStorage
        ?: throw GitException(GitFailure.Unsupported, "The repository's storage cannot be written, so Git LFS cannot keep a file in it")

    private fun name() = Random.nextLong().toULong().toString(16)

    companion object {
        suspend fun of(repository: FilteredRepository): LfsStore {
            val set = repository.settings()["lfs.storage"]?.replace('\\', '/')?.trimEnd('/')
            val directory = when {
                set.isNullOrEmpty() -> "${repository.gitDirectory}/lfs"
                set.startsWith("/") || set.getOrNull(1) == ':' -> set
                else -> "${repository.gitDirectory}/$set"
            }
            return LfsStore(repository, directory)
        }
    }
}

internal const val PART = 256 * 1024

/** The pointer that stands for this file, read once and a part at a time, each part given to [each] as well. */
internal suspend fun GitFile.pointer(each: suspend (ByteArray) -> Unit = {}): LfsPointer {
    val sha = Sha256()
    var at = 0L
    while (true) {
        val part = read(at, PART)
        if (part.isEmpty()) return LfsPointer(sha.hex(), at)
        sha.update(part)
        each(part)
        at += part.size
    }
}
