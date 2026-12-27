package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.diskStorage
import java.io.File
import java.nio.file.Files

internal actual suspend fun withPlace(use: suspend (Place) -> Unit) {
    val directory = Files.createTempDirectory("kgit").toRealPath().toFile()
    try {
        use(object : Place {
            override val storage: GitStorage = diskStorage()
            override val root: String = directory.path.replace('\\', '/')
            override suspend fun makeDirectory(path: String) { File(directory, path).mkdirs() }
            override suspend fun write(path: String, bytes: ByteArray) = File(directory, path).writeBytes(bytes)
            override suspend fun link(path: String, target: String): Boolean =
                runCatching { Files.createSymbolicLink(File(directory, path).toPath(), File(target).toPath()) }.isSuccess
        })
    } finally {
        directory.deleteRecursively()
    }
}
