package com.oddlyclever.kgit.internal

/**
 * How much of one file's content another has, as git measures it to find renames: both cut into pieces at each
 * newline and every 64 bytes, the bytes of the pieces they share counted, against the size of the larger file. A CR
 * before a newline does not count in a text file. Written for kgit from git's description of rename detection.
 */
internal object Similarity {
    /** Out of [WHOLE]. */
    const val WHOLE = 60_000

    /** git's default threshold for a rename, 50%. */
    const val RENAME = WHOLE / 2

    /** The pieces of [content] and how many bytes of each it has. */
    fun pieces(content: ByteArray, text: Boolean): Map<Piece, Int> {
        val pieces = HashMap<Piece, Int>()
        val piece = ArrayList<Byte>(64)
        fun close() {
            if (piece.isEmpty()) return
            val key = Piece(piece.toByteArray())
            pieces[key] = (pieces[key] ?: 0) + piece.size
            piece.clear()
        }
        var i = 0
        while (i < content.size) {
            val c = content[i]
            if (text && c == CR && i + 1 < content.size && content[i + 1] == LF) {
                i++
                continue
            }
            piece += c
            if (piece.size >= 64 || c == LF) close()
            i++
        }
        close()
        return pieces
    }

    /** How similar [source] is to [destination], out of [WHOLE]; 0 when their sizes alone rule it out. */
    fun score(sourceSize: Int, destinationSize: Int, source: () -> Map<Piece, Int>, destination: () -> Map<Piece, Int>, least: Int = RENAME): Int {
        val larger = maxOf(sourceSize, destinationSize)
        val smaller = minOf(sourceSize, destinationSize)
        if (larger == 0) return WHOLE
        if (larger.toLong() * (WHOLE - least) < (larger - smaller).toLong() * WHOLE) return 0
        val to = destination()
        var copied = 0L
        for ((piece, count) in source()) copied += minOf(count, to[piece] ?: 0)
        return (copied * WHOLE / larger).toInt()
    }

    class Piece(val bytes: ByteArray) {
        private val hash = bytes.contentHashCode()
        override fun hashCode() = hash
        override fun equals(other: Any?) = other is Piece && other.bytes.contentEquals(bytes)
    }

    private const val CR: Byte = 13
    private const val LF: Byte = 10
}
