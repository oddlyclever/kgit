package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Connection
import com.oddlyclever.kgit.internal.HttpRules
import com.oddlyclever.kgit.internal.SshAddress
import com.oddlyclever.kgit.internal.SshWire
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.takeFrom
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Makes a [GitFilter]'s requests to servers of its own, as [FilteredRepository.requests] gives it, by the rules kgit's
 * own go by. Only HTTPS is spoken, but to this machine; the application's credentials are asked for by the host that wants
 * them, at most once each, and go to no other; and a redirect is followed only where it leads by the same rules.
 *
 * Its functions may be called at the same time.
 */
class FilterRequests internal constructor(private val network: GitNetwork) {
    private val client = network.client.config {
        followRedirects = false
        expectSuccess = false
    }
    private val lock = Mutex()
    private val asked = HashMap<String, GitCredentials?>()

    /** The hosts that asked for credentials, each with whether it did for an address that may hold its own. */
    private val asking = HashSet<Pair<String, Boolean>>()

    internal fun close() = client.close()

    /**
     * Sends a request and gives the answer to [read], whatever its status but these: a redirect is followed, for a method
     * other than `GET` only where the server says to send the same again, and `401` has the application's credentials for
     * that host sent. The answer is there only while [read] runs.
     *
     * @param method `GET`, `POST` or `PUT`.
     * @param headers what to send besides, such as an `Authorization` the server gave for this address, in place of the
     *   application's credentials. None of these go along to another host or port.
     * @param body gives what to send, afresh each time, since it may have to be sent again.
     * @param signed whether [url] may itself hold what lets it be used, as an address of a storage service does.
     *   Credentials go to such an address only once its host has asked for them there.
     * @throws GitException [GitFailure.Unsupported] for an address that is neither HTTPS nor this machine,
     *   [GitFailure.Credentials] when the server wants credentials and there are none or it refuses them,
     *   [GitFailure.Network] when it cannot be reached, [GitFailure.Refused] when it redirects badly; and what [read] or
     *   the body's writing throws.
     */
    suspend fun <T> send(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        accept: String? = null,
        body: (() -> FilterBody)? = null,
        signed: Boolean = false,
        read: suspend (FilterResponse) -> T,
    ): T {
        var address = url
        var given = headers
        var redirects = 0
        while (true) {
            Connection.checkWebAddress(address)
            val target = Url(address)
            val host = target.host.lowercase()
            val own = given.keys.any { it.equals(HttpHeaders.Authorization, ignoreCase = true) }
            val credentials = if (own) null else lock.withLock { if (host to signed in asking) asked[host] else null }
            // What the caller's own part throws is passed on as it is, whatever the client makes of it.
            var thrown: Throwable? = null
            var redirected: String? = null
            var answer: Answer<T>? = null
            try {
                client.prepareRequest {
                    this.method = HttpMethod.parse(method)
                    this.url.takeFrom(network.proxy?.addressFor(address) ?: address)
                    header(HttpHeaders.UserAgent, "git/${Connection.AGENT}")
                    if (accept != null) header(HttpHeaders.Accept, accept)
                    for ((name, value) in given) if (name.lowercase() !in fromTheBody) header(name, value)
                    if (credentials != null) header(HttpHeaders.Authorization, HttpRules.basic(credentials))
                    body?.invoke()?.let { setBody(it.content(given) { e -> thrown = e }) }
                }.execute { response ->
                    val status = response.status.value
                    val location = response.headers[HttpHeaders.Location]
                    when {
                        status in redirecting && location != null -> redirected = HttpRules.redirect(address, location)
                        status == 401 -> {}
                        else -> answer = try {
                            Answer(read(FilterResponse(status, response, host, network.proxy != null)))
                        } catch (e: Throwable) {
                            thrown = e
                            throw e
                        }
                    }
                    if (redirected != null && method != "GET" && status != 307 && status != 308) refused("$host redirected a request it should have answered")
                }
            } catch (e: Throwable) {
                // A connection that ends part way can look like cancelling, which it is only if this was cancelled.
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                throw thrown ?: e as? GitException ?: GitException(GitFailure.Network, HttpRules.failure(host, e, network.proxy != null), e)
            }
            answer?.let { return it.value }
            val next = redirected
            if (next != null) {
                if (++redirects > MOST_REDIRECTS) refused("$host redirects more than $MOST_REDIRECTS times")
                val to = Url(next)
                if (to.protocol != target.protocol || to.host.lowercase() != host || to.port != target.port) given = emptyMap()
                address = next
                continue
            }
            if (own || credentials != null) HttpRules.credentialsRefused(host, true)
            lock.withLock {
                // Asked once for this host; if none are given, the server's answer stands.
                if (host !in asked) asked[host] = network.credentials?.credentialsFor(host)
                if (asked[host] == null) HttpRules.credentialsRefused(host, false)
                asking += host to signed
            }
        }
    }

    private class Answer<T>(val value: T)

    /**
     * Runs a command on the SSH server [address] names, through the application's [GitSsh].
     *
     * @param command the command, one line for the server's shell; [GitSshAddress.quoted] quotes its arguments.
     * @throws GitException [GitFailure.Unsupported] when there is no [GitSsh], [GitFailure.Network] when the connection
     *   failed, [GitFailure.Refused] for an answer past a mebibyte, and what the [GitSsh] throws.
     */
    suspend fun run(address: GitSshAddress, command: String): SshAnswer {
        require(command.none(Char::isISOControl) && !command.startsWith("-")) { "Not a command for a server's shell: $command" }
        val (end, output) = SshWire.run(network, address.parsed, command, MOST_OUTPUT)
        return SshAnswer(end.status ?: 0, output.decodeToString(), end.error)
    }

    private companion object {
        const val MOST_REDIRECTS = 5
        const val MOST_OUTPUT = 1024 * 1024
        val redirecting = setOf(301, 302, 303, 307, 308)

        /** Headers the client writes from the body and the address, and takes from nowhere else. */
        val fromTheBody = setOf("content-length", "content-type", "transfer-encoding", "host")
    }
}

/** What a request sends; see [FilterRequests.send]. */
class FilterBody(
    /** Its content type, unless the headers given have one. */
    val type: String,
    /** How many bytes [write] will write. */
    val size: Long,
    /** Writes it, a part at a time, into what it is given. */
    val write: suspend (suspend (ByteArray) -> Unit) -> Unit,
) {
    /** A body of [bytes]. */
    constructor(type: String, bytes: ByteArray) : this(type, bytes.size.toLong(), { it(bytes) })

    internal fun content(headers: Map<String, String>, failed: (Throwable) -> Unit): OutgoingContent = object : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.parse(headers.entries.firstOrNull { it.key.equals(HttpHeaders.ContentType, ignoreCase = true) }?.value ?: type)
        override val contentLength = size

        override suspend fun writeTo(channel: ByteWriteChannel) {
            var broken: Throwable? = null
            try {
                write { bytes ->
                    try {
                        channel.writeFully(bytes, 0, bytes.size)
                    } catch (e: Throwable) {
                        broken = e
                        throw e
                    }
                }
            } catch (e: Throwable) {
                // The connection's failure is the client's to report; anything else is the writer's.
                if (e !== broken && e !is CancellationException) failed(e)
                // So that whatever reads it hears of it too, and does not wait for the rest.
                channel.cancel(e)
                throw e
            }
        }
    }
}

/** A server's answer to a request; see [FilterRequests.send]. */
class FilterResponse internal constructor(
    /** The HTTP status. */
    val status: Int,
    private val response: HttpResponse,
    private val host: String,
    private val proxied: Boolean,
) {
    private var channel: io.ktor.utils.io.ByteReadChannel? = null

    /** Whether [status] says the request was done. */
    val isSuccess: Boolean get() = status in 200..299

    /** The header called [name], or null. */
    fun header(name: String): String? = response.headers[name]

    /**
     * The next part of the body, waiting for it, and empty at its end. Empty is only ever the end: a connection lost
     * part-way throws, whether it is lost while this waits or was before it was called.
     *
     * @throws GitException [GitFailure.Network] when the connection is lost before the body's end.
     */
    suspend fun read(): ByteArray = try {
        val from = channel ?: response.bodyAsChannel().also { channel = it }
        val part = ByteArray(PART)
        var count: Int
        do count = from.readAvailable(part, 0, part.size) while (count == 0)
        // A channel that failed says it is at its end, as one read to its end does: what it failed with tells them apart.
        if (count < 0) from.closedCause?.let { throw it }
        if (count < 0) ByteArray(0) else if (count == part.size) part else part.copyOf(count)
    } catch (e: Throwable) {
        if (e is CancellationException) currentCoroutineContext().ensureActive()
        unreachable(HttpRules.failure(host, e, proxied), e)
    }

    /**
     * The whole of the body.
     *
     * @throws GitException [GitFailure.TooLarge] past [most] bytes.
     */
    suspend fun readAll(most: Int): ByteArray {
        val parts = ArrayList<ByteArray>()
        var size = 0
        while (true) {
            val part = read()
            if (part.isEmpty()) break
            size += part.size
            if (size > most) throw GitException(GitFailure.TooLarge, "$host answered with more than $most bytes")
            parts += part
        }
        val whole = ByteArray(size)
        var at = 0
        for (part in parts) {
            part.copyInto(whole, at)
            at += part.size
        }
        return whole
    }

    override fun toString(): String = "FilterResponse($status from $host)"

    private companion object {
        const val PART = 64 * 1024
    }
}

/** How a command on an SSH server ended; see [FilterRequests.run]. */
class SshAnswer internal constructor(
    /** The command's exit status. 127 is a shell's for a command it does not have. */
    val status: Int,
    /** What it wrote to its standard output. */
    val output: String,
    /** The end of what it wrote to its standard error, on one line. */
    val error: String,
) {
    override fun toString(): String = "SshAnswer($status, $error)"
}

/** The address of a repository on an SSH server, `git@example.com:acme/notes.git` or `ssh://git@example.com/acme/notes.git`, in its parts. */
class GitSshAddress private constructor(internal val parsed: SshAddress) {
    /** The server's name or address, an IPv6 one without brackets. */
    val host: String get() = parsed.host

    /** The port, or null when the address has none. */
    val port: Int? get() = parsed.port

    /** The user to sign in as, or null when the address has none. */
    val user: String? get() = parsed.user

    /** The repository's path on the server. */
    val path: String get() = parsed.path

    override fun toString(): String = "GitSshAddress(${user?.let { "$it@" }.orEmpty()}$host${port?.let { ":$it" }.orEmpty()}, $path)"

    companion object {
        /**
         * [address] in its parts, or null when it is not an SSH address.
         *
         * @throws GitException [GitFailure.Unsupported] or [GitFailure.Refused] for one kgit would not connect to.
         */
        fun parse(address: String): GitSshAddress? = if (SshAddress.isOne(address)) GitSshAddress(SshAddress.parse(address)) else null

        /** [text] as one word of a shell's command, quoted as git quotes it. */
        fun quoted(text: String): String = SshAddress.quoted(text)
    }
}
