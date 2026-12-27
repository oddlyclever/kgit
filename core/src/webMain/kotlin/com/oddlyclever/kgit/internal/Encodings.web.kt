@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.internal

import kotlin.js.ExperimentalWasmJsInterop

private fun newDecoder(label: String): JsAny? =
    js("(function () { try { return new TextDecoder(label, { fatal: true }); } catch (e) { return null; } })()")

private fun decodeWith(decoder: JsAny, view: JsAny): String? =
    js("(function () { try { return decoder.decode(view); } catch (e) { return null; } })()")

internal actual fun platformDecoder(encoding: String): ((ByteArray) -> String?)? {
    val decoder = newDecoder(encoding) ?: return null
    return { bytes -> decodeWith(decoder, toView(bytes, 0, bytes.size)) }
}
