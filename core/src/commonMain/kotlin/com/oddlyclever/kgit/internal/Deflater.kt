package com.oddlyclever.kgit.internal

/**
 * Compresses as zlib, which git stores its objects in, loose and in packs: matches found within the last 32 KiB, each
 * put off a byte when the next one is longer, and every block of the result written in whichever of deflate's three
 * forms is smallest for it, Huffman codes made for its own symbols, deflate's fixed codes, or stored as it is. That is
 * how zlib compresses at its usual level, from deflate's specification (RFC 1951), and any inflater reads it, git's
 * among them.
 */
internal object Deflater {
    private const val WINDOW = 32 * 1024
    private const val SHORTEST = 3
    private const val LONGEST = 258
    private const val CHAIN = 64
    private const val HASH_BITS = 15

    /** A match no shorter than this is taken at once, without looking a byte further for a longer one. */
    private const val LAZY = 32

    /** Symbols in one block, at most, before its codes are made afresh for the next. */
    private const val BLOCK_SYMBOLS = 16 * 1024

    private const val MATCH = 1 shl 30

    private val lengthBase = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val lengthExtra = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val distanceBase = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
    )
    private val distanceExtra = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

    /** The order the lengths of the code-length code are written in. */
    private val codeLengthOrder = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

    /** The length symbol, 0 to 28, of each match length. */
    private val lengthSymbol = IntArray(LONGEST + 1).also { table ->
        var l = 0
        for (length in SHORTEST..LONGEST) {
            while (l + 1 < lengthBase.size && lengthBase[l + 1] <= length) l++
            table[length] = l
        }
    }

    private fun distanceSymbol(distance: Int): Int {
        var d = distanceBase.size - 1
        while (distanceBase[d] > distance) d--
        return d
    }

    /** Lengths of deflate's fixed codes for the literals and lengths, and for the distances. */
    private val fixedLiteral = IntArray(288) { if (it < 144) 8 else if (it < 256) 9 else if (it < 280) 7 else 8 }
    private val fixedDistance = IntArray(30) { 5 }

    /** [input] from [from] until [to], as a zlib stream. */
    fun zlib(input: ByteArray, from: Int = 0, to: Int = input.size): ByteArray {
        val out = Bits(maxOf(64, (to - from) / 2))
        // zlib's header: deflate with a 32 KiB window, no dictionary.
        out.byte(0x78)
        out.byte(0x01)
        Matches(input, from, to, out).run()
        out.flush()
        val adler = adler32(input, from, to)
        for (shift in intArrayOf(24, 16, 8, 0)) out.byte(adler ushr shift and 0xff)
        return out.bytes()
    }

    /** Finds the matches of [input] from [from] until [to], and writes them in blocks to [out]. */
    private class Matches(private val input: ByteArray, private val from: Int, private val to: Int, private val out: Bits) {
        private val head = IntArray(1 shl HASH_BITS) { -1 }
        private val previous = IntArray(WINDOW)
        private val symbols = IntArray(BLOCK_SYMBOLS)
        private var count = 0
        private var blockStart = from

        // The best match found by [longest].
        private var foundLength = 0
        private var foundDistance = 0

        private fun hash(at: Int): Int =
            ((input[at].toInt() and 0xff shl 10) xor (input[at + 1].toInt() and 0xff shl 5) xor (input[at + 2].toInt() and 0xff)) and ((1 shl HASH_BITS) - 1)

        private fun insert(at: Int) {
            if (at + SHORTEST > to) return
            val h = hash(at)
            previous[at and (WINDOW - 1)] = head[h]
            head[h] = at
        }

        /** The longest match for the bytes at [at], before inserting [at] itself; in [foundLength] and [foundDistance]. */
        private fun longest(at: Int) {
            foundLength = 0
            foundDistance = 0
            if (at + SHORTEST > to) return
            var candidate = head[hash(at)]
            var tries = CHAIN
            val most = minOf(LONGEST, to - at)
            while (candidate >= from && at - candidate <= WINDOW && tries-- > 0) {
                if (input[candidate + foundLength] == input[at + foundLength]) {
                    var length = 0
                    while (length < most && input[candidate + length] == input[at + length]) length++
                    if (length > foundLength) {
                        foundLength = length
                        foundDistance = at - candidate
                        if (length == most) break
                    }
                }
                val next = previous[candidate and (WINDOW - 1)]
                if (next >= candidate) break
                candidate = next
            }
            if (foundLength < SHORTEST) foundLength = 0
        }

        fun run() {
            var at = from
            while (at < to) {
                longest(at)
                var length = foundLength
                var distance = foundDistance
                // A literal now may let a longer match begin at the next byte.
                while (length in SHORTEST until LAZY && at + 1 < to) {
                    insert(at)
                    longest(at + 1)
                    if (foundLength <= length) {
                        // Taken as it is; this byte is in the table already.
                        add(MATCH or (length shl 16) or distance, at + length)
                        for (i in 1 until length) insert(at + i)
                        at += length
                        length = -1
                        break
                    }
                    add(input[at].toInt() and 0xff, at + 1)
                    at++
                    length = foundLength
                    distance = foundDistance
                }
                when {
                    length < 0 -> {}
                    length >= SHORTEST -> {
                        add(MATCH or (length shl 16) or distance, at + length)
                        for (i in 0 until length) insert(at + i)
                        at += length
                    }
                    else -> {
                        add(input[at].toInt() and 0xff, at + 1)
                        insert(at)
                        at++
                    }
                }
            }
            block(last = true, end = to)
        }

        /** Adds a symbol, which covers the input until [end]; a full block is written. */
        private fun add(symbol: Int, end: Int) {
            symbols[count++] = symbol
            if (count == BLOCK_SYMBOLS && end < to) block(last = false, end = end)
        }

        private fun block(last: Boolean, end: Int) {
            writeBlock(out, symbols, count, input, blockStart, end, last)
            count = 0
            blockStart = end
        }
    }

    /** Writes [count] symbols, which stand for [input] from [start] until [end], as one block, in its smallest form. */
    private fun writeBlock(out: Bits, symbols: IntArray, count: Int, input: ByteArray, start: Int, end: Int, last: Boolean) {
        val literalFrequency = IntArray(286)
        val distanceFrequency = IntArray(30)
        var extra = 0L
        for (i in 0 until count) {
            val s = symbols[i]
            if (s and MATCH == 0) {
                literalFrequency[s]++
            } else {
                val l = lengthSymbol[s ushr 16 and 0x1ff]
                val d = distanceSymbol(s and 0xffff)
                literalFrequency[257 + l]++
                distanceFrequency[d]++
                extra += lengthExtra[l] + distanceExtra[d]
            }
        }
        literalFrequency[256]++

        val literalLengths = HuffmanCodes.lengths(literalFrequency, 15, least = 257)
        val distanceLengths = HuffmanCodes.lengths(distanceFrequency, 15, least = 1)
        val header = DynamicHeader(literalLengths, distanceLengths)

        fun cost(literal: IntArray, distance: IntArray): Long {
            var bits = extra
            for (i in literalFrequency.indices) bits += literalFrequency[i].toLong() * literal[i]
            for (i in distanceFrequency.indices) bits += distanceFrequency[i].toLong() * distance[i]
            return bits
        }
        val dynamic = 3 + header.bits + cost(literalLengths, distanceLengths)
        val fixed = 3 + cost(fixedLiteral, fixedDistance)
        // A stored block is the bytes themselves, after aligning to a byte, in pieces of up to 65,535 with their sizes.
        val pieces = maxOf(1, (end - start + 65534) / 65535)
        val stored = pieces * (3 + 7 + 32L) + (end - start) * 8L

        when {
            stored < minOf(dynamic, fixed) -> {
                var at = start
                for (piece in 0 until pieces) {
                    val size = minOf(65535, end - at)
                    out.bits(if (last && piece == pieces - 1) 1 else 0, 1)
                    out.bits(0, 2)
                    out.align()
                    out.byte(size and 0xff)
                    out.byte(size ushr 8)
                    out.byte(size.inv() and 0xff)
                    out.byte(size.inv() ushr 8 and 0xff)
                    for (i in at until at + size) out.byte(input[i].toInt() and 0xff)
                    at += size
                }
            }
            dynamic < fixed -> {
                out.bits(if (last) 1 else 0, 1)
                out.bits(2, 2)
                header.write(out)
                symbols(out, symbols, count, HuffmanCodes.codes(literalLengths), literalLengths, HuffmanCodes.codes(distanceLengths), distanceLengths)
            }
            else -> {
                out.bits(if (last) 1 else 0, 1)
                out.bits(1, 2)
                symbols(out, symbols, count, fixedLiteralCodes, fixedLiteral, fixedDistanceCodes, fixedDistance)
            }
        }
    }

    private val fixedLiteralCodes = HuffmanCodes.codes(fixedLiteral)
    private val fixedDistanceCodes = HuffmanCodes.codes(fixedDistance)

    private fun symbols(out: Bits, symbols: IntArray, count: Int, literalCodes: IntArray, literalLengths: IntArray, distanceCodes: IntArray, distanceLengths: IntArray) {
        for (i in 0 until count) {
            val s = symbols[i]
            if (s and MATCH == 0) {
                out.code(literalCodes[s], literalLengths[s])
            } else {
                val length = s ushr 16 and 0x1ff
                val distance = s and 0xffff
                val l = lengthSymbol[length]
                out.code(literalCodes[257 + l], literalLengths[257 + l])
                if (lengthExtra[l] > 0) out.bits(length - lengthBase[l], lengthExtra[l])
                val d = distanceSymbol(distance)
                out.code(distanceCodes[d], distanceLengths[d])
                if (distanceExtra[d] > 0) out.bits(distance - distanceBase[d], distanceExtra[d])
            }
        }
        out.code(literalCodes[256], literalLengths[256])
    }

    /**
     * A dynamic block's header: how many codes of each alphabet, the code-length code, and the lengths of both
     * alphabets' codes, written with it, runs of a length shortened as deflate allows.
     */
    private class DynamicHeader(literal: IntArray, distance: IntArray) {
        private val literalCount = maxOf(257, literal.indexOfLast { it != 0 } + 1)
        private val distanceCount = maxOf(1, distance.indexOfLast { it != 0 } + 1)

        /** Each run as a code-length symbol, with its extra bits in the next place. */
        private val runs = ArrayList<Int>()
        private val codeLengths: IntArray
        private val codeCodes: IntArray
        private val codeCount: Int
        val bits: Long

        init {
            val all = literal.copyOf(literalCount) + distance.copyOf(distanceCount)
            var i = 0
            while (i < all.size) {
                val length = all[i]
                var run = 1
                while (i + run < all.size && all[i + run] == length) run++
                var left = run
                if (length == 0) {
                    while (left >= 11) {
                        val take = minOf(138, left)
                        runs += 18
                        runs += take - 11
                        left -= take
                    }
                    if (left >= 3) {
                        runs += 17
                        runs += left - 3
                        left = 0
                    }
                } else {
                    runs += length
                    runs += 0
                    left--
                    while (left >= 3) {
                        val take = minOf(6, left)
                        runs += 16
                        runs += take - 3
                        left -= take
                    }
                }
                repeat(left) {
                    runs += length
                    runs += 0
                }
                i += run
            }
            val frequency = IntArray(19)
            for (r in runs.indices step 2) frequency[runs[r]]++
            codeLengths = HuffmanCodes.lengths(frequency, 7, least = 0)
            codeCodes = HuffmanCodes.codes(codeLengths)
            codeCount = maxOf(4, codeLengthOrder.indexOfLast { codeLengths[it] != 0 } + 1)
            var total = 5 + 5 + 4 + 3L * codeCount
            for (r in runs.indices step 2) {
                val symbol = runs[r]
                total += codeLengths[symbol] + when (symbol) {
                    16 -> 2
                    17 -> 3
                    18 -> 7
                    else -> 0
                }
            }
            bits = total
        }

        fun write(out: Bits) {
            out.bits(literalCount - 257, 5)
            out.bits(distanceCount - 1, 5)
            out.bits(codeCount - 4, 4)
            for (i in 0 until codeCount) out.bits(codeLengths[codeLengthOrder[i]], 3)
            for (r in runs.indices step 2) {
                val symbol = runs[r]
                out.code(codeCodes[symbol], codeLengths[symbol])
                when (symbol) {
                    16 -> out.bits(runs[r + 1], 2)
                    17 -> out.bits(runs[r + 1], 3)
                    18 -> out.bits(runs[r + 1], 7)
                }
            }
        }
    }

    private fun adler32(input: ByteArray, from: Int, to: Int): Int {
        var a = 1L
        var b = 0L
        for (i in from until to) {
            a = (a + (input[i].toInt() and 0xff)) % 65521
            b = (b + a) % 65521
        }
        return (b shl 16 or a).toInt()
    }

    private class Bits(capacity: Int) {
        private var buffer = ByteArray(capacity)
        private var size = 0
        private var pending = 0
        private var count = 0

        fun byte(value: Int) {
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size++] = value.toByte()
        }

        /** The low [length] bits of [value], least significant first, as deflate packs its numbers. */
        fun bits(value: Int, length: Int) {
            pending = pending or (value shl count)
            count += length
            while (count >= 8) {
                byte(pending and 0xff)
                pending = pending ushr 8
                count -= 8
            }
        }

        /** A Huffman code, which deflate writes most significant bit first. */
        fun code(code: Int, length: Int) {
            var reversed = 0
            for (i in 0 until length) reversed = reversed or ((code ushr i and 1) shl (length - 1 - i))
            bits(reversed, length)
        }

        /** Up to the next whole byte, as a stored block begins. */
        fun align() {
            if (count > 0) bits(0, 8 - count)
        }

        fun flush() {
            if (count > 0) byte(pending and 0xff)
            pending = 0
            count = 0
        }

        fun bytes(): ByteArray = buffer.copyOf(size)
    }
}

/** Huffman codes as deflate writes them: lengths no longer than a limit, and canonical codes from the lengths. */
internal object HuffmanCodes {
    /**
     * The length of the code of each symbol whose [frequency] is not 0, none longer than [limit], for an alphabet of at
     * least [least] symbols. A code is always complete, as every inflater accepts: when only one symbol is used, a
     * second is given a length too.
     */
    fun lengths(frequency: IntArray, limit: Int, least: Int): IntArray {
        val lengths = IntArray(maxOf(frequency.size, least))
        val used = frequency.indices.filter { frequency[it] > 0 }
        when (used.size) {
            0 -> {
                lengths[0] = 1
                lengths[1] = 1
                return lengths
            }
            1 -> {
                lengths[used[0]] = 1
                lengths[if (used[0] == 0) 1 else 0] = 1
                return lengths
            }
        }
        var weights = used.map { frequency[it].toLong() }
        while (true) {
            val depths = depths(weights)
            if (depths.max() <= limit) {
                used.forEachIndexed { i, symbol -> lengths[symbol] = depths[i] }
                return lengths
            }
            // Too deep: evening out the weights makes the tree shallower, at a little cost.
            weights = weights.map { (it + 1) / 2 + 1 }
        }
    }

    /** The depth of each leaf of a Huffman tree over [weights], built by always joining the two lightest. */
    private fun depths(weights: List<Long>): IntArray {
        val n = weights.size
        val parent = IntArray(2 * n - 1)
        val weight = LongArray(2 * n - 1)
        for (i in 0 until n) weight[i] = weights[i]
        // Leaves in order of weight, and joined nodes, which are made in order of weight, in a queue of their own.
        val leaves = (0 until n).sortedBy { weights[it] }
        var nextLeaf = 0
        var nextNode = n
        var made = n
        fun lightest(): Int =
            if (nextLeaf < n && (nextNode >= made || weight[leaves[nextLeaf]] <= weight[nextNode])) leaves[nextLeaf++] else nextNode++
        while (made < 2 * n - 1) {
            val a = lightest()
            val b = lightest()
            weight[made] = weight[a] + weight[b]
            parent[a] = made
            parent[b] = made
            made++
        }
        val depth = IntArray(2 * n - 1)
        for (node in 2 * n - 3 downTo 0) depth[node] = depth[parent[node]] + 1
        return IntArray(n) { depth[it] }
    }

    /** The canonical code of each symbol with a length, as deflate assigns them: shorter first, then in order. */
    fun codes(lengths: IntArray): IntArray {
        val most = lengths.maxOrNull() ?: 0
        val counts = IntArray(most + 1)
        for (length in lengths) if (length > 0) counts[length]++
        val next = IntArray(most + 2)
        var code = 0
        for (bits in 1..most) {
            code = (code + counts[bits - 1]) shl 1
            next[bits] = code
        }
        return IntArray(lengths.size) { if (lengths[it] == 0) 0 else next[lengths[it]]++ }
    }
}
