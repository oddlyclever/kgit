@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Paths
import com.oddlyclever.kgit.internal.asText
import com.oddlyclever.kgit.internal.bytesOf
import com.oddlyclever.kgit.internal.closeWritable
import com.oddlyclever.kgit.internal.directoryMade
import com.oddlyclever.kgit.internal.directoryOrNull
import com.oddlyclever.kgit.internal.fileMade
import com.oddlyclever.kgit.internal.fileOf
import com.oddlyclever.kgit.internal.fileOrNull
import com.oddlyclever.kgit.internal.hasPrivateStorage
import com.oddlyclever.kgit.internal.lengthOf
import com.oddlyclever.kgit.internal.moved
import com.oddlyclever.kgit.internal.namesIn
import com.oddlyclever.kgit.internal.privateRoot
import com.oddlyclever.kgit.internal.removed
import com.oddlyclever.kgit.internal.sizeOf
import com.oddlyclever.kgit.internal.toByteArray
import com.oddlyclever.kgit.internal.toView
import com.oddlyclever.kgit.internal.writableOf
import com.oddlyclever.kgit.internal.writeTo
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlinx.coroutines.await

/**
 * The browser's private storage for this site, the origin-private file system: files a page keeps between visits, which
 * the person does not see and no other site can read.
 *
 * Paths start at the root of that storage, so `/notes` is a directory `notes` there. It works on a page and in a worker.
 *
 * The browser has no way to create a file only where there is none, in one step, so two pages of the site writing one
 * repository at once can both think they hold git's lock. Give each repository to one page, or one worker.
 *
 * @throws GitException [GitFailure.Unsupported] when the browser has no such storage, which is so on a page that did
 *   not come over HTTPS or from this machine.
 */
class BrowserStorage : WritableGitStorage {
    init {
        if (!hasPrivateStorage()) unsupported("This browser gives this page no private storage")
    }

    override suspend fun realPath(path: String): String? = Paths.normal(path).takeIf { kind(it) != null }

    override suspend fun kind(path: String): StorageKind? = reading(path) {
        val full = Paths.normal(path)
        val parent = directory(Paths.parent(full) ?: return@reading StorageKind.Directory) ?: return@reading null
        when {
            fileOrNull(parent, Paths.name(full)).await<JsAny?>() != null -> StorageKind.File
            directoryOrNull(parent, Paths.name(full)).await<JsAny?>() != null -> StorageKind.Directory
            else -> null
        }
    }

    override suspend fun list(path: String): List<String> = reading(path) {
        directory(Paths.normal(path))?.let { found -> asText(namesIn(found).await()).split('/').filter(String::isNotEmpty) }
    }.orEmpty()

    override suspend fun open(path: String): GitFile? = reading(path) {
        val full = Paths.normal(path)
        val handle = Paths.parent(full)?.let { directory(it) }?.let { fileOrNull(it, Paths.name(full)).await<JsAny?>() }
        handle?.let { BrowserFile(path, fileOf(it).await()) }
    }

    override suspend fun makeDirectory(path: String) {
        writing(path) {
            var here: JsAny = privateRoot().await()
            for (name in Paths.normal(path).split('/')) if (name.isNotEmpty()) here = directoryMade(here, name).await()
        }
    }

    override suspend fun create(path: String): GitOutput = writing(path) {
        val full = Paths.normal(path)
        val parent = Paths.parent(full)?.let { directory(it) } ?: unwritable(path, "the directory it is in is not there")
        val handle = fileMade(parent, Paths.name(full)).await<JsAny?>() ?: unwritable(path, "something is there already")
        BrowserOutput(path, writableOf(handle).await())
    }

    override suspend fun move(from: String, to: String) {
        writing(to) {
            val source = Paths.normal(from)
            val target = Paths.normal(to)
            val sourceParent = Paths.parent(source)?.let { directory(it) } ?: unwritable(from, "there is no file there")
            val handle = fileOrNull(sourceParent, Paths.name(source)).await<JsAny?>() ?: unwritable(from, "there is no file there")
            val targetParent = Paths.parent(target)?.let { directory(it) } ?: unwritable(to, "the directory it is in is not there")
            moved(handle, sourceParent, Paths.name(source), targetParent, Paths.name(target)).await<JsAny?>()
        }
    }

    override suspend fun remove(path: String) {
        writing(path) {
            val full = Paths.normal(path)
            val parent = Paths.parent(full)?.let { directory(it) } ?: return@writing
            removed(parent, Paths.name(full)).await<JsAny?>()
        }
    }

    private suspend fun directory(full: String): JsAny? {
        var here: JsAny = privateRoot().await()
        for (name in full.split('/')) if (name.isNotEmpty()) here = directoryOrNull(here, name).await<JsAny?>() ?: return null
        return here
    }
}

private class BrowserFile(private val path: String, private val file: JsAny) : GitFile {
    override val size: Long = sizeOf(file).toLong()

    override suspend fun read(position: Long, count: Int): ByteArray {
        if (position >= size) return ByteArray(0)
        val bytes: JsAny = reading(path) { bytesOf(file, position.toDouble(), position.toDouble() + count).await() }
        return toByteArray(bytes, lengthOf(bytes))
    }

    override suspend fun close() {}
}

private class BrowserOutput(private val path: String, private val writable: JsAny) : GitOutput {
    private var closed = false

    override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
        if (from == to) return
        writing(path) { writeTo(writable, toView(bytes, from, to)).await<JsAny?>() }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        writing(path) { closeWritable(writable).await<JsAny?>() }
    }
}

private inline fun <T> writing(path: String, write: () -> T): T = try {
    write()
} catch (e: CancellationException) {
    throw e
} catch (e: GitException) {
    throw e
} catch (e: Throwable) {
    unwritable(path, e.message, e)
}

// A rejected promise arrives as a plain Throwable in wasm and as whatever JavaScript threw in JS.
private inline fun <T> reading(path: String, read: () -> T): T = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: GitException) {
    throw e
} catch (e: Throwable) {
    unreadable(path, e.message, e)
}

actual fun diskStorage(): WritableGitStorage =
    unsupported("A browser has no file system a page can name paths in; use BrowserStorage or MemoryStorage")
