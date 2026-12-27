@file:OptIn(ExperimentalForeignApi::class)

package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.diskStorage
import com.oddlyclever.kgit.internal.removeAll
import kotlin.random.Random
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv

/**
 * A new directory on Apple's systems or on Linux, which each make directories with [mkdir] and links with [symlink],
 * given a path and, for a link, its target first; both say whether they did.
 */
internal suspend fun withPosixPlace(
    mkdir: (path: String) -> Boolean,
    symlink: (target: String, path: String) -> Boolean,
    use: suspend (Place) -> Unit,
) {
    val temporary = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
    val directory = "$temporary/kgit-${Random.nextLong().toULong()}"
    fun make(path: String) = check(mkdir(path)) { "$path could not be made" }
    make(directory)
    try {
        val disk = diskStorage()
        val real = checkNotNull(disk.realPath(directory))
        use(object : Place {
            override val storage: GitStorage = disk
            override val root: String = real
            override suspend fun makeDirectory(path: String) = make("$directory/$path")
            override suspend fun write(path: String, bytes: ByteArray) {
                val full = "$directory/$path"
                val file = checkNotNull(fopen(full, "wb")) { "$full could not be written" }
                if (bytes.isNotEmpty()) bytes.usePinned { fwrite(it.addressOf(0), 1u, bytes.size.convert(), file) }
                fclose(file)
            }
            override suspend fun link(path: String, target: String): Boolean = symlink(target, "$directory/$path")
        })
    } finally {
        // kgit writes there too, so everything below it goes, not only what the test made.
        diskStorage().removeAll(directory)
    }
}
