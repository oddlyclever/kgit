package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ObjectId

/**
 * A commit or a tag as git writes them: lines of a name, a space and a value, where a line that begins with a space
 * continues the one before; then an empty line and the message.
 */
internal class Headers(private val contents: ByteArray) {
    private var at = 0

    /** The id on the next line if that line is named [name], and moves past it; null if it is not. */
    fun id(name: String): ObjectId? {
        val end = contents.indexOf('\n', at)
        val from = at + name.length + 1
        if (end != from + ObjectId.DIGITS) return null
        if (contents.decodeToString(at, from) != "$name ") return null
        val id = ObjectId.parseOrNull(contents.decodeToString(from, end)) ?: return null
        at = end + 1
        return id
    }

    /** Everything from here on: the remaining lines, and the message. */
    fun rest(): Rest {
        val lines = ArrayList<Pair<Int, Int>>()
        while (at < contents.size) {
            val end = contents.indexOf('\n', at).let { if (it < 0) contents.size else it }
            if (end == at) {
                at++
                break
            }
            if (contents[at].toInt() != ' '.code) lines += at to end
            at = end + 1
        }
        return Rest(contents, lines, minOf(at, contents.size))
    }

    class Rest(private val contents: ByteArray, private val lines: List<Pair<Int, Int>>, private val messageAt: Int) {
        /** The encoding the `encoding` header names, written only when it is not UTF-8; null for UTF-8. */
        val encoding: String? by lazy {
            value("encoding")?.let { (from, to) -> contents.decodeToString(from, to).trim() }?.takeIf { it.lowercase() !in UTF_8 }
        }

        // Latin-1, the one seen most, needs no table; the rest are the platform's to decode.
        private val latin1: Boolean by lazy { encoding?.lowercase() in LATIN_1 }
        private val decoder: ((ByteArray) -> String?)? by lazy { encoding?.takeIf { !latin1 }?.let(::platformDecoder) }

        /** Whether the text is decoded from [encoding]: false where the platform has no decoder for it. */
        val encodingKnown: Boolean get() = encoding == null || latin1 || decoder != null

        fun text(name: String): String? = value(name)?.let { (from, to) -> decode(from, to) }

        val message: String get() = decode(messageAt, contents.size)

        private fun value(name: String): Pair<Int, Int>? {
            val prefix = "$name ".encodeToByteArray()
            val (from, to) = lines.firstOrNull { (from, to) ->
                to - from >= prefix.size && prefix.indices.all { contents[from + it] == prefix[it] }
            } ?: return null
            return from + prefix.size to to
        }

        // As git shows it: converted where it can be, and the bytes as they are, read as UTF-8, where they cannot.
        private fun decode(from: Int, to: Int): String = when {
            latin1 -> CharArray(to - from) { (contents[from + it].toInt() and 0xff).toChar() }.concatToString()
            else -> decoder?.invoke(contents.copyOfRange(from, to)) ?: contents.decodeToString(from, to)
        }
    }

    private companion object {
        val LATIN_1 = setOf("iso-8859-1", "iso8859-1", "latin1", "latin-1")
        val UTF_8 = setOf("utf-8", "utf8")
    }
}
