package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.tooLarge

/** The whole of the file at [path], or null when there is none. */
internal suspend fun GitStorage.readWhole(path: String, limits: GitLimits): ByteArray? {
    val file = open(path) ?: return null
    try {
        if (file.size > limits.maxObjectBytes) tooLarge("$path is ${file.size} bytes, and the limit is ${limits.maxObjectBytes}")
        return file.read(0, file.size.toInt())
    } finally {
        file.close()
    }
}

/** At most the first [count] bytes of the file at [path], as text, or null when there is none. */
internal suspend fun GitStorage.readStart(path: String, count: Int): String? {
    val file = open(path) ?: return null
    try {
        return file.read(0, count).decodeToString()
    } finally {
        file.close()
    }
}
