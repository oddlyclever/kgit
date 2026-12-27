package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.MemoryStorage
import kotlin.io.encoding.Base64

/** A repository git wrote, and what git says is in it. Made by `fixtures/make-fixtures.py`. */
internal class Fixture(files: List<String>, private val answers: Map<String, List<String>>) {

    /** Each file by its path, and each directory with no bytes; a directory comes before what is in it. */
    val files: List<Pair<String, ByteArray?>> by lazy { unpack(decode(files)) }

    /** What git answered to the question called [name]. */
    fun answer(name: String): String = decode(answers.getValue(name)).decodeToString()

    /** The repository in memory, at `/`. */
    fun inMemory(): MemoryStorage = MemoryStorage().also { storage ->
        for ((path, bytes) in files) if (bytes == null) storage.putDirectory(path) else storage.put(path, bytes)
    }

    /**
     * Runs [check] with the repository in memory, and again in each place of its own this platform has: the disk, or a
     * browser's private storage. It is given the storage and the directory the repository is in.
     */
    suspend fun everywhere(check: suspend (GitStorage, String) -> Unit) {
        check(inMemory(), "")
        withPlace { place ->
            for ((path, bytes) in files) if (bytes == null) place.makeDirectory(path) else place.write(path, bytes)
            check(place.storage, place.root)
        }
    }

    private companion object {
        fun decode(pieces: List<String>): ByteArray = Base64.decode(pieces.joinToString("") { piece -> piece.filterNot(Char::isWhitespace) })

        fun unpack(archive: ByteArray): List<Pair<String, ByteArray?>> = buildList {
            var at = 0
            fun number(size: Int): Int {
                var value = 0
                repeat(size) { value = (value shl 8) or (archive[at++].toInt() and 0xff) }
                return value
            }
            while (at < archive.size) {
                val length = number(2)
                val name = archive.decodeToString(at, at + length)
                at += length
                val size = number(4)
                add(name to if (size < 0) null else archive.copyOfRange(at, at + size))
                at += maxOf(size, 0)
            }
        }
    }
}

/** A directory of the platform's own storage that a test may fill. */
internal interface Place {
    val storage: GitStorage
    val root: String
    suspend fun makeDirectory(path: String)
    suspend fun write(path: String, bytes: ByteArray)

    /** Makes [path] a symbolic link to [target], or returns false where that cannot be done. */
    suspend fun link(path: String, target: String): Boolean = false
}

/** Runs [use] with a new, empty [Place], and removes it afterwards. */
internal expect suspend fun withPlace(use: suspend (Place) -> Unit)
