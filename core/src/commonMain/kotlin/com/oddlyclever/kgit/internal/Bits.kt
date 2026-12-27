package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ewah.EwahBitmap

/**
 * A set of positions below [size], one bit each, uncompressed: what a reachability bitmap becomes while it is used, so
 * that testing and setting a bit costs the same wherever the bit is. Stored compressed, in a `.bitmap` file, it is an
 * [EwahBitmap].
 */
internal class Bits(val size: Int) {
    val words = LongArray((size + 63) ushr 6)

    operator fun get(bit: Int): Boolean = words[bit ushr 6] and (1L shl (bit and 63)) != 0L

    fun set(bit: Int) {
        words[bit ushr 6] = words[bit ushr 6] or (1L shl (bit and 63))
    }

    /** Adds every bit of [other], which must be of the same [size]. */
    fun or(other: Bits) {
        for (i in words.indices) words[i] = words[i] or other.words[i]
    }

    /** Keeps only the bits [other] has too, which must be of the same [size]. */
    fun and(other: Bits) {
        for (i in words.indices) words[i] = words[i] and other.words[i]
    }

    /** Removes every bit of [other], which must be of the same [size]. */
    fun andNot(other: Bits) {
        for (i in words.indices) words[i] = words[i] and other.words[i].inv()
    }

    val cardinality: Int get() = words.sumOf { it.countOneBits() }

    /** Each bit set, lowest first. */
    inline fun forEach(action: (Int) -> Unit) {
        for (i in words.indices) {
            var word = words[i]
            while (word != 0L) {
                val low = word.countTrailingZeroBits()
                action((i shl 6) + low)
                word = word and (word - 1)
            }
        }
    }

    fun copy(): Bits = Bits(size).also { words.copyInto(it.words) }

    /** The same bits, EWAH-compressed as git stores them, spanning up to the highest bit set. */
    fun toEwah(): EwahBitmap {
        val bitmap = EwahBitmap()
        val last = words.indexOfLast { it != 0L }
        for (i in 0..last) {
            val highest = if (i == last) 64 - words[i].countLeadingZeroBits() else 64
            bitmap.addWord(words[i], highest)
        }
        return bitmap
    }

    override fun equals(other: Any?): Boolean = other is Bits && other.size == size && other.words.contentEquals(words)

    override fun hashCode(): Int = words.contentHashCode()

    companion object {
        /**
         * [bitmap] uncompressed, or null when it sets a bit at or beyond [size]: a bitmap for a pack of [size] objects that
         * names one past its end is damaged.
         */
        fun of(bitmap: EwahBitmap, size: Int): Bits? {
            val bits = Bits(size)
            val iterator = bitmap.iterator()
            while (iterator.hasNext()) {
                val bit = iterator.next()
                if (bit >= size) return null
                bits.set(bit)
            }
            return bits
        }
    }
}
