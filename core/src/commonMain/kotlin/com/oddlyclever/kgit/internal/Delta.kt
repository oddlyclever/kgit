package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.tooLarge

/** git's delta: an object described as pieces copied out of another and bytes of its own. */
internal object Delta {
    /**
     * What [delta] makes of [base].
     *
     * Everything the delta does is added up before the result is given memory, so a delta that claims a size it does not
     * fill, or fills one it does not claim, costs nothing.
     */
    fun apply(base: ByteArray, delta: ByteArray, limit: Int): ByteArray {
        val reader = Reader(delta)
        if (reader.size() != base.size.toLong()) damaged("A delta is for an object of another size")
        val size = reader.size()
        if (size > limit) tooLarge("An object is $size bytes, and the limit is $limit")

        val start = reader.at
        var total = 0L
        while (reader.next()) {
            if (reader.copying && reader.offset + reader.length > base.size) damaged("A delta copies from past the end of its base")
            total += reader.length
            if (total > size) damaged("A delta makes more than the $size bytes it says")
        }
        if (total != size) damaged("A delta makes $total bytes and not the $size it says")

        val out = ByteArray(size.toInt())
        var to = 0
        reader.at = start
        while (reader.next()) {
            val from = if (reader.copying) reader.offset.toInt() else reader.at - reader.length
            (if (reader.copying) base else delta).copyInto(out, to, from, from + reader.length)
            to += reader.length
        }
        return out
    }

    private class Reader(private val delta: ByteArray) {
        var at = 0

        /** The instruction [next] read: copy [length] bytes of the base from [offset], or take the [length] just before [at]. */
        var copying = false
        var offset = 0L
        var length = 0

        fun next(): Boolean {
            if (at == delta.size) return false
            val instruction = byte()
            copying = instruction and 0x80 != 0
            if (copying) {
                offset = 0
                length = 0
                for (i in 0 until 4) if (instruction and (1 shl i) != 0) offset = offset or (byte().toLong() shl (8 * i))
                for (i in 0 until 3) if (instruction and (0x10 shl i) != 0) length = length or (byte() shl (8 * i))
                if (length == 0) length = 0x10000
            } else {
                if (instruction == 0) damaged("A delta has an instruction that does not exist")
                length = instruction
                if (length > delta.size - at) damaged("A delta is cut short")
                at += length
            }
            return true
        }

        /** A size, 7 bits to a byte, the lowest first. */
        fun size(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val byte = byte()
                if (shift > 56) damaged("A delta has a size that cannot be")
                value = value or ((byte and 0x7f).toLong() shl shift)
                shift += 7
                if (byte and 0x80 == 0) return value
            }
        }

        private fun byte(): Int {
            if (at == delta.size) damaged("A delta is cut short")
            return delta[at++].toInt() and 0xff
        }
    }
}
