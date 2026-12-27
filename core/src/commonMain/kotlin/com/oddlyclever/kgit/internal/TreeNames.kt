package com.oddlyclever.kgit.internal

/**
 * Names a tree must not hold, because a path built from one would not stay where it looks to be. git never writes them;
 * a tree that has one was made by hand, to have whoever checks it out write somewhere else.
 */
internal object TreeNames {
    /** What [name] is, if it is such a name, for the error; null for any other. */
    fun objectionTo(name: ByteArray): String? = when {
        name.isEmpty() -> "nothing at all"
        name.any { it.toInt() == '/'.code } -> "with a / in it"
        name.size <= 2 && name.all { it.toInt() == '.'.code } -> "\".\" or \"..\""
        isGitDirectory(name.decodeToString()) -> "like git's own directory, .git"
        else -> null
    }

    /** What is wrong with [path], a path of parts with `/` between them, if any part is such a name; null for any other. */
    fun objectionToPath(path: ByteArray): String? {
        if (path.first().toInt() == '/'.code || path.last().toInt() == '/'.code) return "\"${path.decodeToString()}\", which starts or ends with /"
        var start = 0
        for (i in 0..path.size) {
            if (i == path.size || path[i].toInt() == '/'.code) {
                objectionTo(path.copyOfRange(start, i))?.let { return "\"${path.decodeToString()}\", with a part $it" }
                start = i + 1
            }
        }
        return null
    }

    /** Whether [name] is `.git` to the file system of any of macOS, Windows and Linux. */
    private fun isGitDirectory(name: String): Boolean {
        // macOS leaves these characters out when it compares names; Windows drops dots and spaces at the end, and what
        // follows a colon is a stream of the file before it. Both ignore case, and GIT~1 is .git's short name.
        val seen = name.filterNot { it in '‌'..'‏' || it in '‪'..'‮' || it in '⁪'..'⁯' || it == '﻿' }
        val plain = seen.substringBefore(':').trimEnd('.', ' ').lowercase()
        return plain == ".git" || plain == "git~1"
    }
}
