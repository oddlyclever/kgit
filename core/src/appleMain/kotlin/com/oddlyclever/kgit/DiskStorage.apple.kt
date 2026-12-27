package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.AppleCalls
import com.oddlyclever.kgit.internal.PosixDisk

private val disk = PosixDisk(AppleCalls)

actual fun diskStorage(): WritableGitStorage = disk
