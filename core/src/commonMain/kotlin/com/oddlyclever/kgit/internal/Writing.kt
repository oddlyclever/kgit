package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.unwritable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Replaces the file at [path] with [bytes] as git does: written to `path.lock`, which no one else may hold meanwhile,
 * then moved over it, so that a reader sees the old file or the new one and never half of either.
 */
internal suspend fun WritableGitStorage.replace(path: String, bytes: ByteArray) {
    Paths.parent(path)?.let { makeDirectory(it) }
    val lock = "$path.lock"
    val output = create(lock)
    try {
        output.write(bytes)
        output.close()
        if (kind(path) == StorageKind.Directory) unwritable(path, "a directory is there")
        move(lock, path)
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            bestEffort { output.close() }
            bestEffort { remove(lock) }
        }
        throw e
    }
}

/** Points the reference [name] at [id], in a file of its own below [directory]. */
internal suspend fun WritableGitStorage.writeReference(directory: String, name: String, id: ObjectId) =
    replace("$directory/$name", "$id\n".encodeToByteArray())

/** Makes the reference [name] lead to the reference [target], as `HEAD` leads to a branch. */
internal suspend fun WritableGitStorage.writeSymbolic(directory: String, name: String, target: String) =
    replace("$directory/$name", "ref: $target\n".encodeToByteArray())

/** Writes `packed-refs` as git does: sorted, with what each annotated tag finally names on the line after it. */
internal suspend fun WritableGitStorage.writePacked(directory: String, references: Map<String, Pair<ObjectId, ObjectId?>>) =
    replace("$directory/packed-refs", packedText(references))

/** `packed-refs` as git writes it, for [references], each with what it finally names when that is another object. */
internal fun packedText(references: Map<String, Pair<ObjectId, ObjectId?>>): ByteArray {
    val text = StringBuilder("# pack-refs with: peeled fully-peeled sorted \n")
    for (name in references.keys.sortedWith(RefNames.order)) {
        val (id, peeled) = references.getValue(name)
        text.append("$id $name\n")
        if (peeled != null && peeled != id) text.append("^$peeled\n")
    }
    return text.toString().encodeToByteArray()
}

/**
 * Removes what is at [path] in a working tree, as [removeAll] does, except a folder with a repository in it, a
 * submodule checked out, which stays as it is, as git leaves it.
 */
internal suspend fun WritableGitStorage.removeFromWorkTree(path: String) {
    if (kind(path) == StorageKind.Directory && kind("$path/.git") != null) return
    removeAll(path)
}

/** Removes everything at and below [path] that is not a symbolic link's target. Nothing happens when nothing is there. */
internal suspend fun WritableGitStorage.removeAll(path: String, depth: Int = 0) {
    if (kind(path) == StorageKind.Directory && depth < MOST_DEPTH) {
        for (name in list(path)) removeAll("$path/$name", depth + 1)
    }
    remove(path)
}

private const val MOST_DEPTH = 256

/** Runs [block], tidying up after a failure, where a second failure must not hide the first. */
internal inline fun bestEffort(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}

/** A configuration file, written in git's layout. */
internal class ConfigWriter {
    private val text = StringBuilder()

    fun section(name: String, subsection: String? = null) {
        text.append('[').append(name)
        if (subsection != null) text.append(" \"").append(subsection.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
        text.append("]\n")
    }

    fun value(name: String, value: String) {
        require('\n' !in value && '\u0000' !in value) { "A configuration value cannot hold a line break" }
        val plain = value.isNotEmpty() && value.none { it in "\"\\#;" } && value.first() != ' ' && value.last() != ' '
        val written = if (plain) value else "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        text.append('\t').append(name).append(" = ").append(written).append('\n')
    }

    fun bytes(): ByteArray = text.toString().encodeToByteArray()
}
