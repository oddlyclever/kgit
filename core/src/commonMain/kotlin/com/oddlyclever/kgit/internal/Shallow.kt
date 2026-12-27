package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged

/**
 * git's record of where a shallow repository's history stops: `shallow` in the repository's directory, one commit a
 * line, each one whose parents are named and not there. No file, or an empty one, is a repository with all its history.
 */
internal object Shallow {
    suspend fun read(storage: GitStorage, directory: String, limits: GitLimits): Set<ObjectId> =
        storage.readWhole("$directory/shallow", limits)?.decodeToString().orEmpty().lines().filter(String::isNotBlank)
            .mapTo(HashSet()) { ObjectId.parseOrNull(it.trim()) ?: damaged("shallow has a line that is not an object id") }

    /** Writes [commits] as git does, sorted, under git's lock; none at all removes the file, as git does. */
    suspend fun write(storage: WritableGitStorage, directory: String, commits: Set<ObjectId>) {
        val path = "$directory/shallow"
        if (commits.isEmpty()) {
            if (storage.kind(path) != null) storage.remove(path)
            return
        }
        storage.replace(path, commits.map { it.toString() }.sorted().joinToString("") { "$it\n" }.encodeToByteArray())
    }
}
