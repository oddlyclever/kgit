package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ObjectId

/**
 * A pack's reverse index, git's `.rev` file, version 1: for each object in the order the pack holds them, where its id
 * is in the pack's index. git writes one beside every pack unless `pack.writeReverseIndex` is false, and reads it to go
 * from a place in the pack to the object there, as a bitmap's positions need.
 *
 * The file is `RIDX`, the version, the hash function (1, SHA-1), a 4-byte index position for each object, the pack's
 * checksum, and a SHA-1 of everything before it. [PackBitmap.readReverse] reads it.
 *
 * @param placed each object in the pack, with where it starts.
 * @param checksum the pack's checksum, its last 20 bytes.
 */
internal fun reverseIndex(placed: List<Pair<ObjectId, Long>>, checksum: ObjectId): ByteArray =
    reverseIndex(placed.sortedBy { it.first }.map { it.second }.toLongArray(), checksum)

/**
 * The reverse index of a pack whose objects start at [positions], given in the order of the pack's index, by id: what
 * [PackIndex.allPositions] gives.
 */
internal fun reverseIndex(positions: LongArray, checksum: ObjectId): ByteArray {
    val count = positions.size
    val out = ByteArray(12 + count * 4 + 2 * ObjectId.SIZE)
    bigEndian(REVERSE_SIGNATURE).copyInto(out, 0)
    bigEndian(1).copyInto(out, 4)
    bigEndian(1).copyInto(out, 8)
    (0 until count).sortedBy { positions[it] }.forEachIndexed { i, at -> bigEndian(at).copyInto(out, 12 + i * 4) }
    val tail = 12 + count * 4
    checksum.toByteArray().copyInto(out, tail)
    val sha1 = Sha1().apply { update(out, 0, tail + ObjectId.SIZE) }
    sha1.digest().copyInto(out, tail + ObjectId.SIZE)
    return out
}

private const val REVERSE_SIGNATURE = 0x52494458 // RIDX
