package com.oddlyclever.kgit.internal

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sha1Test {

    private fun hash(input: ByteArray): Pair<String, Boolean> {
        val sha1 = Sha1()
        sha1.update(input)
        return sha1.digest().toHexString() to sha1.collision
    }

    // The examples of FIPS 180-4 and RFC 3174.
    @Test
    fun published_examples() {
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709" to false, hash(ByteArray(0)))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d" to false, hash("abc".encodeToByteArray()))
        assertEquals(
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1" to false,
            hash("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        assertEquals("34aa973cd4c4daa4f61eeb2bdbad27316534016f" to false, hash(ByteArray(1_000_000) { 'a'.code.toByte() }))
    }

    @Test
    fun input_in_pieces_is_the_input() {
        val input = ByteArray(1000) { (it * 31).toByte() }
        val whole = hash(input).first
        for (piece in listOf(1, 3, 55, 56, 63, 64, 65, 127, 999)) {
            val sha1 = Sha1()
            for (from in input.indices step piece) sha1.update(input, from, minOf(from + piece, input.size))
            assertEquals(whole, sha1.digest().toHexString(), "in pieces of $piece")
        }
    }

    // The first 320 bytes of the two PDF files of the SHAttered attack (https://shattered.io), which is where they
    // differ. Their SHA-1 is the same, so what follows does not matter.
    @Test
    fun the_shattered_pair_collides_and_is_noticed() {
        val (one, other) = Shattered.pair
        assertFalse(one.contentEquals(other))
        assertEquals("f92d74e3874587aaf443d1db961d4e26dde13e9c" to true, hash(one))
        assertEquals("f92d74e3874587aaf443d1db961d4e26dde13e9c" to true, hash(other))
    }

    @Test
    fun a_collision_is_still_known_after_more_input() {
        val sha1 = Sha1()
        sha1.update(Shattered.pair.first)
        sha1.update(ByteArray(5000))
        sha1.digest()
        assertTrue(sha1.collision)
    }

    @Test
    fun a_byte_changed_is_no_collision() {
        val changed = Shattered.pair.first.also { it[200] = (it[200] + 1).toByte() }
        assertFalse(hash(changed).second)
    }

    @Test
    fun the_vectors_expand_as_messages_do() {
        // The last words of the first and last of sha1collisiondetection's tables, which are not kept here.
        assertContentEquals(intArrayOf(0x00000803, 0x80000161.toInt(), 0x80000599.toInt()), UbcCheck.difference(0).copyOfRange(77, 80))
        assertContentEquals(intArrayOf(0x80000005.toInt(), 0xc0000082.toInt(), 0xc0000046.toInt()), UbcCheck.difference(31).copyOfRange(77, 80))
    }
}
