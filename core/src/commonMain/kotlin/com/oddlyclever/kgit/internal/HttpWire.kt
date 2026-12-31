package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.damaged
import com.oddlyclever.kgit.refused
import com.oddlyclever.kgit.unreachable
import com.oddlyclever.kgit.unsupported
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.http.protocolWithAuthority
import io.ktor.http.takeFrom
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64

/**
 * git's smart HTTP protocol: each message is a request of its own, and its answer the response. The client is a copy of
 * the application's that follows no redirects, closed after; the application's own is left as it was.
 */
internal class HttpWire(private val network: GitNetwork, address: String, private val service: Service) : Wire {
    private val client = network.client.config {
        followRedirects = false
        expectSuccess = false
    }

    /** Where the repository is: the address given, or the one a redirect led to. */
    private var url = address.trimEnd('/')
    private val asked = HashMap<String, GitCredentials?>()
    private var older = false

    override fun older() {
        older = true
    }

    /** Nothing is said: each request ended with its answer. */
    override suspend fun close(awaited: Boolean) = client.close()

    /** Asks the server what it can do, following redirects to where the repository is. */
    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> open(read: suspend (Input) -> T): T {
        var base = url
        var redirects = 0
        while (true) {
            val outcome = exchange(HttpMethod.Get, "$base/info/refs?service=${service.text}", null) { response ->
                val type = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
                if (type != "application/x-${service.text}-advertisement") unsupported("$base does not speak git's smart HTTP protocol")
                read(Input(response.bodyAsChannel().asSource()))
            }
            if (outcome is Redirected) {
                if (++redirects > MOST_REDIRECTS) refused("$base redirects more than $MOST_REDIRECTS times")
                // A repository that has moved: git takes the new address for what follows.
                val moved = Url(outcome.location)
                if (!moved.encodedPath.endsWith("/info/refs")) refused("${Connection.shown(base)} redirects to an address that is not a repository")
                base = (moved.protocolWithAuthority + moved.encodedPath.removeSuffix("/info/refs")).trimEnd('/')
                continue
            }
            url = base
            return (outcome as Answered<T>).value
        }
    }

    override suspend fun <T> ask(message: ByteArray, more: (suspend (ByteSink) -> Unit)?, read: suspend (Input) -> T): T {
        val type = ContentType.parse("application/x-${service.text}-request")
        val body = if (more == null) ByteArrayContent(message, type) else object : OutgoingContent.WriteChannelContent() {
            override val contentType = type

            override suspend fun writeTo(channel: ByteWriteChannel) {
                channel.writeFully(message, 0, message.size)
                more(ByteSink { bytes, from, to -> channel.writeFully(bytes, from, to) })
                channel.flushAndClose()
            }
        }
        val outcome = exchange(HttpMethod.Post, "$url/${service.text}", body) { response ->
            val type = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            if (type != "application/x-${service.text}-result") damaged("The server answered with something that is not git's protocol")
            read(Input(response.bodyAsChannel().asSource()))
        }
        // git follows a redirect only on the first request, and so does this.
        if (outcome is Redirected) refused("$url redirected a request it should have answered")
        @Suppress("UNCHECKED_CAST")
        return (outcome as Answered<T>).value
    }

    private sealed interface Outcome<out T>
    private class Answered<T>(val value: T) : Outcome<T>
    private class Redirected(val location: String) : Outcome<Nothing>

    /**
     * Makes one request, asking for credentials when the server asks for them, and gives a successful response to
     * [handle]. Credentials go only to the host they were given for; a redirect is handed back, never followed here.
     */
    private suspend fun <T> exchange(method: HttpMethod, address: String, body: OutgoingContent?, handle: suspend (HttpResponse) -> T): Outcome<T> {
        val host = Url(address).host.lowercase()
        while (true) {
            val credentials = asked[host]
            val result: Outcome<T>? = try {
                client.prepareRequest {
                    this.method = method
                    url.takeFrom(network.proxy?.addressFor(address) ?: address)
                    // Asked for until the server shows it speaks only version 0, as git asks; never in a version 0 request.
                    if (service == Service.UploadPack && !older) header("Git-Protocol", "version=2")
                    header(HttpHeaders.UserAgent, "git/${Connection.AGENT}")
                    if (credentials != null) header(HttpHeaders.Authorization, HttpRules.basic(credentials))
                    if (body != null) {
                        header(HttpHeaders.Accept, "application/x-${service.text}-result")
                        setBody(body)
                    }
                }.execute { response ->
                    val status = response.status.value
                    when {
                        status in 200..299 -> Answered(handle(response))
                        status in 300..399 -> Redirected(HttpRules.redirect(address, response.headers[HttpHeaders.Location] ?: refused("$address redirects nowhere")))
                        status == 401 -> {
                            if (host in asked) HttpRules.credentialsRefused(host, credentials != null)
                            null
                        }
                        status == 403 -> refused("The server refused access to ${Connection.shown(address)}")
                        status == 404 -> refused("There is no repository at ${Connection.shown(address)}")
                        else -> refused("The server answered ${response.status} to ${Connection.shown(address)}")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GitException) {
                throw e
            } catch (e: Throwable) {
                unreachable(HttpRules.failure(host, e, network.proxy != null), e)
            }
            if (result != null) return result
            // Asked once for this host; if none are given, the server's answer stands.
            asked[host] = network.credentials?.credentialsFor(host) ?: HttpRules.credentialsRefused(host, false)
        }
    }

    private companion object {
        const val MOST_REDIRECTS = 5
    }
}

/** The rules every request goes by, whichever part of kgit makes it. */
internal object HttpRules {
    fun credentialsRefused(host: String, given: Boolean): Nothing = throw GitException(
        GitFailure.Credentials,
        if (given) "The server at $host refused the credentials given" else "The server at $host asks for credentials, and none were given",
    )

    /** Where a redirect from [from] leads, refused if it leads from HTTPS to plain HTTP elsewhere. */
    fun redirect(from: String, location: String): String {
        val target = URLBuilder(Url(from)).takeFrom(location).buildString()
        Connection.checkWebAddress(target)
        if (Url(from).protocol == URLProtocol.HTTPS && Url(target).protocol != URLProtocol.HTTPS) refused("${Connection.shown(from)} redirects from HTTPS to plain HTTP")
        return target
    }

    fun failure(host: String, cause: Throwable, proxied: Boolean): String {
        val base = "$host could not be reached" + (cause.message?.takeIf(String::isNotBlank)?.let { ": ${it.take(PacketReader.MOST_SHOWN)}" } ?: "")
        if (!inBrowser) return base
        // The browser says no more than that the request failed, whatever the reason, so the likeliest is named.
        return "$base. A browser refuses a page's request to a site that does not allow the page's own, as most git hosts do not, " +
            if (!proxied) "so give GitNetwork a proxy" else "so check that the proxy allows this page's site"
    }

    fun basic(credentials: GitCredentials): String =
        "Basic " + Base64.encode("${credentials.user}:${credentials.password}".encodeToByteArray())
}

/**
 * A response's body, as it arrives. A channel that failed says it is at its end, just as one read to its end does, unless
 * it fails while it is being waited on: what it failed with is asked for, so that a connection lost part-way is never
 * taken for the end of the answer.
 */
private fun io.ktor.utils.io.ByteReadChannel.asSource(): Source = Source { into, from, to ->
    val count = readAvailable(into, from, to - from)
    if (count < 0) closedCause?.let { throw it }
    count
}
