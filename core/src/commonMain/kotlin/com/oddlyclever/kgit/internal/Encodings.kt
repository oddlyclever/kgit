package com.oddlyclever.kgit.internal

/**
 * A decoder for text in [encoding], as a commit's or a tag's `encoding` header names it, from the platform's own: the
 * JVM's charsets, the browser's `TextDecoder`, iconv on Apple's systems and Linux, and Windows' code pages. Null where
 * the platform has none for it, or a decoder that returns null for bytes it cannot convert.
 */
internal expect fun platformDecoder(encoding: String): ((ByteArray) -> String?)?
