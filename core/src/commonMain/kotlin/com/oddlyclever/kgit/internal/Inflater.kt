package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.damaged

/**
 * Decompresses one zlib stream (RFC 1950 and 1951), which is how git stores every object.
 *
 * In Kotlin rather than each platform's own so that every target gives the same answer for the same bytes, and because
 * a browser's decompressor cannot say where a stream ended, which reading objects as they arrive needs to know.
 *
 * Input is given in pieces, with [feed]. The output is gathered in [output], which grows as data arrives and never past
 * [limit], so a stream that claims or holds too much costs no more memory than the limit.
 */
internal class Inflater(var limit: Int) {

    /** What has been decompressed: the first [size] bytes. */
    var output: ByteArray = ByteArray(minOf(limit, 1024))
        private set
    var size: Int = 0
        private set

    /** Whether the stream has ended and its checksum was right. */
    val finished: Boolean get() = step == Step.Finished

    private enum class Step {
        Header, Block, StoredLength, Stored, Counts, CodeLengths, Symbol, LengthExtra, Distance, DistanceExtra, Check, Finished
    }

    private var step = Step.Header
    private var input = EMPTY
    private var at = 0
    private var end = 0

    // Bits read and not used yet, the next one lowest. At most 24, so an Int holds them.
    private var bits = 0
    private var held = 0

    private var lastBlock = false
    private var remaining = 0
    private var literalCount = 0
    private var distanceCount = 0
    private var codeLengthCount = 0
    private val lengths = IntArray(MOST_LITERALS + MOST_DISTANCES)
    private var read = 0
    private var literals = Huffman.fixedLiterals
    private var distances = Huffman.fixedDistances
    private lateinit var codeLengths: Huffman
    private var symbol = 0
    private var copyLength = 0
    private var checksum = 0

    /**
     * Takes the bytes of [from] until [to] of [bytes], and returns the index after the last one used: [to], or sooner
     * if the stream ended.
     *
     * @throws GitException Damaged for a malformed stream or more output than [limit].
     */
    fun feed(bytes: ByteArray, from: Int, to: Int): Int {
        input = bytes; at = from; end = to
        @Suppress("ControlFlowWithEmptyBody")
        while (advance()) {
        }
        input = EMPTY
        return at
    }

    /** Does one step, or returns false when it needs more input or there is nothing left to do. */
    private fun advance(): Boolean {
        when (step) {
            Step.Header -> {
                if (!need(16)) return false
                val method = take(8)
                val flags = take(8)
                if (method and 0x0f != 8 || method shr 4 > 7 || (method shl 8 or flags) % 31 != 0) malformed("has no zlib header")
                if (flags and 0x20 != 0) malformed("needs a preset dictionary")
                step = Step.Block
            }
            Step.Block -> {
                if (lastBlock) {
                    take(held and 7)
                    remaining = 4
                    step = Step.Check
                    return true
                }
                if (!need(3)) return false
                lastBlock = take(1) == 1
                when (take(2)) {
                    0 -> {
                        take(held and 7)
                        step = Step.StoredLength
                    }
                    1 -> {
                        literals = Huffman.fixedLiterals
                        distances = Huffman.fixedDistances
                        step = Step.Symbol
                    }
                    2 -> step = Step.Counts
                    else -> malformed("has a block of no known kind")
                }
            }
            Step.StoredLength -> {
                // The length and its complement. 32 bits do not fit at once, so the length waits in `remaining`.
                if (remaining == 0) {
                    if (!need(16)) return false
                    remaining = take(16) or PENDING
                }
                if (!need(16)) return false
                val length = remaining and 0xffff
                if (take(16) != length xor 0xffff) malformed("has a stored block whose length is wrong")
                remaining = length
                reserve(length)
                step = Step.Stored
            }
            Step.Stored -> {
                while (remaining > 0 && held > 0) {
                    output[size++] = take(8).toByte()
                    remaining--
                }
                val count = minOf(remaining, end - at)
                input.copyInto(output, size, at, at + count)
                size += count; at += count; remaining -= count
                if (remaining > 0) return false
                step = Step.Block
            }
            Step.Counts -> {
                if (!need(14)) return false
                literalCount = take(5) + 257
                distanceCount = take(5) + 1
                codeLengthCount = take(4) + 4
                if (literalCount > MOST_LITERALS || distanceCount > MOST_DISTANCES) malformed("has too many codes")
                lengths.fill(0)
                read = 0
                remaining = codeLengthCount
                step = Step.CodeLengths
            }
            Step.CodeLengths -> return codeLengths()
            Step.Symbol -> {
                // The busy loop: stays here while there is input, for literals.
                while (true) {
                    val value = decode(literals)
                    if (value < 0) return false
                    if (value < 256) {
                        if (size == output.size) reserve(1)
                        output[size++] = value.toByte()
                        continue
                    }
                    if (value == 256) {
                        step = Step.Block
                    } else {
                        symbol = value - 257
                        if (symbol >= lengthBase.size) malformed("has a length that does not exist")
                        step = Step.LengthExtra
                    }
                    return true
                }
            }
            Step.LengthExtra -> {
                val extra = lengthExtra[symbol]
                if (!need(extra)) return false
                copyLength = lengthBase[symbol] + take(extra)
                step = Step.Distance
            }
            Step.Distance -> {
                symbol = decode(distances)
                if (symbol < 0) return false
                if (symbol >= distanceBase.size) malformed("has a distance that does not exist")
                step = Step.DistanceExtra
            }
            Step.DistanceExtra -> {
                val extra = distanceExtra[symbol]
                if (!need(extra)) return false
                val distance = distanceBase[symbol] + take(extra)
                if (distance > size) malformed("copies from before its start")
                reserve(copyLength)
                val out = output
                var to = size
                // One at a time, since a copy may read what it has just written.
                repeat(copyLength) {
                    out[to] = out[to - distance]
                    to++
                }
                size = to
                step = Step.Symbol
            }
            Step.Check -> {
                while (remaining > 0) {
                    if (!need(8)) return false
                    checksum = (checksum shl 8) or take(8)
                    remaining--
                }
                if (checksum != adler32()) malformed("does not match its checksum")
                step = Step.Finished
            }
            Step.Finished -> return false
        }
        return true
    }

    /** The code lengths that describe a dynamic block's two codes, first the code they are themselves written in. */
    private fun codeLengths(): Boolean {
        while (remaining > 0) {
            if (!need(3)) return false
            lengths[codeLengthOrder[codeLengthCount - remaining]] = take(3)
            remaining--
            if (remaining == 0) {
                codeLengths = Huffman(lengths, 0, 19) ?: malformed("has a code that cannot be")
                lengths.fill(0)
            }
        }
        val total = literalCount + distanceCount
        while (read < total) {
            // A repeat is its code and then up to 7 bits. Taken together or not at all, so a pause loses nothing.
            val (bitsBefore, heldBefore, atBefore) = Triple(bits, held, at)
            val value = decode(codeLengths)
            if (value < 0) return false
            if (value < 16) {
                lengths[read++] = value
                continue
            }
            val extra = when (value) { 16 -> 2; 17 -> 3; else -> 7 }
            if (!need(extra)) {
                // The rest of the input is in the bit buffer by now; undo the code only.
                undo(bitsBefore, heldBefore, atBefore)
                return false
            }
            val count = take(extra) + if (value == 18) 11 else 3
            if (read + count > total) malformed("repeats a length past the end")
            if (value == 16 && read == 0) malformed("repeats a length before the first")
            val length = if (value == 16) lengths[read - 1] else 0
            repeat(count) { lengths[read++] = length }
        }
        if (lengths[256] == 0) malformed("has a block that cannot end")
        literals = Huffman(lengths, 0, literalCount) ?: malformed("has a code that cannot be")
        distances = Huffman(lengths, literalCount, distanceCount) ?: malformed("has a code that cannot be")
        step = Step.Symbol
        return true
    }

    private fun undo(bitsBefore: Int, heldBefore: Int, atBefore: Int) {
        bits = bitsBefore; held = heldBefore
        // Whatever was read since goes back in: fewer than 14 bits were held, or the code and its extra bits would fit.
        for (i in atBefore until at) {
            bits = bits or (input[i].toInt() and 0xff shl held)
            held += 8
        }
    }

    /** Whether [count] bits, 16 at most, are there to [take], reading more input if not. */
    private fun need(count: Int): Boolean {
        while (held < count) {
            if (at == end) return false
            bits = bits or (input[at++].toInt() and 0xff shl held)
            held += 8
        }
        return true
    }

    private fun take(count: Int): Int {
        val value = bits and ((1 shl count) - 1)
        bits = bits ushr count
        held -= count
        return value
    }

    /** The next symbol of [code], or -1 when the input ends before it does. */
    private fun decode(code: Huffman): Int {
        while (held <= 16 && at < end) {
            bits = bits or (input[at++].toInt() and 0xff shl held)
            held += 8
        }
        val entry = code.find(bits)
        val length = entry and 0xf
        if (length == 0) {
            if (held >= Huffman.LONGEST) malformed("has a code that does not exist")
            return -1
        }
        if (length > held) return -1
        bits = bits ushr length
        held -= length
        return entry ushr 4
    }

    /** Makes room for [count] more bytes. */
    private fun reserve(count: Int) {
        if (count > limit - size) malformed("holds more than the $limit bytes it should")
        if (size + count <= output.size) return
        output = output.copyOf(minOf(maxOf(output.size.toLong() * 2, (size + count).toLong()), limit.toLong()).toInt())
    }

    private fun adler32(): Int {
        var a = 1
        var b = 0
        var from = 0
        while (from < size) {
            // As many sums as fit in an Int before the remainder has to be taken.
            val to = minOf(size, from + 3800)
            for (i in from until to) {
                a += output[i].toInt() and 0xff
                b += a
            }
            a %= 65521; b %= 65521
            from = to
        }
        return (b shl 16) or a
    }

    private fun malformed(what: String): Nothing = damaged("A compressed stream $what")

    private companion object {
        val EMPTY = ByteArray(0)
        const val MOST_LITERALS = 286
        const val MOST_DISTANCES = 30

        /** Marks that a stored block's length has been read, when the length itself may be 0. */
        const val PENDING = 1 shl 16

        val codeLengthOrder = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
        val lengthBase = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
        val lengthExtra = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
        val distanceBase = intArrayOf(
            1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073,
            4097, 6145, 8193, 12289, 16385, 24577,
        )
        val distanceExtra = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
    }
}

/** A canonical Huffman code, read from the code length of each symbol. */
private class Huffman private constructor(private val quick: IntArray, private val count: IntArray, private val symbols: IntArray) {

    /**
     * The symbol whose code the low bits of [bits] begin with, shifted left by 4, and the code's length below it; 0 when
     * they begin with none.
     */
    fun find(bits: Int): Int {
        val entry = quick[bits and QUICK_MASK]
        if (entry != 0) return entry
        // Longer than the table covers, which is rare: one bit at a time, as RFC 1951 describes the code.
        var code = 0
        var first = 0
        var index = 0
        for (length in 1..LONGEST) {
            code = code or (bits ushr (length - 1) and 1)
            val here = count[length]
            if (code - here < first) return (symbols[index + (code - first)] shl 4) or length
            index += here
            first = (first + here) shl 1
            code = code shl 1
        }
        return 0
    }

    companion object {
        const val LONGEST = 15
        private const val QUICK = 9
        private const val QUICK_MASK = (1 shl QUICK) - 1

        val fixedLiterals: Huffman = Huffman(
            IntArray(288) { if (it < 144) 8 else if (it < 256) 9 else if (it < 280) 7 else 8 }, 0, 288,
        )!!
        val fixedDistances: Huffman = Huffman(IntArray(32) { 5 }, 0, 32)!!

        /**
         * The code whose symbols have the [size] lengths of [lengths] at [from], or null if they describe none: more
         * codes than fit, or fewer than needed unless there is at most one, as zlib accepts.
         */
        operator fun invoke(lengths: IntArray, from: Int, size: Int): Huffman? {
            val count = IntArray(LONGEST + 1)
            for (i in 0 until size) count[lengths[from + i]]++
            val used = size - count[0]
            count[0] = 0
            var left = 1
            for (length in 1..LONGEST) {
                left = (left shl 1) - count[length]
                if (left < 0) return null
            }
            if (left > 0 && (used > 1 || used == 1 && count[1] != 1)) return null

            val next = IntArray(LONGEST + 2)
            for (length in 1..LONGEST) next[length + 1] = next[length] + count[length]
            val symbols = IntArray(used)
            for (i in 0 until size) {
                val length = lengths[from + i]
                if (length != 0) symbols[next[length]++] = i
            }

            // Every way to fill the table's index after a short code leads to that code's symbol.
            val quick = IntArray(1 shl QUICK)
            var code = 0
            var index = 0
            for (length in 1..QUICK) {
                repeat(count[length]) {
                    var slot = code.reversed(length)
                    while (slot <= QUICK_MASK) {
                        quick[slot] = (symbols[index] shl 4) or length
                        slot += 1 shl length
                    }
                    code++
                    index++
                }
                code = code shl 1
            }
            return Huffman(quick, count, symbols)
        }

        private fun Int.reversed(length: Int): Int {
            var out = 0
            for (i in 0 until length) if (this ushr i and 1 != 0) out = out or (1 shl (length - 1 - i))
            return out
        }
    }
}
