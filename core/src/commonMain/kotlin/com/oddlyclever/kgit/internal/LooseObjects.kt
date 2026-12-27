package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.ObjectKind
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.isHexDigit
import com.oddlyclever.kgit.tooLarge

/** Objects stored one to a file, `ab/cdef…` below [directory]. */
internal class LooseObjects(private val storage: GitStorage, private val directory: String, private val limits: GitLimits) {

    suspend fun contains(id: ObjectId): Boolean = storage.realPath(path(id)) != null

    /** The object, or null when it is not here. */
    suspend fun read(id: ObjectId): RawObject? {
        val path = path(id)
        val file = storage.open(path) ?: return null
        try {
            // In small pieces until the kind and size are known, and only then with room for that many bytes.
            val inflater = Inflater(MOST_HEADER + limits.maxObjectBytes.coerceAtMost(Int.MAX_VALUE - MOST_HEADER))
            var position = 0L
            var header: Header? = null
            while (!inflater.finished) {
                val piece = file.read(position, if (header == null) MOST_HEADER else PIECE)
                if (piece.isEmpty()) damaged("$path is cut short")
                position += inflater.feed(piece, 0, piece.size)
                if (header == null) {
                    header = header(inflater.output, inflater.size, path)
                    if (header != null) inflater.limit = header.end + header.size
                }
            }
            if (header == null || inflater.size != header.end + header.size) damaged("$path does not hold what it says")
            return RawObject(header.kind, inflater.output.copyOfRange(header.end, inflater.size))
        } finally {
            file.close()
        }
    }

    /** Adds to [found] the ids that begin with [prefix], which is at least 2 digits in lower case. */
    suspend fun find(prefix: String, found: MutableSet<ObjectId>) {
        val rest = prefix.substring(2)
        for (name in storage.list("$directory/${prefix.take(2)}")) {
            if (name.startsWith(rest) && name.length == ObjectId.DIGITS - 2 && name.all(Char::isHexDigit)) found += ObjectId.parse(prefix.take(2) + name)
        }
    }

    private fun path(id: ObjectId): String = id.toString().let { "$directory/${it.take(2)}/${it.substring(2)}" }

    private class Header(val kind: ObjectKind, val size: Int, val end: Int)

    /** The `kind size` and zero byte an object begins with, or null when they have not all come yet. */
    private fun header(bytes: ByteArray, size: Int, path: String): Header? {
        val end = bytes.indexOf('\u0000', 0, minOf(size, MOST_HEADER))
        if (end < 0) {
            if (size >= MOST_HEADER) damaged("$path does not begin as an object does")
            return null
        }
        val parts = bytes.decodeToString(0, end).split(' ')
        val kind = ObjectKind.ofText(parts[0])
        val length = parts.getOrNull(1)?.takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }?.toLongOrNull()
        if (kind == null || length == null || parts.size != 2) damaged("$path does not begin as an object does")
        if (length > limits.maxObjectBytes) tooLarge("$path is $length bytes, and the limit is ${limits.maxObjectBytes}")
        return Header(kind, length.toInt(), end + 1)
    }

    private companion object {
        const val MOST_HEADER = 32
        const val PIECE = 32 * 1024
    }
}
