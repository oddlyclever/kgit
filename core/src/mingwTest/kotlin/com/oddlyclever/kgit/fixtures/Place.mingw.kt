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
import kotlinx.cinterop.wcstr
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fwrite
import platform.posix.getenv
import platform.windows.CreateDirectoryW
import platform.windows.DeleteFileW
import platform.windows.RemoveDirectoryW

internal actual suspend fun withPlace(use: suspend (Place) -> Unit) {
    val temporary = getenv("TEMP")?.toKString()?.replace('\\', '/')?.trimEnd('/') ?: "C:/Windows/Temp"
    val directory = "$temporary/kgit-${Random.nextLong().toULong()}"
    val made = mutableListOf<() -> Unit>()
    fun make(path: String) {
        check(CreateDirectoryW(path, null) != 0) { "$path could not be made" }
        made += { RemoveDirectoryW(path) }
    }
    make(directory)
    try {
        use(object : Place {
            override val storage: GitStorage = diskStorage()
            override val root: String = directory
            override suspend fun makeDirectory(path: String) = make("$directory/$path")
            override suspend fun write(path: String, bytes: ByteArray) {
                val full = "$directory/$path"
                val file = checkNotNull(_wfopen(full.wcstr, "wb".wcstr)) { "$full could not be written" }
                if (bytes.isNotEmpty()) bytes.usePinned { fwrite(it.addressOf(0), 1u, bytes.size.convert(), file) }
                fclose(file)
                made += { DeleteFileW(full) }
            }
        })
    } finally {
        // kgit writes there too, so everything below it goes, not only what the test made.
        diskStorage().removeAll(directory)
    }
}
