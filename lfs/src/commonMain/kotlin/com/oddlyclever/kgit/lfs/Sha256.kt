package com.oddlyclever.kgit.lfs

/** SHA-256 (FIPS 180-4), which names every file Git LFS keeps, over bytes that arrive a part at a time. */
internal class Sha256 {
    private val h = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(), 0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
    )
    private val w = IntArray(64)
    private val buffer = ByteArray(BLOCK)
    private var length = 0L

    /** Adds the bytes of [input] from [from] until [to]. */
    fun update(input: ByteArray, from: Int = 0, to: Int = input.size) {
        var at = from
        val held = (length % BLOCK).toInt()
        length += to - from
        if (held > 0) {
            val taken = minOf(BLOCK - held, to - at)
            input.copyInto(buffer, held, at, at + taken)
            at += taken
            if (held + taken < BLOCK) return
            block(buffer, 0)
        }
        while (to - at >= BLOCK) {
            block(input, at)
            at += BLOCK
        }
        input.copyInto(buffer, 0, at, to)
    }

    /** The digest, in lower-case hexadecimal. The instance is finished with. */
    fun hex(): String {
        val bits = length * 8
        val held = (length % BLOCK).toInt()
        // A one bit, zeros up to the last eight bytes of a block, and the length in bits.
        val end = ByteArray((if (held < BLOCK - 8) BLOCK else 2 * BLOCK) - held)
        end[0] = 0x80.toByte()
        for (i in 0 until 8) end[end.size - 1 - i] = (bits ushr (8 * i)).toByte()
        update(end)
        val out = StringBuilder(64)
        for (word in h) for (shift in 28 downTo 0 step 4) out.append(DIGITS[(word ushr shift) and 15])
        return out.toString()
    }

    private fun block(input: ByteArray, from: Int) {
        val w = w
        for (i in 0 until 16) {
            val at = from + 4 * i
            w[i] = (input[at].toInt() shl 24) or ((input[at + 1].toInt() and 255) shl 16) or
                ((input[at + 2].toInt() and 255) shl 8) or (input[at + 3].toInt() and 255)
        }
        for (i in 16 until 64) {
            val x = w[i - 15]
            val y = w[i - 2]
            w[i] = w[i - 16] + (x.rotateRight(7) xor x.rotateRight(18) xor (x ushr 3)) + w[i - 7] +
                (y.rotateRight(17) xor y.rotateRight(19) xor (y ushr 10))
        }
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        var f = h[5]
        var g = h[6]
        var k = h[7]
        for (i in 0 until 64) {
            val t1 = k + (e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)) + ((e and f) xor (e.inv() and g)) + K[i] + w[i]
            val t2 = (a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)) + ((a and b) xor (a and c) xor (b and c))
            k = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
        h[5] += f
        h[6] += g
        h[7] += k
    }

    private companion object {
        const val BLOCK = 64
        const val DIGITS = "0123456789abcdef"

        @OptIn(ExperimentalUnsignedTypes::class)
        val K = uintArrayOf(
            0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
            0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
            0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
            0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
            0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
            0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
            0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
            0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
        ).toIntArray()
    }
}
