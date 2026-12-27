package com.oddlyclever.kgit.internal

/** The big-endian 32-bit number at [at]. */
internal fun ByteArray.int32(at: Int): Int =
    (this[at].toInt() and 0xff shl 24) or (this[at + 1].toInt() and 0xff shl 16) or
        (this[at + 2].toInt() and 0xff shl 8) or (this[at + 3].toInt() and 0xff)

/** The big-endian 32-bit number at [at], as the unsigned number it is in git's files. */
internal fun ByteArray.uint32(at: Int): Long = int32(at).toLong() and 0xffffffffL

/** Where [byte] first is at or after [from] and before [to], or -1. */
internal fun ByteArray.indexOf(byte: Char, from: Int, to: Int = size): Int {
    for (i in from until to) if (this[i].toInt() == byte.code) return i
    return -1
}
