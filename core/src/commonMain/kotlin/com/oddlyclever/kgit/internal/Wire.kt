package com.oddlyclever.kgit.internal

/**
 * How one conversation with a server travels: as requests and their answers over HTTP, or over a stream both ways, as
 * SSH gives. What is said is the [Connection]'s.
 */
internal interface Wire {
    /** Gives [read] what the server says first, before it is asked for anything. */
    suspend fun <T> open(read: suspend (Input) -> T): T

    /** Sends [message], with what [more] writes after it, and gives the server's answer to [read]. */
    suspend fun <T> ask(message: ByteArray, more: (suspend (ByteSink) -> Unit)? = null, read: suspend (Input) -> T): T

    /** The server speaks version 0 only, so what follows is said in it. */
    fun older()

    /** Ends the conversation, telling the server there is nothing more if it is still [awaited]. */
    suspend fun close(awaited: Boolean)
}
