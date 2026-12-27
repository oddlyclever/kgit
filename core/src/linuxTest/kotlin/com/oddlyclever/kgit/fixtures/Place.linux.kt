package com.oddlyclever.kgit.fixtures

import platform.posix.mkdir
import platform.posix.symlink

internal actual suspend fun withPlace(use: suspend (Place) -> Unit) = withPosixPlace(
    mkdir = { mkdir(it, 448u) == 0 },
    symlink = { target, path -> symlink(target, path) == 0 },
    use = use,
)
