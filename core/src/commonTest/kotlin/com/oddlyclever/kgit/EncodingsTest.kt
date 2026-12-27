package com.oddlyclever.kgit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A commit's message in another encoding, decoded by each platform's own decoder. */
class EncodingsTest {
    private fun commit(encoding: String?, message: ByteArray): Commit {
        val head = buildString {
            append("tree ${"4b825dc642cb6eb9a060e54bf8d69288fbee4904"}\n")
            append("author A. Author <author@example.com> 1700000000 +0000\n")
            append("committer C. Committer <committer@example.com> 1700000000 +0000\n")
            if (encoding != null) append("encoding $encoding\n")
            append("\n")
        }.encodeToByteArray()
        return Commit.read(ObjectId.parse("0123456789012345678901234567890123456789"), head + message)
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun other_encodings_are_decoded_by_the_platform() {
        // "Łódź" in ISO-8859-2.
        val polish = commit("ISO-8859-2", bytes(0xa3, 0xf3, 0x64, 0xbc, 0x0a))
        assertEquals("Łódź\n", polish.message)
        assertEquals("ISO-8859-2", polish.encoding)
        assertTrue(polish.encodingKnown)
        // "日本" in Shift_JIS.
        assertEquals("日本\n", commit("Shift_JIS", bytes(0x93, 0xfa, 0x96, 0x7b, 0x0a)).message)
        // "Привет" in KOI8-R.
        assertEquals("Привет\n", commit("KOI8-R", bytes(0xf0, 0xd2, 0xc9, 0xd7, 0xc5, 0xd4, 0x0a)).message)
    }

    @Test
    fun utf8_and_unknown_encodings() {
        val plain = commit(null, "plain\n".encodeToByteArray())
        assertNull(plain.encoding)
        assertTrue(plain.encodingKnown)
        assertNull(commit("UTF-8", "plain\n".encodeToByteArray()).encoding)
        val unknown = commit("x-no-such-encoding", bytes(0x41, 0x0a))
        assertFalse(unknown.encodingKnown)
        assertEquals("A\n", unknown.message)
    }
}
