package com.oddlyclever.kgit.internal

/** CRC-32 as zlib computes it, which a pack index keeps for each object so that a copy can be checked without unpacking it. */
internal class Crc32 {
    private var crc = -1

    val value: Int get() = crc.inv()

    fun update(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) {
        var c = crc
        for (i in from until to) c = table[(c xor bytes[i].toInt()) and 0xff] xor (c ushr 8)
        crc = c
    }

    fun reset() {
        crc = -1
    }

    private companion object {
        val table = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xedb88320.toInt() else c ushr 1 }
            c
        }
    }
}
