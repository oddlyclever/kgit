package com.oddlyclever.kgit.internal

internal actual fun platformDecoder(encoding: String): ((ByteArray) -> String?)? = iconvDecoder(encoding, LinuxCalls)
