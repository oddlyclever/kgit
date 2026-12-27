package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.damaged

/**
 * The files git keeps while a merge is in progress, in its own directory: `MERGE_HEAD`, the commits being merged, one
 * a line; `MERGE_MSG`, the message proposed for the commit that finishes it; and `MERGE_MODE`, `no-ff` when a merge
 * commit was asked for. git and kgit both read and write them, so either can finish a merge the other began.
 */
internal class MergeFiles(private val storage: GitStorage, private val gitDirectory: String, private val limits: GitLimits) {
    /** The commits being merged; empty when no merge is in progress. */
    suspend fun heads(): List<ObjectId> {
        val text = storage.readWhole("$gitDirectory/MERGE_HEAD", limits)?.decodeToString() ?: return emptyList()
        return text.lines().filter { it.isNotBlank() }.map { ObjectId.parseOrNull(it.trim()) ?: damaged("MERGE_HEAD names something that is not a commit") }
    }

    suspend fun message(): String? = storage.readWhole("$gitDirectory/MERGE_MSG", limits)?.decodeToString()

    suspend fun noFastForward(): Boolean = storage.readWhole("$gitDirectory/MERGE_MODE", limits)?.decodeToString()?.trim() == "no-ff"

    suspend fun write(writable: WritableGitStorage, heads: List<ObjectId>, message: String, noFastForward: Boolean) {
        writable.replace("$gitDirectory/MERGE_HEAD", heads.joinToString("") { "$it\n" }.encodeToByteArray())
        writable.replace("$gitDirectory/MERGE_MODE", (if (noFastForward) "no-ff" else "").encodeToByteArray())
        writable.replace("$gitDirectory/MERGE_MSG", message.encodeToByteArray())
    }

    /** Clears the merge's state, as a commit or an abort does; `AUTO_MERGE`, which git writes beside them, too. */
    suspend fun clear(writable: WritableGitStorage) {
        for (name in NAMES) if (storage.stat("$gitDirectory/$name") != null) writable.remove("$gitDirectory/$name")
    }

    private companion object {
        val NAMES = listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "AUTO_MERGE")
    }
}
