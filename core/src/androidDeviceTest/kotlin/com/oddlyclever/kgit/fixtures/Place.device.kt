package com.oddlyclever.kgit.fixtures

import android.system.Os
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.diskStorage
import java.io.File

/** In the application's own files, the one place every Android lets it write, and without `java.nio.file`, which Android 7 does not have. */
internal actual suspend fun withPlace(use: suspend (Place) -> Unit) {
    val directory = File.createTempFile("kgit", "").canonicalFile.also { it.delete(); it.mkdirs() }
    try {
        use(object : Place {
            override val storage: GitStorage = diskStorage()
            override val root: String = directory.path
            override suspend fun makeDirectory(path: String) { File(directory, path).mkdirs() }
            override suspend fun write(path: String, bytes: ByteArray) = File(directory, path).writeBytes(bytes)
            override suspend fun link(path: String, target: String): Boolean {
                // Not allowed to fail: a device's own storage has links, so a test without them would prove nothing.
                Os.symlink(target, File(directory, path).path)
                return true
            }
        })
    } finally {
        directory.deleteRecursively()
    }
}
