package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.unsupported

/**
 * What to do with a file of the working tree when it is to be stored, given the filter `.gitattributes` puts it under,
 * which git would run a program for and kgit gives to a [com.oddlyclever.kgit.GitFilter], where the application has one.
 */
internal enum class Storing {
    /** Store its contents: it is under no filter, or one the application does the work of, or storing it as it is does no harm. */
    Contents,

    /** It has not changed since the index recorded it: keep the object recorded, which may be what the filter made of it. */
    AsRecorded,

    /** Storing it as it is would put in the repository what the filter is there to keep out. */
    Refused,
}

/** The files a filter keeps from being stored, gathered so that they are refused together, before anything is written. */
internal class UnrunFilters {
    private val found = ArrayList<Pair<String, String>>()

    fun add(path: String, filter: String) {
        found += path to filter
    }

    /** Refuses, naming the files and their filters, when there are any. */
    fun check(doing: String) {
        if (found.isEmpty()) return
        val named = found.take(NAMED).joinToString(", ") { (path, filter) -> "$path (filter=$filter)" }
        val more = if (found.size > NAMED) " and ${found.size - NAMED} more" else ""
        unsupported(
            "Not $doing: .gitattributes puts $named$more under a filter, which git runs a program for and kgit does not. " +
                "Stored as they are, the files would go into the repository unfiltered. " +
                "Open the repository with a GitFilter that does its work, or name it in Repository.skippedFilters to do without it",
        )
    }

    private companion object {
        const val NAMED = 10
    }
}

/** The pointer Git LFS keeps in git in place of a large file, as far as kgit has to know one without `kgit-lfs`. */
internal object LfsPointer {
    /** What its filter is called in `.gitattributes`. */
    const val FILTER = "lfs"

    /** A pointer is smaller than this, by LFS's specification. */
    const val MAX_BYTES = 1024

    private val pointer = Regex(
        "version (https://git-lfs\\.github\\.com/spec/v1|https://hawser\\.github\\.com/spec/v1|http://git-media\\.io/v/2)\r?\n" +
            "(ext-[0-9]-[A-Za-z0-9]+ sha256:[0-9a-f]{64}\r?\n)*oid sha256:[0-9a-f]{64}\r?\nsize [0-9]{1,18}",
    )

    /**
     * Whether [contents] are a pointer, or nothing at all: either is what `git-lfs` stores unchanged. White space around
     * a pointer, and lines ending in CR LF, are no matter to it.
     */
    fun isStoredAsItIs(contents: ByteArray): Boolean =
        contents.isEmpty() || contents.size < MAX_BYTES && pointer.matches(contents.decodeToString().trim())
}
