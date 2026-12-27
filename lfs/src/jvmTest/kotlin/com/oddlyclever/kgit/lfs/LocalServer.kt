package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitNetwork
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A host with git repositories, through `git http-backend`, and an LFS server for them, on this machine. Everything but
 * the files themselves wants `user` and `secret`; the files want a key that the LFS server gives.
 */
internal class LocalServer(private val root: File) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val client = HttpClient(CIO) { engine { requestTimeout = 0 } }

    /** The files the LFS server was asked for, and sent, in order: `GET <hash>`, `PUT <hash>`. */
    val moved = CopyOnWriteArrayList<String>()

    /** How many of the next downloads to break off half way, and what each download asked for the rest of. */
    val breaks = AtomicInteger()
    val ranges = CopyOnWriteArrayList<String>()

    init {
        server.createContext("/") { exchange -> exchange.use { handle(it) } }
        server.executor = threads
        server.start()
    }

    fun url(repository: String) = "http://127.0.0.1:${server.address.port}/$repository"

    fun network() = GitNetwork(client) { GitCredentials("user", "secret") }

    /** Where the LFS server keeps a file. */
    fun file(oid: String) = File(root, "large/$oid")

    override fun close() {
        client.close()
        server.stop(0)
        threads.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        if (path.startsWith("/large/")) return large(exchange, path.substringAfterLast('/'))
        if (exchange.requestHeaders.getFirst("Authorization") != "Basic " + Base64.getEncoder().encodeToString("user:secret".toByteArray())) {
            exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"local\"")
            return exchange.sendResponseHeaders(401, -1)
        }
        when {
            path.endsWith("/info/lfs/objects/batch") -> batch(exchange)
            path.endsWith("/info/lfs/verify") -> {
                val asked = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
                val there = file(asked.getValue("oid").jsonPrimitive.content).length() == asked.getValue("size").jsonPrimitive.long
                say(exchange, if (there) 200 else 404, "{}")
            }
            "/info/lfs/" in path -> say(exchange, 404, "{\"message\": \"not here\"}")
            else -> git(exchange, path)
        }
    }

    private fun large(exchange: HttpExchange, oid: String) {
        if (exchange.requestHeaders.getFirst("X-Key") != "key") return exchange.sendResponseHeaders(403, -1)
        moved += "${exchange.requestMethod} $oid"
        val file = file(oid)
        if (exchange.requestMethod == "PUT") {
            file.parentFile.mkdirs()
            val coming = File.createTempFile("coming", null, file.parentFile)
            val digest = MessageDigest.getInstance("SHA-256")
            coming.outputStream().use { out ->
                val part = ByteArray(64 * 1024)
                while (true) {
                    val count = exchange.requestBody.read(part)
                    if (count < 0) break
                    digest.update(part, 0, count)
                    out.write(part, 0, count)
                }
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != oid) {
                coming.delete()
                return exchange.sendResponseHeaders(422, -1)
            }
            coming.renameTo(file)
            return exchange.sendResponseHeaders(200, -1)
        }
        if (!file.isFile) return exchange.sendResponseHeaders(404, -1)
        val from = exchange.requestHeaders.getFirst("Range")?.also(ranges::add)?.removePrefix("bytes=")?.substringBefore('-')?.toLong() ?: 0
        if (from > 0) exchange.responseHeaders.add("Content-Range", "bytes $from-${file.length() - 1}/${file.length()}")
        exchange.sendResponseHeaders(if (from > 0) 206 else 200, file.length() - from)
        file.inputStream().use { input ->
            input.skipNBytes(from)
            if (breaks.getAndUpdate { maxOf(0, it - 1) } > 0) {
                exchange.responseBody.write(input.readNBytes(((file.length() - from) / 2).toInt()))
                exchange.responseBody.flush()
                // Closed with less than was promised, the connection is cut.
                throw IOException("broken off")
            }
            input.copyTo(exchange.responseBody, 64 * 1024)
        }
    }

    private fun batch(exchange: HttpExchange) {
        val asked = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
        val base = "http://127.0.0.1:${server.address.port}"
        val lfs = base + exchange.requestURI.path.removeSuffix("/objects/batch")
        val answers = asked.getValue("objects").jsonArray.joinToString { each ->
            val oid = each.jsonObject.getValue("oid").jsonPrimitive.content
            val action = "{\"href\": \"$base/large/$oid\", \"header\": {\"X-Key\": \"key\"}}"
            val basic = exchange.requestHeaders.getFirst("Authorization")
            val rest = when {
                asked.getValue("operation").jsonPrimitive.content == "download" ->
                    if (file(oid).isFile) ", \"actions\": {\"download\": $action}" else ", \"error\": {\"code\": 404, \"message\": \"Object does not exist\"}"
                file(oid).isFile -> ""
                else -> ", \"actions\": {\"upload\": $action, \"verify\": {\"href\": \"$lfs/verify\", \"header\": {\"Authorization\": \"$basic\"}}}"
            }
            "{\"oid\": \"$oid\", \"size\": ${each.jsonObject.getValue("size").jsonPrimitive.long}$rest}"
        }
        say(exchange, 200, "{\"transfer\": \"basic\", \"objects\": [$answers]}")
    }

    private fun say(exchange: HttpExchange, status: Int, text: String) {
        exchange.responseHeaders.add("Content-Type", "application/vnd.git-lfs+json")
        val bytes = text.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    /** Runs `git http-backend` for the request, as a web server runs it. */
    private fun git(exchange: HttpExchange, path: String) {
        val process = ProcessBuilder("git", "http-backend").redirectError(ProcessBuilder.Redirect.DISCARD).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment() += mapOf(
                "GIT_PROJECT_ROOT" to root.path, "GIT_HTTP_EXPORT_ALL" to "1", "GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null",
                "REQUEST_METHOD" to exchange.requestMethod, "PATH_INFO" to path, "QUERY_STRING" to exchange.requestURI.rawQuery.orEmpty(),
                "CONTENT_TYPE" to exchange.requestHeaders.getFirst("Content-Type").orEmpty(), "REMOTE_ADDR" to "127.0.0.1", "GATEWAY_INTERFACE" to "CGI/1.1",
                "GIT_CONFIG_COUNT" to "2", "GIT_CONFIG_KEY_0" to "http.receivepack", "GIT_CONFIG_VALUE_0" to "true",
                "GIT_CONFIG_KEY_1" to "receive.autogc", "GIT_CONFIG_VALUE_1" to "false",
            )
            exchange.requestHeaders.getFirst("Git-Protocol")?.let { environment()["GIT_PROTOCOL"] = it }
            exchange.requestHeaders.getFirst("Content-Encoding")?.let { environment()["HTTP_CONTENT_ENCODING"] = it }
        }.start()
        val body = exchange.requestBody.readBytes()
        thread(isDaemon = true) { process.outputStream.use { it.write(body) } }
        val output = process.inputStream.buffered()
        var status = 200
        while (true) {
            val line = generateSequence { output.read().takeIf { it >= 0 && it != '\n'.code } }.map { it.toChar() }.joinToString("").trimEnd('\r')
            if (line.isEmpty()) break
            val (name, value) = line.split(':', limit = 2).map(String::trim)
            if (name == "Status") status = value.substringBefore(' ').toInt() else exchange.responseHeaders.add(name, value)
        }
        exchange.sendResponseHeaders(status, 0)
        output.copyTo(exchange.responseBody)
        process.waitFor()
    }
}
