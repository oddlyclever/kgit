package com.oddlyclever.kgit.lfs

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** SHA-256 against the answers its standard gives, and against itself however the bytes arrive. */
class Sha256Test {
    private fun of(bytes: ByteArray) = Sha256().apply { update(bytes) }.hex()

    @Test
    fun known_answers() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", of(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", of("abc".encodeToByteArray()))
        assertEquals("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1", of("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()))
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", of(ByteArray(1_000_000) { 'a'.code.toByte() }))
    }

    @Test
    fun parts_of_any_size_give_the_same() {
        val random = Random(7)
        for (size in listOf(1, 55, 56, 57, 63, 64, 65, 119, 120, 128, 1000)) {
            val bytes = random.nextBytes(size)
            val whole = of(bytes)
            repeat(20) {
                val sha = Sha256()
                var at = 0
                while (at < size) {
                    val to = minOf(size, at + random.nextInt(0, 80))
                    sha.update(bytes, at, to)
                    at = to
                }
                assertEquals(whole, sha.hex(), "$size bytes in parts")
            }
        }
    }
}
