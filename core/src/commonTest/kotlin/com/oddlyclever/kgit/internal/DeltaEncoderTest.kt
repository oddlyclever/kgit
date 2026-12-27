package com.oddlyclever.kgit.internal

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deltas kgit writes, which git's format must read back as the object they describe. */
class DeltaEncoderTest {
    @Test
    fun a_delta_makes_its_target() {
        val random = Random(5)
        repeat(300) {
            val base = random.nextBytes(random.nextInt(0, 200_000)).also { bytes ->
                // Repetition, as text and code have, besides randomness.
                if (random.nextBoolean()) for (i in 64 until bytes.size) if (random.nextInt(4) != 0) bytes[i] = bytes[i - 64]
            }
            val target = edited(base, random)
            val delta = DeltaIndex(base).encode(target, Int.MAX_VALUE)!!
            assertContentEquals(target, Delta.apply(base, delta, Int.MAX_VALUE))
        }
    }

    @Test
    fun a_small_edit_is_a_small_delta() {
        val random = Random(9)
        val base = ByteArray(100_000) { ('a' + random.nextInt(26)).code.toByte() }
        val target = base.copyOf().also { it[50_000] = '!'.code.toByte() }
        val delta = DeltaIndex(base).encode(target, Int.MAX_VALUE)!!
        assertTrue(delta.size < 64, "${delta.size} bytes")
        assertContentEquals(target, Delta.apply(base, delta, Int.MAX_VALUE))
        // One no smaller than a limit is not made at all.
        assertNull(DeltaIndex(base).encode(random.nextBytes(1000), 100))
    }

    private fun edited(base: ByteArray, random: Random): ByteArray {
        val out = ArrayList<Byte>(base.size + 100)
        var at = 0
        while (at < base.size) {
            when (random.nextInt(20)) {
                0 -> repeat(random.nextInt(1, 300)) { out += random.nextInt(256).toByte() }
                1 -> at += random.nextInt(1, 300)
                else -> {
                    val take = minOf(base.size - at, random.nextInt(1, 5000))
                    for (i in at until at + take) out += base[i]
                    at += take
                }
            }
        }
        return out.toByteArray()
    }
}
