@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.internal

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

private fun int32(view: JsAny, at: Int): Int = js("view.getInt32(at)")
private fun int8(view: JsAny, at: Int): Int = js("view.getInt8(at)")

// Kotlin/Wasm's arrays live where JavaScript cannot see them, so bytes cross in calls: four to each, not one.
internal actual fun toByteArray(view: JsAny, length: Int): ByteArray {
    val bytes = ByteArray(length)
    var at = 0
    while (at + 4 <= length) {
        val four = int32(view, at)
        bytes[at++] = (four shr 24).toByte()
        bytes[at++] = (four shr 16).toByte()
        bytes[at++] = (four shr 8).toByte()
        bytes[at++] = four.toByte()
    }
    while (at < length) {
        bytes[at] = int8(view, at).toByte()
        at++
    }
    return bytes
}

internal actual fun toView(bytes: ByteArray, from: Int, to: Int): JsAny {
    val length = to - from
    val view = newView(length)
    var at = 0
    while (at + 4 <= length) {
        val i = from + at
        setInt32(view, at, (bytes[i].toInt() and 0xff shl 24) or (bytes[i + 1].toInt() and 0xff shl 16) or (bytes[i + 2].toInt() and 0xff shl 8) or (bytes[i + 3].toInt() and 0xff))
        at += 4
    }
    while (at < length) {
        setInt8(view, at, bytes[from + at].toInt())
        at++
    }
    return view
}
