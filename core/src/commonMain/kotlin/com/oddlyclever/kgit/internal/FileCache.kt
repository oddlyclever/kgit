package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitFile
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.notFound
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reads any part of files that never change, which packs and their indexes are, keeping the blocks used last in memory
 * and few files open, however many packs there are.
 *
 * Safe to use from several coroutines; one block is read at a time.
 */
internal class FileCache(private val storage: GitStorage, cacheBytes: Int) {
    private val lock = Mutex()
    private val mostBlocks = maxOf(8, cacheBytes / BLOCK)
    private var files = 0L

    // Both in the order they were last used, the oldest first.
    private val blocks = LinkedHashMap<Long, ByteArray>()
    private val open = LinkedHashMap<String, GitFile>()

    /** The file at [path]; it is opened to learn its size. */
    suspend fun file(path: String): CachedFile = lock.withLock {
        CachedFile(this, path, opened(path).size, files++)
    }

    suspend fun block(file: CachedFile, index: Long): ByteArray = lock.withLock {
        val key = file.number * MOST_BLOCKS_OF_A_FILE + index
        val bytes = blocks.remove(key) ?: run {
            val position = index * BLOCK
            val expected = minOf(BLOCK.toLong(), file.size - position).toInt()
            opened(file.path).read(position, expected).also {
                if (it.size != expected) damaged("${file.path} ends before it should")
            }
        }
        blocks[key] = bytes
        if (blocks.size > mostBlocks) blocks.remove(blocks.keys.first())
        bytes
    }

    /** Closes every file. One that is read again is opened again. */
    suspend fun close() = lock.withLock {
        blocks.clear()
        val all = open.values.toList()
        open.clear()
        all.forEach { it.close() }
    }

    private suspend fun opened(path: String): GitFile {
        val file = open.remove(path) ?: storage.open(path) ?: notFound("$path is not there any more")
        open[path] = file
        if (open.size > MOST_OPEN) open.remove(open.keys.first())?.close()
        return file
    }

    companion object {
        const val BLOCK = 32 * 1024
        private const val MOST_OPEN = 16

        /** 2^36 blocks of 32 KiB is far past any file system's largest file. */
        private const val MOST_BLOCKS_OF_A_FILE = 1L shl 36
    }
}

/** One file of a [FileCache]. */
internal class CachedFile(private val cache: FileCache, val path: String, val size: Long, val number: Long) {

    /** The [count] bytes at [position], all of them. */
    suspend fun read(position: Long, count: Int): ByteArray {
        if (position < 0 || position > size - count) damaged("$path ends before it should")
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            val from = position + done
            val block = cache.block(this, from / FileCache.BLOCK)
            val at = (from % FileCache.BLOCK).toInt()
            val taken = minOf(count - done, block.size - at)
            block.copyInto(out, done, at, at + taken)
            done += taken
        }
        return out
    }

    /** Decompresses the stream at [position], which should hold [expected] bytes, and end before [end]. */
    suspend fun inflate(position: Long, expected: Int, end: Long): ByteArray {
        val inflater = Inflater(expected)
        var at = position
        while (!inflater.finished) {
            if (at >= end) damaged("A compressed stream in $path is cut short")
            val block = cache.block(this, at / FileCache.BLOCK)
            val from = (at % FileCache.BLOCK).toInt()
            val to = minOf(block.size.toLong(), from + (end - at)).toInt()
            at += inflater.feed(block, from, to) - from
        }
        if (inflater.size != expected) damaged("A compressed stream in $path holds ${inflater.size} bytes and not $expected")
        return inflater.output.let { if (it.size == expected) it else it.copyOf(expected) }
    }
}
