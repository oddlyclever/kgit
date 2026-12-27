package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.LinuxCalls
import com.oddlyclever.kgit.internal.PosixDisk

private val disk = PosixDisk(LinuxCalls)

actual fun diskStorage(): WritableGitStorage = disk
