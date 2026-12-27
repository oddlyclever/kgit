package com.oddlyclever.kgit

/**
 * The files of any commit, read from the repository and not from the working tree. See [Repository.files].
 *
 * A path is from the top of the commit, with `/` between its parts and none in front: `src/main.c`. The empty path is
 * the top itself. Each function takes a commit, a tag that leads to one, or a tree.
 */
class RepositoryFiles internal constructor(private val objects: ObjectDatabase) {
    /**
     * What is in the directory [path] of [commit], in git's order, not looking into the directories below it.
     *
     * @throws GitException [GitFailure.NotFound] when there is no directory there.
     */
    suspend fun list(commit: ObjectId, path: String = ""): List<TreeEntry> {
        val top = objects.tree(commit)
        if (path.isEmpty()) return top.entries
        val entry = entry(top, path)
        if (entry?.mode != FileMode.Directory) notFound("There is no directory $path in $commit")
        return objects.tree(entry.id).entries
    }

    /** What is at [path] in [commit], or null when there is nothing. */
    suspend fun find(commit: ObjectId, path: String): TreeEntry? = entry(objects.tree(commit), path)

    /**
     * The file at [path] in [commit]: for a symbolic link, the path it leads to.
     *
     * In a partial clone, a file read for the first time is fetched from the server and kept; see [isOnDevice].
     *
     * @throws GitException [GitFailure.NotFound] when there is nothing there, or it is a directory or a submodule, and
     *   [GitFailure.TooLarge] when it is larger than [GitLimits.maxObjectBytes]. In a partial clone, also
     *   [GitFailure.Network] when the file has to be fetched and cannot be, as [ObjectDatabase.read] says.
     */
    suspend fun read(commit: ObjectId, path: String): RepositoryFile {
        val entry = find(commit, path) ?: notFound("There is no $path in $commit")
        if (entry.mode == FileMode.Directory || entry.mode == FileMode.Submodule) notFound("$path is a ${entry.mode.name.lowercase()} in $commit, and not a file")
        val blob = objects.read(entry.id) as? Blob ?: damaged("$path in $commit is not stored as a file")
        return RepositoryFile(path, entry.mode, entry.id, blob.bytes)
    }

    /**
     * Whether what is at [path] in [commit] is on this device, without fetching it: always, but for a file in a partial
     * clone that has not been read yet; see [Contents.WhenOpened]. False when nothing is there, and for a submodule,
     * whose commit is another repository's.
     */
    suspend fun isOnDevice(commit: ObjectId, path: String): Boolean = find(commit, path)?.let { objects.contains(it.id) } ?: false

    internal suspend fun entry(top: Tree, path: String): TreeEntry? {
        var here = top
        val parts = path.split('/')
        for ((i, part) in parts.withIndex()) {
            val entry = here.entry(part) ?: return null
            if (i == parts.lastIndex) return entry
            if (entry.mode != FileMode.Directory) return null
            here = objects.read(entry.id) as? Tree ?: damaged("${parts.take(i + 1).joinToString("/")} is not stored as a directory")
        }
        return null
    }
}

/** A file as it was in a commit; see [RepositoryFiles.read]. */
class RepositoryFile internal constructor(
    /** Where it is in the commit. */
    val path: String,
    /** Whether it is an ordinary file, one that can be run, or a symbolic link. */
    val mode: FileMode,
    /** The id of its contents, the same for the same contents anywhere. */
    val id: ObjectId,
    /** The contents. Yours to keep or change. */
    val bytes: ByteArray,
) {
    /** The contents read as UTF-8, with a replacement character where they are not. */
    fun text(): String = bytes.decodeToString()

    override fun toString(): String = "RepositoryFile($path, $mode, ${bytes.size} bytes)"
}
