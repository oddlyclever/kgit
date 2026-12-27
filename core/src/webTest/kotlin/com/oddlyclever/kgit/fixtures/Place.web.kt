@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.BrowserStorage
import com.oddlyclever.kgit.GitStorage
import kotlin.io.encoding.Base64
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.random.Random
import kotlinx.coroutines.await

private fun directoryAt(path: String): Promise<JsAny> = js(
    "path.split('/').reduce(function (p, name) { return p.then(function (d) { return d.getDirectoryHandle(name, { create: true }); }); }, navigator.storage.getDirectory())"
)

private fun writeFile(directory: JsAny, name: String, base64: String): Promise<JsAny?> = js(
    "directory.getFileHandle(name, { create: true }).then(function (h) { return h.createWritable(); }).then(function (w) { var t = atob(base64), b = new Uint8Array(t.length); for (var i = 0; i < t.length; i++) { b[i] = t.charCodeAt(i); } return w.write(b).then(function () { return w.close(); }); })"
)

private fun removeDirectory(name: String): Promise<JsAny?> =
    js("navigator.storage.getDirectory().then(function (d) { return d.removeEntry(name, { recursive: true }); })")

internal actual suspend fun withPlace(use: suspend (Place) -> Unit) {
    val name = "kgit-${Random.nextInt(Int.MAX_VALUE)}"
    directoryAt(name).await<JsAny>()
    try {
        use(object : Place {
            override val storage: GitStorage = BrowserStorage()
            override val root: String = "/$name"
            override suspend fun makeDirectory(path: String) { directoryAt("$name/$path").await<JsAny>() }
            override suspend fun write(path: String, bytes: ByteArray) {
                val directory: JsAny = directoryAt("$name/$path".substringBeforeLast('/')).await()
                writeFile(directory, path.substringAfterLast('/'), Base64.encode(bytes)).await<JsAny?>()
            }
        })
    } finally {
        removeDirectory(name).await<JsAny?>()
    }
}
