package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.int32

/**
 * An object's name: the SHA-1 of its kind, size and contents, 40 hexadecimal digits as text.
 *
 * The same contents have the same id in every repository, so two ids are equal exactly when what they name is.
 */
class ObjectId private constructor(
    private val a: Int,
    private val b: Int,
    private val c: Int,
    private val d: Int,
    private val e: Int,
) : Comparable<ObjectId> {

    /** The 20 bytes of the id. */
    fun toByteArray(): ByteArray = ByteArray(SIZE) { (word(it ushr 2) ushr (24 - 8 * (it and 3))).toByte() }

    /** The first [length] digits, as git shows ids to people. It may come to fit another object as a repository grows. */
    fun abbreviated(length: Int = 7): String = toString().take(length)

    /** The 40 digits, in lower case. */
    override fun toString(): String = toByteArray().toHexString()

    override fun equals(other: Any?): Boolean =
        other is ObjectId && a == other.a && b == other.b && c == other.c && d == other.d && e == other.e

    override fun hashCode(): Int = a

    /** The order of the ids as text. */
    override fun compareTo(other: ObjectId): Int {
        for (i in 0 until 5) {
            val order = word(i).toUInt().compareTo(other.word(i).toUInt())
            if (order != 0) return order
        }
        return 0
    }

    private fun word(index: Int): Int = when (index) { 0 -> a; 1 -> b; 2 -> c; 3 -> d; else -> e }

    companion object {
        internal const val SIZE = 20
        internal const val DIGITS = 40

        /**
         * The id written as [text].
         *
         * @throws IllegalArgumentException if [text] is not 40 hexadecimal digits.
         */
        fun parse(text: String): ObjectId =
            requireNotNull(parseOrNull(text)) { "An object id is 40 hexadecimal digits: \"${text.take(DIGITS + 1)}\"" }

        /** The id written as [text], or null if it is not 40 hexadecimal digits. */
        fun parseOrNull(text: String): ObjectId? =
            if (text.length == DIGITS && text.all { it.isHexDigit() }) fromBytes(text.hexToByteArray()) else null

        /**
         * The id whose 20 bytes are in [bytes] from [offset].
         *
         * @throws IndexOutOfBoundsException if there are not 20 there.
         */
        fun fromBytes(bytes: ByteArray, offset: Int = 0): ObjectId = ObjectId(
            bytes.int32(offset), bytes.int32(offset + 4), bytes.int32(offset + 8), bytes.int32(offset + 12), bytes.int32(offset + 16),
        )
    }
}

internal fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
