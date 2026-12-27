package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.internal.Sha1

/** Objects and packs put together by hand, since git will not write one that is wrong. */
internal object Handmade {
    /** [bytes] as a zlib stream that compresses nothing. */
    fun zlib(bytes: ByteArray): ByteArray {
        var out = byteArrayOf(0x78, 0x01)
        var at = 0
        do {
            val count = minOf(bytes.size - at, 0xffff)
            val last = at + count == bytes.size
            out += byteArrayOf(if (last) 1 else 0, count.toByte(), (count shr 8).toByte(), count.inv().toByte(), (count.inv() shr 8).toByte())
            out += bytes.copyOfRange(at, at + count)
            at += count
        } while (!last)
        var a = 1
        var b = 0
        for (byte in bytes) {
            a = (a + (byte.toInt() and 0xff)) % 65521
            b = (b + a) % 65521
        }
        return out + int32((b shl 16) or a)
    }

    fun id(kind: String, contents: ByteArray): ObjectId =
        Sha1().also { it.update("$kind ${contents.size}\u0000".encodeToByteArray()); it.update(contents) }.digest().let { ObjectId.fromBytes(it) }

    /** Stores an object with its own file, and returns its id. */
    fun MemoryStorage.putObject(kind: String, contents: ByteArray): ObjectId {
        val id = id(kind, contents)
        putFile(id, zlib("$kind ${contents.size}\u0000".encodeToByteArray() + contents))
        return id
    }

    /** Puts [file] where the object [id] is stored. */
    fun MemoryStorage.putFile(id: ObjectId, file: ByteArray) = put("/.git/objects/${"$id".take(2)}/${"$id".drop(2)}", file)

    fun tree(vararg entries: Pair<String, ObjectId>): ByteArray =
        entries.fold(ByteArray(0)) { out, (name, id) -> out + "100644 $name\u0000".encodeToByteArray() + id.toByteArray() }

    /** An entry of a pack: its type, the size it says it has, what names its base, and the stream. */
    class Entry(val type: Int, val size: Long, val base: ByteArray, val stream: ByteArray, val id: ObjectId)

    fun whole(contents: ByteArray) = Entry(3, contents.size.toLong(), ByteArray(0), zlib(contents), id("blob", contents))

    /** Stores a pack of [entries], with the index git would give it but for [offset], which may say otherwise. */
    fun MemoryStorage.putPack(entries: List<Entry>, count: Int = entries.size, offset: (Int, Long) -> Long = { _, at -> at }) {
        var pack = "PACK".encodeToByteArray() + int32(2) + int32(count)
        val offsets = entries.mapIndexed { i, entry ->
            offset(i, pack.size.toLong()).also {
                var rest = entry.size ushr 4
                var byte = (entry.type shl 4) or (entry.size and 0xf).toInt()
                while (rest != 0L) {
                    pack += (byte or 0x80).toByte()
                    byte = (rest and 0x7f).toInt()
                    rest = rest ushr 7
                }
                pack += byte.toByte()
                pack += entry.base + entry.stream
            }
        }
        pack += ByteArray(20)
        val sorted = entries.indices.sortedBy { entries[it].id }
        var index = int32(0xff744f63.toInt()) + int32(2)
        for (first in 0..255) index += int32(entries.count { it.id.toByteArray()[0].toInt() and 0xff <= first })
        for (i in sorted) index += entries[i].id.toByteArray()
        for (i in sorted) index += int32(0)
        for (i in sorted) index += int32(offsets[i].toInt())
        index += ByteArray(40)
        put("/.git/objects/pack/pack-1.pack", pack)
        put("/.git/objects/pack/pack-1.idx", index)
    }

    fun int32(value: Int): ByteArray = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
}
