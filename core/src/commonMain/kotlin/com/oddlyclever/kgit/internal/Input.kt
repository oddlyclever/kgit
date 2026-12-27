package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.damaged

/** Bytes that arrive in pieces, from the network or a file. */
internal fun interface Source {
    /** Puts what has arrived, at least one byte, into [into] from [from] and before [to]; -1 when there is no more. */
    suspend fun read(into: ByteArray, from: Int, to: Int): Int
}

/** A [Source] read through a buffer, so that what was looked at need not be taken. */
internal class Input(private val source: Source, size: Int = 64 * 1024) {
    val buffer = ByteArray(size)

    /** What is buffered and not yet taken: from [start] until [end]. */
    var start = 0
        private set
    var end = 0
        private set

    val available: Int get() = end - start

    /** Reads more, keeping what is not taken; false at the end of the source. */
    suspend fun fill(): Boolean {
        if (start > 0) {
            buffer.copyInto(buffer, 0, start, end)
            end -= start
            start = 0
        }
        if (end == buffer.size) return true
        val got = source.read(buffer, end, buffer.size)
        if (got < 0) return false
        end += got
        return true
    }

    /** Makes [count] bytes available, at most the buffer's size. */
    suspend fun need(count: Int, what: () -> String) {
        while (available < count) if (!fill()) damaged("${what()} is cut short")
    }

    /** Takes [count] of the bytes available. */
    fun take(count: Int) {
        start += count
    }

    /** Takes the next byte. */
    suspend fun byte(what: () -> String): Int {
        need(1, what)
        return buffer[start++].toInt() and 0xff
    }

    /** Takes [count] bytes into a new array, any number. */
    suspend fun bytes(count: Int, what: () -> String): ByteArray {
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            if (available == 0 && !fill()) damaged("${what()} is cut short")
            val taken = minOf(available, count - done)
            buffer.copyInto(out, done, start, start + taken)
            start += taken
            done += taken
        }
        return out
    }

    /** Whether the source has ended with nothing left. */
    suspend fun atEnd(): Boolean = available == 0 && !fill()
}
