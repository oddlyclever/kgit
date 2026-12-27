@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.internal

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

// Kotlin/JS keeps a ByteArray as an Int8Array, so the buffer is one already.
internal actual fun toByteArray(view: JsAny, length: Int): ByteArray = js("new Int8Array(view.buffer, view.byteOffset, length)")

// A ByteArray is an Int8Array already, so a view of it needs no copy.
internal actual fun toView(bytes: ByteArray, from: Int, to: Int): JsAny = js("new DataView(bytes.buffer, bytes.byteOffset + from, to - from)")
