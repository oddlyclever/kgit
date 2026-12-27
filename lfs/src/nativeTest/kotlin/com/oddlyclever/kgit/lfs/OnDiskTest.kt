package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.diskStorage
import kotlin.random.Random
import kotlin.test.Test
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.test.runTest
import platform.posix.getenv

/** The same on the device's own files. */
class OnDiskTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun day_to_day() = runTest {
        val temporary = (getenv("TMPDIR") ?: getenv("TEMP"))?.toKString()?.replace('\\', '/')?.trimEnd('/') ?: "/tmp"
        val top = "$temporary/kgit-lfs-${Random.nextInt(Int.MAX_VALUE)}"
        val storage = diskStorage()
        try {
            storage.makeDirectory(top)
            everyday(storage, top)
        } finally {
            storage.removeAll(top)
        }
    }

    private suspend fun WritableGitStorage.removeAll(path: String) {
        if (kind(path) == StorageKind.Directory) for (name in list(path)) removeAll("$path/$name")
        remove(path)
    }
}
