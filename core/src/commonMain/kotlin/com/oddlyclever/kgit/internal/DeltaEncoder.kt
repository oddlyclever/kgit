package com.oddlyclever.kgit.internal

/**
 * Where each piece of an object is, so that others can be described as deltas of it in git's format: copies out of it
 * and bytes of their own, as [Delta.apply] reads them.
 *
 * The object is cut into pieces of [BLOCK] bytes, and each piece is found by a hash of its bytes. Another object is then
 * read a byte at a time with a hash of the [BLOCK] bytes from there, so any run they share of twice that length is
 * found, wherever it lies in each. Built once for an object, it describes as many others as it is tried against.
 */
internal class DeltaIndex(val base: ByteArray) {
    private val bits = tableBits(base.size / BLOCK)
    private val heads = IntArray(1 shl bits) { -1 }

    /** For each piece, the piece before it in the same bucket, as a chain; or -1. */
    private val next = IntArray(base.size / BLOCK)

    init {
        val counts = IntArray(1 shl bits)
        // From the end, so that a chain begins with the earliest piece; a bucket full of one repeated piece stops growing.
        for (piece in next.indices.reversed()) {
            val bucket = bucket(hash(base, piece * BLOCK))
            if (counts[bucket] == MOST_IN_BUCKET) {
                next[piece] = -1
                continue
            }
            counts[bucket]++
            next[piece] = heads[bucket]
            heads[bucket] = piece
        }
    }

    /** What it costs to keep, roughly, in bytes. */
    val bytes: Long get() = base.size.toLong() + (heads.size + next.size) * 4L

    /**
     * [target] as a delta of the base, or null when that would take more than [most] bytes: then it is better kept
     * whole, or as a delta of something else.
     */
    fun encode(target: ByteArray, most: Int): ByteArray? {
        val out = DeltaOutput(most)
        if (!out.size(base.size.toLong()) || !out.size(target.size.toLong())) return null
        var at = 0
        // The bytes of the target from here on that no copy has covered yet.
        var pending = 0
        if (next.isEmpty() || target.size < BLOCK) return if (out.insert(target, 0, target.size)) out.bytes() else null
        var h = hash(target, 0)
        while (at + BLOCK <= target.size) {
            var bestFrom = -1
            var bestLength = 0
            var piece = heads[bucket(h)]
            var tries = MOST_TRIES
            while (piece >= 0 && tries-- > 0) {
                val from = piece * BLOCK
                var length = 0
                val longest = minOf(base.size - from, target.size - at)
                while (length < longest && base[from + length] == target[at + length]) length++
                if (length > bestLength) {
                    bestLength = length
                    bestFrom = from
                }
                piece = next[piece]
            }
            if (bestLength >= BLOCK) {
                // The copy may begin earlier, in bytes it would otherwise give whole.
                var back = 0
                while (back < at - pending && bestFrom - back > 0 && base[bestFrom - back - 1] == target[at - back - 1]) back++
                if (!out.insert(target, pending, at - back)) return null
                if (!out.copy(bestFrom - back, bestLength + back)) return null
                at += bestLength
                pending = at
                if (at + BLOCK <= target.size) h = hash(target, at)
            } else {
                if (at + BLOCK < target.size) h = roll(h, target[at], target[at + BLOCK])
                at++
            }
        }
        if (!out.insert(target, pending, target.size)) return null
        return out.bytes()
    }

    private fun bucket(hash: Int): Int = (hash * SPREAD) ushr (32 - bits)

    companion object {
        /** The length of a piece, and the shortest copy worth making. */
        const val BLOCK = 16

        /** Pieces kept in one bucket at most, so repetitive bytes cost a bounded search. */
        private const val MOST_IN_BUCKET = 64

        /** Pieces compared at each place at most. */
        private const val MOST_TRIES = 64

        private const val MULTIPLIER = 0x01000193
        private const val SPREAD = -0x61c88647

        /** [MULTIPLIER] to the power [BLOCK] - 1, to take a byte off the front of a hash. */
        private val OUTGOING: Int = run {
            var value = 1
            repeat(BLOCK - 1) { value *= MULTIPLIER }
            value
        }

        private fun tableBits(pieces: Int): Int {
            var bits = 4
            while (bits < 24 && (1 shl bits) < pieces) bits++
            return bits
        }

        private fun hash(bytes: ByteArray, from: Int): Int {
            var h = 0
            for (i in from until from + BLOCK) h = h * MULTIPLIER + (bytes[i].toInt() and 0xff)
            return h
        }

        private fun roll(h: Int, out: Byte, inn: Byte): Int = (h - (out.toInt() and 0xff) * OUTGOING) * MULTIPLIER + (inn.toInt() and 0xff)
    }
}

/** A delta as it is written, refusing to grow past [most] bytes. */
private class DeltaOutput(private val most: Int) {
    private var buffer = ByteArray(minOf(most, 256).coerceAtLeast(16))
    private var size = 0

    fun bytes(): ByteArray = buffer.copyOf(size)

    private fun room(more: Int): Boolean {
        if (size + more > most) return false
        if (size + more > buffer.size) buffer = buffer.copyOf(maxOf(size + more, minOf(most, buffer.size * 2)))
        return true
    }

    private fun byte(value: Int) {
        buffer[size++] = value.toByte()
    }

    /** A size as the delta begins with two: seven bits to a byte, the lowest first. */
    fun size(value: Long): Boolean {
        if (!room(10)) return false
        var rest = value
        while (rest >= 0x80) {
            byte((rest and 0x7f).toInt() or 0x80)
            rest = rest ushr 7
        }
        byte(rest.toInt())
        return true
    }

    /** The bytes of [from] from [start] until [end], as they are: at most 127 to an instruction. */
    fun insert(from: ByteArray, start: Int, end: Int): Boolean {
        var at = start
        while (at < end) {
            val length = minOf(MOST_INSERT, end - at)
            if (!room(1 + length)) return false
            byte(length)
            from.copyInto(buffer, size, at, at + length)
            size += length
            at += length
        }
        return true
    }

    /**
     * [length] bytes of the base from [offset]. A copy says at most 64 KiB, which every git reads; a longer one is
     * several.
     */
    fun copy(offset: Int, length: Int): Boolean {
        var from = offset.toLong()
        var left = length
        while (left > 0) {
            val piece = minOf(MOST_COPY, left)
            if (!room(8)) return false
            val at = size++
            var instruction = 0x80
            for (i in 0 until 4) {
                val value = (from ushr (8 * i) and 0xff).toInt()
                if (value != 0) {
                    instruction = instruction or (1 shl i)
                    byte(value)
                }
            }
            // A length of 64 KiB is written as none at all, which is how git reads it.
            val written = if (piece == MOST_COPY) 0 else piece
            for (i in 0 until 3) {
                val value = written ushr (8 * i) and 0xff
                if (value != 0) {
                    instruction = instruction or (0x10 shl i)
                    byte(value)
                }
            }
            buffer[at] = instruction.toByte()
            from += piece
            left -= piece
        }
        return true
    }

    private companion object {
        const val MOST_INSERT = 0x7f
        const val MOST_COPY = 0x10000
    }
}
