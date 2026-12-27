package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.FileStat
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitOutput
import com.oddlyclever.kgit.WritableGitStorage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A file on its way down, in a file of its own that no other download writes. What arrived is left there when the
 * download ends early, however it does, for the next one to copy and go on from.
 */
internal class LfsPart private constructor(
    private val storage: WritableGitStorage,
    private val pointer: LfsPointer,
    private val path: String,
    private val place: String,
    /** What earlier downloads left, as each was when this one began. */
    private val earlier: List<Pair<String, FileStat>>,
    private val count: suspend (Long) -> Unit,
) {
    private var output: GitOutput? = null
    private var sha = Sha256()

    /** The one of [earlier] gone on from, and how much of it there is. */
    private var source: String? = null
    private var had = 0L

    /** How much of the file is here. */
    var size = 0L
        private set

    suspend fun write(bytes: ByteArray) {
        if (size + bytes.size > pointer.size) throw wrong("the server sent more than the ${pointer.size} bytes it has")
        val into = output ?: storage.create(path).also { output = it }
        sha.update(bytes)
        into.write(bytes)
        size += bytes.size
        count(bytes.size.toLong())
    }

    /** Lets go of what is here, for a server that sends the file from its start. */
    suspend fun restart() {
        drop()
        count(-size)
        sha = Sha256()
        size = 0
    }

    /** Keeps the file, now that all of it is here. */
    suspend fun finish() {
        if (size < pointer.size) throw TryAgain(GitException(GitFailure.Damaged, "the server sent $size bytes of its ${pointer.size}"))
        if (sha.hex() != pointer.oid) throw wrong("what the server sent is not the file its pointer names")
        output?.close()
        storage.makeDirectory(place.substringBeforeLast('/'))
        // Over one that is there already, which may have been damaged since.
        storage.move(path, place)
        output = null
        for ((path, stat) in earlier) forget(path, stat)
    }

    /** Ends a download that did not finish. Gives whether more of the file is kept for the next than was before. */
    suspend fun leave(): Boolean = withContext(NonCancellable) {
        val kept = size > had && output != null && runCatching { output?.close() }.isSuccess
        if (kept) {
            output = null
            for ((path, stat) in earlier) if (stat.size <= size) forget(path, stat)
        } else {
            drop()
        }
        count(-size)
        kept
    }

    /** What is here is not the file. Where part of it was left by an earlier download, that may be why, and another try is worth it. */
    private suspend fun wrong(why: String): Exception {
        val error = GitException(GitFailure.Damaged, why)
        val from = source
        drop()
        if (from == null) return error
        for ((path, stat) in earlier) if (path == from) forget(path, stat)
        return TryAgain(error)
    }

    private suspend fun drop() {
        if (output == null) return
        runCatching { output?.close() }
        runCatching { storage.remove(path) }
        output = null
    }

    /** Removes what an earlier download left, unless it has changed since: then another program is at it still. */
    private suspend fun forget(path: String, was: FileStat) {
        runCatching {
            val now = storage.stat(path)
            if (now != null && now.size == was.size && now.modified == was.modified) storage.remove(path)
        }
    }

    companion object {
        suspend fun of(
            storage: WritableGitStorage,
            pointer: LfsPointer,
            path: String,
            place: String,
            earlier: List<Pair<String, FileStat>>,
            count: suspend (Long) -> Unit,
        ): LfsPart {
            val part = LfsPart(storage, pointer, path, place, earlier, count)
            val (from, stat) = earlier.filter { it.second.size in 1..pointer.size }.maxByOrNull { it.second.size } ?: return part
            val file = storage.open(from) ?: return part
            try {
                part.source = from
                part.had = stat.size
                while (part.size < stat.size) {
                    val bytes = file.read(part.size, minOf(PART.toLong(), stat.size - part.size).toInt())
                    if (bytes.isEmpty()) break
                    part.write(bytes)
                }
            } catch (e: Throwable) {
                part.leave()
                throw e
            } finally {
                withContext(NonCancellable) { file.close() }
            }
            return part
        }
    }
}
