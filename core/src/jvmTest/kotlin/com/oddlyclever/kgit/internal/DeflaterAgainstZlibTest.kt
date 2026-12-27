package com.oddlyclever.kgit.internal

import java.util.zip.Deflater as ZlibDeflater
import java.util.zip.Inflater as Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** What kgit compresses, inflated by zlib itself and by kgit's own, and how its size compares with zlib's. */
class DeflaterAgainstZlibTest {
    private val random = Random(20261215)

    private fun content(): ByteArray {
        val size = when (random.nextInt(5)) { 0 -> random.nextInt(4); 1 -> random.nextInt(300); 2 -> random.nextInt(5000); 3 -> random.nextInt(200_000); else -> random.nextInt(70_000, 300_000) }
        val alphabet = listOf(1, 2, 5, 60, 256).random(random)
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            if (i > 10 && random.nextInt(3) == 0) {
                val distance = random.nextInt(1, minOf(i, 40_000) + 1)
                repeat(random.nextInt(3, 400)) { if (i < size) { out[i] = out[i - distance]; i++ } }
            } else {
                out[i++] = (random.nextInt(alphabet) * random.nextInt(alphabet) / maxOf(1, alphabet - 1)).toByte()
            }
        }
        return out
    }

    private fun zlibInflate(compressed: ByteArray, size: Int): ByteArray {
        val zlib = Zlib()
        zlib.setInput(compressed)
        val out = ByteArray(size + 1)
        var n = 0
        while (!zlib.finished()) {
            val got = zlib.inflate(out, n, out.size - n)
            if (got == 0 && !zlib.finished() && zlib.needsInput()) error("cut short")
            n += got
        }
        check(zlib.remaining == 0) { "bytes after the stream" }
        zlib.end()
        return out.copyOf(n)
    }

    @Test
    fun zlib_inflates_what_kgit_compresses() {
        var ours = 0L
        var theirs = 0L
        repeat(400) {
            val input = content()
            val compressed = Deflater.zlib(input)
            assertContentEquals(input, zlibInflate(compressed, input.size))
            val inflater = Inflater(input.size + 1)
            inflater.feed(compressed, 0, compressed.size)
            assertTrue(inflater.finished)
            assertContentEquals(input, inflater.output.copyOf(inflater.size))
            val zlib = ZlibDeflater()
            zlib.setInput(input)
            zlib.finish()
            val buffer = ByteArray(input.size + 1024)
            val made = zlib.deflate(buffer)
            zlib.end()
            ours += compressed.size
            theirs += made
        }
        println("kgit $ours bytes, zlib $theirs")
        // Within a tenth of zlib's usual level.
        assertTrue(ours < theirs * 11 / 10, "kgit $ours bytes, zlib $theirs")
    }

    @Test
    fun text_compresses_about_as_zlib_does() {
        val text = buildString { repeat(3000) { append("    val line$it = compute(${it * 7 % 13}, \"name $it\") // comment ${it % 17}\n") } }.encodeToByteArray()
        val ours = Deflater.zlib(text).size
        val zlib = ZlibDeflater()
        zlib.setInput(text)
        zlib.finish()
        val theirs = zlib.deflate(ByteArray(text.size))
        println("text: kgit $ours bytes, zlib $theirs")
        assertTrue(ours < theirs * 11 / 10, "kgit $ours bytes, zlib $theirs")
    }
}
