package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.refused

/** One packet of git's protocol: a line of data, or one of the markers between sections. */
internal sealed interface Packet {
    /** The end of a message. */
    data object Flush : Packet

    /** Between the parts of a message. */
    data object Delimiter : Packet

    /** The end of a response, in protocol version 2. */
    data object End : Packet

    class Data(val bytes: ByteArray) : Packet {
        /** The line as text, without the newline it ends with. */
        val text: String get() = bytes.decodeToString().removeSuffix("\n")
    }
}

/** Reads packets: four hexadecimal digits of length, which counts themselves, and then that much data. */
internal class PacketReader(private val input: Input, private val what: String) {

    /** The next packet, or null at the end of the input. */
    suspend fun next(): Packet? {
        if (input.atEnd()) return null
        input.need(4) { what }
        var length = 0
        for (i in 0 until 4) {
            val digit = (input.buffer[input.start + i].toInt() and 0xff).toChar().digitToIntOrNull(16) ?: damaged("$what is not in git's protocol")
            length = length shl 4 or digit
        }
        input.take(4)
        return when (length) {
            0 -> Packet.Flush
            1 -> Packet.Delimiter
            2 -> Packet.End
            3 -> damaged("$what is not in git's protocol")
            else -> {
                if (length > MOST) damaged("$what has a line longer than git's protocol allows")
                Packet.Data(input.bytes(length - 4) { what })
            }
        }
    }

    /** The next packet, which must be a line: an `ERR` line from the server is its refusal, and ends this. */
    suspend fun line(): Packet {
        val packet = next() ?: damaged("$what ends too soon")
        if (packet is Packet.Data && packet.bytes.size >= 4 && packet.text.startsWith("ERR ")) refused("The server refused: ${packet.text.removePrefix("ERR ").take(MOST_SHOWN)}")
        return packet
    }

    companion object {
        /** The longest packet git sends, its length included. */
        const val MOST = 65520
        const val MOST_SHOWN = 500
    }
}

/** Builds a message of packets. */
internal class PacketWriter {
    private val out = ArrayList<ByteArray>()

    fun line(text: String) = data((text + "\n").encodeToByteArray())

    fun data(bytes: ByteArray) {
        require(bytes.size + 4 <= PacketReader.MOST)
        out += ((bytes.size + 4).toString(16).padStart(4, '0')).encodeToByteArray() + bytes
    }

    fun delimiter() {
        out += "0001".encodeToByteArray()
    }

    fun flush() {
        out += "0000".encodeToByteArray()
    }

    fun bytes(): ByteArray {
        val all = ByteArray(out.sumOf { it.size })
        var at = 0
        for (piece in out) {
            piece.copyInto(all, at)
            at += piece.size
        }
        return all
    }
}

/**
 * The data of band 1 of a side-band stream, which is how a pack arrives: band 2 is the server's progress, which is not
 * shown, and band 3 its error, which ends the stream.
 */
internal class SideBand(private val packets: PacketReader) : Source {
    private var current: ByteArray = ByteArray(0)
    private var at = 0
    private var ended = false

    override suspend fun read(into: ByteArray, from: Int, to: Int): Int {
        while (at == current.size) {
            if (ended) return -1
            when (val packet = packets.next() ?: damaged("The server's answer ends inside the pack")) {
                Packet.Flush, Packet.End -> {
                    ended = true
                    return -1
                }
                Packet.Delimiter -> damaged("The server's answer has a section inside the pack")
                is Packet.Data -> {
                    if (packet.bytes.isEmpty()) continue
                    when (packet.bytes[0].toInt()) {
                        1 -> {
                            current = packet.bytes
                            at = 1
                        }
                        2 -> {}
                        3 -> refused("The server refused: ${packet.bytes.decodeToString(1).trim().take(PacketReader.MOST_SHOWN)}")
                        else -> damaged("The server's answer has a band of the pack that does not exist")
                    }
                }
            }
        }
        val count = minOf(to - from, current.size - at)
        current.copyInto(into, from, at, at + count)
        at += count
        return count
    }
}
