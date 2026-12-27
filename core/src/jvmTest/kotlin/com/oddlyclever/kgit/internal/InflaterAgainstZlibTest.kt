package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater as Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The decompressor beside zlib itself, over thousands of streams zlib made and others damaged from them. */
class InflaterAgainstZlibTest {

    private val random = Random(20261214)

    private fun content(): ByteArray {
        val size = when (random.nextInt(4)) { 0 -> random.nextInt(4); 1 -> random.nextInt(300); 2 -> random.nextInt(5000); else -> random.nextInt(200_000) }
        val alphabet = listOf(1, 2, 5, 60, 256).random(random)
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            if (i > 10 && random.nextInt(3) == 0) {
                val distance = random.nextInt(1, minOf(i, 32_768) + 1)
                repeat(random.nextInt(3, 400)) { if (i < size) { out[i] = out[i - distance]; i++ } }
            } else {
                // Skewed, so some symbols are rare and their codes long.
                out[i++] = (random.nextInt(alphabet) * random.nextDouble()).toInt().toByte()
            }
        }
        return out
    }

    private fun deflate(content: ByteArray): ByteArray {
        val deflater = Deflater(random.nextInt(0, 10))
        deflater.setStrategy(listOf(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY).random(random))
        deflater.setInput(content)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val piece = ByteArray(8192)
        while (!deflater.finished()) out.write(piece, 0, deflater.deflate(piece))
        deflater.end()
        return out.toByteArray()
    }

    private fun inflate(stream: ByteArray, limit: Int, piece: Int): Inflater {
        val inflater = Inflater(limit)
        var at = 0
        while (!inflater.finished && at < stream.size) at = inflater.feed(stream, at, minOf(at + piece, stream.size))
        if (inflater.finished) assertEquals(streamEnd, at, "the index after the stream")
        return inflater
    }

    private var streamEnd = 0

    @Test
    fun what_zlib_compresses() {
        repeat(3000) { round ->
            val content = content()
            val stream = deflate(content)
            streamEnd = stream.size
            // Something always follows a stream in a pack, and must not be touched.
            val followed = stream + random.nextBytes(random.nextInt(10))
            val inflater = inflate(followed, content.size, if (stream.size < 5000) random.nextInt(1, 40) else random.nextInt(500, 9000))
            assertTrue(inflater.finished, "round $round finished")
            assertContentEquals(content, inflater.output.copyOf(inflater.size), "round $round")
        }
    }

    @Test
    fun damaged_streams_end_as_zlib_ends_them() {
        repeat(20_000) { round ->
            val content = random.nextBytes(random.nextInt(60)) + ByteArray(random.nextInt(200)) { (it % 7).toByte() }
            val stream = deflate(content)
            repeat(random.nextInt(1, 4)) { stream[random.nextInt(stream.size)] = random.nextInt().toByte() }
            val expected = zlib(stream)
            val actual = try {
                streamEnd = stream.size
                val inflater = Inflater(LIMIT)
                inflater.feed(stream, 0, stream.size)
                if (inflater.finished) inflater.output.copyOf(inflater.size) else null
            } catch (e: GitException) {
                assertEquals(GitFailure.Damaged, e.failure)
                null
            }
            assertContentEquals(expected, actual, "round $round")
        }
    }

    private fun zlib(stream: ByteArray): ByteArray? {
        val zlib = Zlib()
        try {
            zlib.setInput(stream)
            val out = ByteArray(LIMIT + 1)
            val size = zlib.inflate(out)
            return if (zlib.finished() && size <= LIMIT) out.copyOf(size) else null
        } catch (_: DataFormatException) {
            return null
        } finally {
            zlib.end()
        }
    }

    private companion object {
        const val LIMIT = 100_000
    }
}
