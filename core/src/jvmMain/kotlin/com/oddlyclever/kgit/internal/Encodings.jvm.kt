package com.oddlyclever.kgit.internal

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal actual fun platformDecoder(encoding: String): ((ByteArray) -> String?)? {
    val charset = try {
        if (Charset.isSupported(encoding)) Charset.forName(encoding) else return null
    } catch (e: IllegalArgumentException) {
        return null
    }
    return { bytes ->
        try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }
}
