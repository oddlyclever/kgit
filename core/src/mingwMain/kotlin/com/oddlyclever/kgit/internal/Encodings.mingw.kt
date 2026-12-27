@file:OptIn(ExperimentalForeignApi::class)

package com.oddlyclever.kgit.internal

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import platform.windows.IsValidCodePage
import platform.windows.MB_ERR_INVALID_CHARS
import platform.windows.MultiByteToWideChar

/**
 * The Windows code page for an encoding's name, by the numbers Windows documents for each; names are compared without
 * case, `-` or `_`. Windows has no call that looks a name up, so the common ones are listed.
 */
private val CODE_PAGES: Map<String, UInt> = buildMap {
    for (n in 1250..1258) {
        put("windows$n", n.toUInt())
        put("cp$n", n.toUInt())
    }
    val iso = mapOf(1 to 28591, 2 to 28592, 3 to 28593, 4 to 28594, 5 to 28595, 6 to 28596, 7 to 28597, 8 to 28598, 9 to 28599, 13 to 28603, 15 to 28605)
    for ((part, page) in iso) put("iso8859$part", page.toUInt())
    for ((name, page) in listOf(
        "shiftjis" to 932, "sjis" to 932, "cp932" to 932, "windows31j" to 932, "eucjp" to 51932, "iso2022jp" to 50220,
        "gb2312" to 936, "gbk" to 936, "cp936" to 936, "gb18030" to 54936, "big5" to 950, "cp950" to 950,
        "euckr" to 51949, "cp949" to 949, "koi8r" to 20866, "koi8u" to 21866, "utf16le" to 1200, "utf16be" to 1201,
        "cp437" to 437, "cp850" to 850, "cp866" to 866, "ibm866" to 866, "macintosh" to 10000, "macroman" to 10000,
        "tis620" to 874, "windows874" to 874,
    )) put(name, page.toUInt())
}

internal actual fun platformDecoder(encoding: String): ((ByteArray) -> String?)? {
    val page = CODE_PAGES[encoding.lowercase().filter { it != '-' && it != '_' }] ?: return null
    if (IsValidCodePage(page) == 0) return null
    return { bytes -> convert(page, bytes) }
}

private fun convert(page: UInt, bytes: ByteArray): String? {
    if (bytes.isEmpty()) return ""
    return bytes.usePinned { input ->
        val count = MultiByteToWideChar(page, MB_ERR_INVALID_CHARS.toUInt(), input.addressOf(0), bytes.size, null, 0)
        if (count <= 0) return null
        memScoped {
            val wide = allocArray<UShortVar>(count)
            if (MultiByteToWideChar(page, MB_ERR_INVALID_CHARS.toUInt(), input.addressOf(0), bytes.size, wide, count) != count) return null
            CharArray(count) { wide[it].toInt().toChar() }.concatToString()
        }
    }
}
