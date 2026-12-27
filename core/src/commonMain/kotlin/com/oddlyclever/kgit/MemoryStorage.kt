@file:OptIn(ExperimentalAtomicApi::class)

package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Paths
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Files held in memory, for a browser, a test, or a repository that came from somewhere other than a disk.
 *
 * ```kotlin
 * val storage = MemoryStorage()
 * unpacked.forEach { (path, bytes) -> storage.put("/notes/$path", bytes) }
 * val repository = Repository.open("/notes", storage)
 * ```
 *
 * A path with no `/` in front is the same as with one. It may be read and written from several threads at once, by the
 * application and by kgit: each change is seen whole or not at all.
 */
class MemoryStorage : WritableGitStorage {
    private class State(val files: Map<String, ByteArray>, val directories: Map<String, Set<String>>)

    private val state = AtomicReference(State(emptyMap(), mapOf("/" to emptySet())))

    /**
     * Puts a file holding [bytes] at [path], replacing one that is there, and makes the directories it needs.
     *
     * The array is used as it is, not copied, so it must not be changed afterwards.
     */
    fun put(path: String, bytes: ByteArray) {
        val full = Paths.normal(path)
        change { files, directories ->
            require(full !in directories) { "$full is a directory" }
            addDirectory(Paths.parent(full) ?: "/", files, directories)
            directories[Paths.parent(full) ?: "/"] = directories.getValue(Paths.parent(full) ?: "/") + Paths.name(full)
            files[full] = bytes
        }
    }

    /** Makes an empty directory at [path], and those it is in. git needs `refs` to exist even when it holds nothing. */
    fun putDirectory(path: String) {
        val full = Paths.normal(path)
        change { files, directories -> addDirectory(full, files, directories) }
    }

    override suspend fun realPath(path: String): String? = Paths.normal(path).takeIf { state.load().let { now -> it in now.files || it in now.directories } }

    override suspend fun kind(path: String): StorageKind? {
        val now = state.load()
        return when (Paths.normal(path)) {
            in now.files -> StorageKind.File
            in now.directories -> StorageKind.Directory
            else -> null
        }
    }

    override suspend fun list(path: String): List<String> = state.load().directories[Paths.normal(path)].orEmpty().toList()

    override suspend fun open(path: String): GitFile? = state.load().files[Paths.normal(path)]?.let(::MemoryFile)

    override suspend fun makeDirectory(path: String) {
        val full = Paths.normal(path)
        if (full in state.load().files) unwritable(full, "a file is there")
        putDirectory(full)
    }

    override suspend fun create(path: String): GitOutput {
        val full = Paths.normal(path)
        val parent = Paths.parent(full) ?: unwritable(full, "it is the root")
        change { files, directories ->
            if (full in files || full in directories) unwritable(full, "something is there already")
            if (parent !in directories) unwritable(full, "there is no directory $parent")
            directories[parent] = directories.getValue(parent) + Paths.name(full)
            files[full] = ByteArray(0)
        }
        return MemoryOutput(full)
    }

    override suspend fun move(from: String, to: String) {
        val source = Paths.normal(from)
        val target = Paths.normal(to)
        if (source == target) return
        change { files, directories ->
            val bytes = files[source] ?: unwritable(source, "there is no file there")
            if (target in directories) unwritable(target, "a directory is there")
            val parent = Paths.parent(target) ?: "/"
            if (parent !in directories) unwritable(target, "there is no directory $parent")
            files.remove(source)
            directories[Paths.parent(source) ?: "/"] = directories.getValue(Paths.parent(source) ?: "/") - Paths.name(source)
            directories[parent] = directories.getValue(parent) + Paths.name(target)
            files[target] = bytes
        }
    }

    override suspend fun remove(path: String) {
        val full = Paths.normal(path)
        if (full == "/") unwritable(full, "it is the root")
        change { files, directories ->
            when {
                full in files -> files.remove(full)
                full in directories -> {
                    if (directories.getValue(full).isNotEmpty()) unwritable(full, "the directory is not empty")
                    directories.remove(full)
                }
                else -> return@change
            }
            val parent = Paths.parent(full) ?: "/"
            directories[parent] = directories.getValue(parent) - Paths.name(full)
        }
    }

    private inline fun change(edit: (MutableMap<String, ByteArray>, MutableMap<String, Set<String>>) -> Unit) {
        while (true) {
            val before = state.load()
            val files = before.files.toMutableMap()
            val directories = before.directories.toMutableMap()
            edit(files, directories)
            if (state.compareAndSet(before, State(files, directories))) return
        }
    }

    private fun addDirectory(full: String, files: Map<String, ByteArray>, directories: MutableMap<String, Set<String>>) {
        require(full !in files) { "$full is a file" }
        if (full in directories) return
        val parent = Paths.parent(full) ?: "/"
        addDirectory(parent, files, directories)
        directories[parent] = directories.getValue(parent) + Paths.name(full)
        directories[full] = emptySet()
    }

    private class MemoryFile(private val bytes: ByteArray) : GitFile {
        override val size: Long get() = bytes.size.toLong()

        override suspend fun read(position: Long, count: Int): ByteArray {
            if (position >= bytes.size) return ByteArray(0)
            return bytes.copyOfRange(position.toInt(), minOf(position + count, bytes.size.toLong()).toInt())
        }

        override suspend fun close() {}
    }

    /** Gathers what is written, and puts it in the file when it is closed. */
    private inner class MemoryOutput(private val path: String) : GitOutput {
        private var bytes = ByteArray(1024)
        private var size = 0
        private var closed = false

        override suspend fun write(bytes: ByteArray, from: Int, to: Int) {
            check(!closed) { "$path is closed" }
            val count = to - from
            if (size + count > this.bytes.size) {
                if (size.toLong() + count > Int.MAX_VALUE - 8) unwritable(path, "a file in memory cannot be that large")
                this.bytes = this.bytes.copyOf(maxOf(size + count, minOf(Int.MAX_VALUE - 8L, this.bytes.size * 2L).toInt()))
            }
            bytes.copyInto(this.bytes, size, from, to)
            size += count
        }

        override suspend fun close() {
            if (closed) return
            closed = true
            val finished = bytes.copyOf(size)
            change { files, _ -> if (path in files) files[path] = finished }
        }
    }
}
