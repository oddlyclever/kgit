package com.oddlyclever.kgit.ssh

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val blocking: CoroutineDispatcher get() = Dispatchers.IO
