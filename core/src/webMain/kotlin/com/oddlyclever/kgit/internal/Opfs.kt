@file:OptIn(ExperimentalWasmJsInterop::class)

package com.oddlyclever.kgit.internal

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise

// The origin-private file system, as small js() helpers Kotlin/JS and Kotlin/Wasm share. kotlinx-browser does not have it.

internal fun hasPrivateStorage(): Boolean =
    js("typeof navigator !== 'undefined' && !!(navigator.storage && navigator.storage.getDirectory)")

internal fun privateRoot(): Promise<JsAny> = js("navigator.storage.getDirectory()")

// Nothing there, or something of the other kind, is null; a name the browser will not have, such as "..", is a TypeError
// and means there is no such file either. Anything else is a failure to read.
internal fun fileOrNull(directory: JsAny, name: String): Promise<JsAny?> = js(
    "directory.getFileHandle(name).catch(function (e) { if (e.name === 'NotFoundError' || e.name === 'TypeMismatchError' || e.name === 'TypeError') { return null; } throw e; })"
)

internal fun directoryOrNull(directory: JsAny, name: String): Promise<JsAny?> = js(
    "directory.getDirectoryHandle(name).catch(function (e) { if (e.name === 'NotFoundError' || e.name === 'TypeMismatchError' || e.name === 'TypeError') { return null; } throw e; })"
)

/** The names in [directory], joined with `/`, which no name can hold. */
internal fun namesIn(directory: JsAny): Promise<JsAny> = js(
    "(function () { var names = []; var all = directory.keys(); function next(r) { if (r.done) { return names.join('/'); } names.push(r.value); return all.next().then(next); } return all.next().then(next); })()"
)

internal fun asText(value: JsAny): String = js("String(value)")

internal fun fileOf(handle: JsAny): Promise<JsAny> = js("handle.getFile()")

internal fun sizeOf(file: JsAny): Double = js("file.size")

internal fun bytesOf(file: JsAny, from: Double, to: Double): Promise<JsAny> =
    js("file.slice(from, to).arrayBuffer().then(function (b) { return new DataView(b); })")

internal fun lengthOf(view: JsAny): Int = js("view.byteLength")

/** The first [length] bytes of a `DataView`. */
internal expect fun toByteArray(view: JsAny, length: Int): ByteArray

internal fun directoryMade(directory: JsAny, name: String): Promise<JsAny> = js("directory.getDirectoryHandle(name, { create: true })")

/** A new file, or null when something is there already. Not atomic: the browser has no such call. */
internal fun fileMade(directory: JsAny, name: String): Promise<JsAny?> = js(
    "directory.getFileHandle(name).then(function () { return null; }, function (e) { if (e.name !== 'NotFoundError') { if (e.name === 'TypeMismatchError') { return null; } throw e; } return directory.getFileHandle(name, { create: true }); })"
)

internal fun writableOf(handle: JsAny): Promise<JsAny> = js("handle.createWritable({ keepExistingData: false })")

/** Writes [view], a `DataView`, where the file now ends. */
internal fun writeTo(writable: JsAny, view: JsAny): Promise<JsAny?> = js("writable.write(view)")

internal fun closeWritable(writable: JsAny): Promise<JsAny?> = js("writable.close()")

internal fun removed(directory: JsAny, name: String): Promise<JsAny?> = js(
    "directory.removeEntry(name).catch(function (e) { if (e.name === 'NotFoundError') { return null; } throw e; })"
)

/** Moves [handle] into [directory] as [name], replacing a file there; by copying where the browser cannot move. */
internal fun moved(handle: JsAny, from: JsAny, fromName: String, directory: JsAny, name: String): Promise<JsAny?> = js(
    """(function () {
        if (typeof handle.move === 'function') {
            return handle.move(directory, name);
        }
        return handle.getFile().then(function (file) {
            return directory.getFileHandle(name, { create: true }).then(function (target) {
                return target.createWritable({ keepExistingData: false }).then(function (w) {
                    return w.write(file).then(function () { return w.close(); });
                });
            });
        }).then(function () { return from.removeEntry(fromName); });
    })()"""
)

/** A new `DataView` of [length] bytes, all zero. */
internal fun newView(length: Int): JsAny = js("new DataView(new ArrayBuffer(length))")

internal fun setInt32(view: JsAny, at: Int, value: Int): Unit = js("view.setInt32(at, value)")

internal fun setInt8(view: JsAny, at: Int, value: Int): Unit = js("view.setInt8(at, value)")

/** The bytes of [bytes] from [from] until [to], as a `DataView` the browser can write. */
internal expect fun toView(bytes: ByteArray, from: Int, to: Int): JsAny
