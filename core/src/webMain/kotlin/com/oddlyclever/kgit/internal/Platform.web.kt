@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.internal

import kotlin.js.ExperimentalWasmJsInterop

private fun hasDocumentOrWorker(): Boolean =
    js("typeof window !== 'undefined' || (typeof self !== 'undefined' && typeof importScripts === 'function')")

// Node has neither, and limits nothing.
internal actual val inBrowser: Boolean = hasDocumentOrWorker()
