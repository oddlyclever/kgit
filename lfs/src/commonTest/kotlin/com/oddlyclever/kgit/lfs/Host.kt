package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.GitSsh
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Servers that go by a script, on every target: `git.example.com`, which wants a password and serves git's pushes and
 * LFS's batches, and `store.example.com`, which the files themselves go to and from, with addresses that are signed.
 */
internal class Host(private val ssh: GitSsh? = null, private val credentials: GitCredentials? = GitCredentials("me", "secret")) {
    /** Requests come several at once. */
    private val lock = Mutex()

    /** What the LFS server has, by hash. */
    val files = HashMap<String, ByteArray>()

    /** Every request, `POST git.example.com/acme/art.git/info/lfs/objects/batch`, in the order they came. */
    val seen = ArrayList<String>()

    /** The files asked about, one entry a batch. */
    val batches = ArrayList<List<String>>()
    val refs = ArrayList<String?>()
    val asked = ArrayList<String>()

    /** What the store does with a file in place of what it should, by hash. */
    val instead = HashMap<String, suspend MockRequestHandleScope.() -> HttpResponseData>()

    /** What each request for a file asked for: its hash's first eight letters, and the `Range`. */
    val ranges = ArrayList<String>()

    /** What to answer the next requests for a file with, one after another, before doing as told: a status, or null to send only half. */
    val hiccups = HashMap<String, MutableList<Int?>>()

    /** What `expires_in` the addresses are given with. */
    var lasts = 600

    /** Answers in place of the batch. */
    var batch: (suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData)? = null

    /** What the git server's main is, once pushed. */
    var main: String? = null
    var store = "https://store.example.com"

    /** The `Authorization` the git server takes. */
    var authorization: String? = "Basic " + Base64.encode("me:secret".encodeToByteArray())
    val verified = ArrayList<String>()

    fun add(bytes: ByteArray) = pointerTo(bytes).also { files[it.oid] = bytes }

    fun network() = GitNetwork(HttpClient(MockEngine { request -> answer(request) }), ssh = ssh) { host ->
        asked += host
        credentials
    }

    private suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        val url = request.url
        lock.withLock { seen += "${request.method.value} ${url.host}${url.encodedPath}" }
        if (url.host == "store.example.com") {
            assertNull(request.headers[HttpHeaders.Authorization], "The application's credentials went to the store")
            assertEquals("k/+=", request.headers["X-Key"])
            assertEquals("sig=a%2Fb%2Bc%3D&n=1", url.encodedQuery)
            val oid = url.encodedPath.substringAfterLast('/')
            val hiccup = lock.withLock {
                ranges += "${oid.take(8)} ${request.headers[HttpHeaders.Range]?.removePrefix("bytes=") ?: "all"}"
                hiccups[oid]?.takeIf { it.isNotEmpty() }?.let { listOf(it.removeAt(0)) }
            }
            hiccup?.single()?.let { return respond("", HttpStatusCode.fromValue(it)) }
            instead[oid]?.let { return it() }
            if (request.method.value == "PUT") {
                val body = request.body.toByteArray()
                assertEquals(body.size.toLong(), request.body.contentLength)
                assertEquals(oid, pointerTo(body).oid)
                lock.withLock { files[oid] = body }
                return respond("")
            }
            val file = files[oid] ?: return respond("gone", HttpStatusCode.NotFound)
            val from = request.headers[HttpHeaders.Range]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            val rest = file.copyOfRange(from, if (hiccup != null) from + (file.size - from) / 2 else file.size)
            return if (from == 0) respond(rest) else respond(rest, HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes $from-${file.size - 1}/${file.size}"))
        }
        if (authorization != null && request.headers[HttpHeaders.Authorization] != authorization) return respond("", HttpStatusCode.Unauthorized)
        val path = url.encodedPath
        return when {
            path.endsWith("/objects/batch") -> batch?.invoke(this, request) ?: batch(request)
            path.endsWith("/verify") -> {
                val oid = json(request)["oid"]!!.jsonPrimitive.content
                lock.withLock { verified += oid }
                respond("{}")
            }
            path.endsWith("/info/refs") -> respond(
                line("# service=git-receive-pack\n") + "0000" + line("${main ?: "0".repeat(40)} ${if (main == null) "capabilities^{}" else "refs/heads/main"}\u0000report-status ofs-delta\n") + "0000",
                headers = headersOf(HttpHeaders.ContentType, "application/x-git-receive-pack-advertisement"),
            )
            path.endsWith("/git-receive-pack") -> {
                val said = request.body.toByteArray().decodeToString()
                val names = ArrayList<String>()
                var at = 0
                while (said.substring(at, at + 4) != "0000") {
                    val size = said.substring(at, at + 4).toInt(16)
                    val (_, new, name) = said.substring(at + 4, at + size).substringBefore('\u0000').trim().split(' ')
                    if (name == "refs/heads/main") main = new
                    names += name
                    at += size
                }
                respond(line("unpack ok\n") + names.joinToString("") { line("ok $it\n") } + "0000", headers = headersOf(HttpHeaders.ContentType, "application/x-git-receive-pack-result"))
            }
            else -> respond("{\"message\": \"nothing here\"}", HttpStatusCode.NotFound)
        }
    }

    private fun line(text: String) = (text.length + 4).toString(16).padStart(4, '0') + text

    private suspend fun json(request: HttpRequestData): JsonObject = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject

    private suspend fun MockRequestHandleScope.batch(request: HttpRequestData): HttpResponseData {
        assertEquals("application/vnd.git-lfs+json", request.headers[HttpHeaders.Accept])
        assertEquals("application/vnd.git-lfs+json", request.body.contentType?.let { "${it.contentType}/${it.contentSubtype}" })
        val question = json(request)
        val download = question["operation"]!!.jsonPrimitive.content == "download"
        val wanted = question["objects"]!!.jsonArray.map { it.jsonObject["oid"]!!.jsonPrimitive.content to it.jsonObject["size"]!!.jsonPrimitive.long }
        batches += wanted.map { it.first }
        refs += question["ref"]?.jsonObject?.get("name")?.jsonPrimitive?.content
        val answers = wanted.joinToString { (oid, size) ->
            val action = """{"href": "$store/files/$oid?sig=a%2Fb%2Bc%3D&n=1", "header": {"X-Key": "k/+="}, "expires_in": $lasts}"""
            val rest = when {
                download && oid in files -> """, "actions": {"download": $action}"""
                download -> """, "error": {"code": 404, "message": "Object does not exist"}"""
                oid in files -> ""
                else -> """, "actions": {"upload": $action, "verify": {"href": "https://git.example.com/acme/verify"}}"""
            }
            """{"oid": "$oid", "size": $size, "authenticated": true$rest}"""
        }
        return respond("""{"transfer": "basic", "objects": [$answers], "hash_algo": "sha256"}""")
    }

    /** A gate a request can be held at, to do something while it waits. */
    class Gate {
        val reached = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
    }

    companion object {
        const val ORIGIN = "[remote \"origin\"]\n\turl = https://git.example.com/acme/art.git\n"

        /** Tries again twice, at once. */
        const val HASTY = "[lfs \"transfer\"]\n\tmaxretries = 2\n\tmaxretrydelay = 0\n"
    }
}
