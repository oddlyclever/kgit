/*
 * Derived from jgit's SHA1Java.java.
 * Copyright (C) 2017, Google Inc. and others
 *
 * The original is made available under the terms of the Eclipse Distribution License v. 1.0, which is available at
 * https://www.eclipse.org/org/documents/edl-v10.php and reproduced in this module's NOTICE.
 *
 * SPDX-License-Identifier: BSD-3-Clause
 */

package com.oddlyclever.kgit.internal

/**
 * SHA-1 that notices when its input was built to collide, as git's does.
 *
 * SHA-1 is broken for anything a person can choose: two files with one hash can be made. Every such attack known leaves
 * a trace, because the two messages differ along one of a few vectors, so the digest can be recomputed for the message
 * at the other end of each vector the block fits, and equal results mean a collision. [UbcCheck] rules out nearly every
 * honest block first, which is why this costs little more than plain SHA-1.
 *
 * The method is Marc Stevens' and Dan Shumow's; the code is taken from jgit's, written as loops.
 */
internal class Sha1 {
    private val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
    private val w = IntArray(80)
    private val buffer = ByteArray(64)
    private var length = 0L

    // The working state before steps 58 and 65, the two points a recompression starts from.
    private val state58 = IntArray(5)
    private val state65 = IntArray(5)

    /** Whether the bytes so far, or after [digest] the whole input, carry the mark of a collision attack. */
    var collision: Boolean = false
        private set

    /** Adds the bytes of [input] from [from] until [to]. */
    fun update(input: ByteArray, from: Int = 0, to: Int = input.size) {
        var at = from
        val held = (length and 63).toInt()
        length += to - from
        if (held > 0) {
            val taken = minOf(64 - held, to - at)
            input.copyInto(buffer, held, at, at + taken)
            at += taken
            if (held + taken < 64) return
            block(buffer, 0)
        }
        while (to - at >= 64) {
            block(input, at)
            at += 64
        }
        input.copyInto(buffer, 0, at, to)
    }

    /** The 20 bytes of the digest. The instance is finished with. */
    fun digest(): ByteArray {
        val bits = length * 8
        var held = (length and 63).toInt()
        buffer[held++] = 0x80.toByte()
        if (held > 56) {
            buffer.fill(0, held, 64)
            block(buffer, 0)
            held = 0
        }
        buffer.fill(0, held, 56)
        for (i in 0 until 8) buffer[63 - i] = (bits ushr (8 * i)).toByte()
        block(buffer, 0)
        return ByteArray(20) { (h[it ushr 2] ushr (24 - 8 * (it and 3))).toByte() }
    }

    private fun block(input: ByteArray, at: Int) {
        for (t in 0 until 16) w[t] = input.int32(at + t * 4)
        for (t in 16 until 80) w[t] = (w[t - 3] xor w[t - 8] xor w[t - 14] xor w[t - 16]).rotateLeft(1)
        var suspects = UbcCheck.check(w)

        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]; var e = h[4]
        for (t in 0 until 80) {
            if (t == 58) state58.set(a, b, c, d, e)
            if (t == 65) state65.set(a, b, c, d, e)
            val next = a.rotateLeft(5) + mix(t, b, c, d) + e + w[t]
            e = d; d = c; c = b.rotateLeft(30); b = a; a = next
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e

        while (suspects != 0) {
            val index = suspects.countTrailingZeroBits()
            if (reaches(UbcCheck.step(index), UbcCheck.difference(index))) {
                collision = true
                return
            }
            suspects = suspects and (suspects - 1)
        }
    }

    /**
     * Whether the message that differs from this block by [difference] also ends in the state [h] now holds. That
     * message's steps are run from the state saved before [step], back to its start and on to its end.
     */
    private fun reaches(step: Int, difference: IntArray): Boolean {
        val saved = if (step == 58) state58 else state65

        var a = saved[0]; var b = saved[1]; var c = saved[2]; var d = saved[3]; var e = saved[4]
        for (t in step - 1 downTo 0) {
            // One step undone: b was a, c was b rotated, d was c, e was d, and a is the sum that took e in.
            val before = a - b.rotateLeft(5) - mix(t, c.rotateRight(30), d, e) - (w[t] xor difference[t])
            a = b; b = c.rotateRight(30); c = d; d = e; e = before
        }
        val a0 = a; val b0 = b; val c0 = c; val d0 = d; val e0 = e

        a = saved[0]; b = saved[1]; c = saved[2]; d = saved[3]; e = saved[4]
        for (t in step until 80) {
            val next = a.rotateLeft(5) + mix(t, b, c, d) + e + (w[t] xor difference[t])
            e = d; d = c; c = b.rotateLeft(30); b = a; a = next
        }
        return a0 + a == h[0] && b0 + b == h[1] && c0 + c == h[2] && d0 + d == h[3] && e0 + e == h[4]
    }

    /** The round function and constant of step [t]. */
    private fun mix(t: Int, b: Int, c: Int, d: Int): Int = when {
        t < 20 -> ((b and c) or (b.inv() and d)) + 0x5A827999
        t < 40 -> (b xor c xor d) + 0x6ED9EBA1
        t < 60 -> ((b and c) or (b and d) or (c and d)) + 0x8F1BBCDC.toInt()
        else -> (b xor c xor d) + 0xCA62C1D6.toInt()
    }

    private fun IntArray.set(a: Int, b: Int, c: Int, d: Int, e: Int) {
        this[0] = a; this[1] = b; this[2] = c; this[3] = d; this[4] = e
    }
}
