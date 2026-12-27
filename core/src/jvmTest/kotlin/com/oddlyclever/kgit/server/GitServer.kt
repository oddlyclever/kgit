package com.oddlyclever.kgit.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Serves repositories with the installed git's own `git http-backend`, so that kgit's clones and fetches are checked
 * against what git does. In the JVM's tests it runs in the test; for the other targets it runs by itself:
 *
 * ```
 * ./gradlew :core:testServer            # then, elsewhere:
 * KGIT_TEST_SERVER=http://localhost:8765 ./gradlew :core:macosArm64Test
 * ```
 *
 * Every address is below `/<mode>/<repository>`:
 * - `git`: as git serves it, with partial clones allowed.
 * - `old`: version 0 of the protocol only, as a server too old for version 2, with partial clones allowed and any
 *   object its branches reach fetched by its id, as a partial clone's later reads need.
 * - `oldnofilter`: version 0 only, without partial clones.
 * - `nofilter`: without partial clones.
 * - `nothin`: says, in its advertisement for pushing, that it takes no thin packs, as `no-thin` asks.
 * - `auth`: asks for `user` and `secret`.
 * - `moved`: redirects its first request to `git`, as a repository that has moved.
 * - `away`: asks for credentials as `auth` does, then redirects to `seen` on `127.0.0.1`, another host than
 *   `localhost`, which records whether credentials came with the request.
 *
 * Every mode takes pushes as well, which git's server refuses unless allowed: push only to a copy. What is pushed is
 * checked strictly, and kept as a pack by `git index-pack` however few objects it holds, as a large push would be.
 *
 * `/proxy/<address>` forwards to this server, with the headers a browser needs; `/new/<template>` makes a copy of a
 * repository for one test to change, `/change/<repository>/<step>` changes it as git would be used to, and
 * `/answers/<repository>` says what git says is in it. `/shallow/<repository>/<name>/clone?<argument>&…` makes git's
 * own clone of it, called [name], with the arguments given, such as `--depth=1`; `/shallow/<repository>/<name>/fetch?…`
 * fetches into that clone; and each says what git then has, to compare a shallow clone of kgit's with git's.
 * `/hook/<repository>` gives a copy a hook that refuses any branch whose name begins `refused-`, with a reason, as a
 * server's own rules refuse a push; and `/fsck/<repository>` says `ok` when `git fsck --strict` finds nothing wrong in
 * it, or what git found.
 */
class GitServer(port: Int = 0) : AutoCloseable {
    val root: File = Files.createTempDirectory("kgit-server").toFile()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 64)
    private val copies = AtomicInteger()

    /** What `seen` was sent: whether each request carried credentials. */
    val seen = ConcurrentLinkedQueue<Boolean>()

    /** Each request to fetch, `<mode> 2` or `<mode> 0` by the version of git's protocol it was written in. */
    val fetches = ConcurrentLinkedQueue<String>()

    val port: Int get() = server.address.port
    val url: String get() = "http://localhost:$port"

    init {
        Repositories.make(root)
        server.createContext("/") { exchange ->
            try {
                handle(exchange)
            } catch (e: Throwable) {
                runCatching { exchange.sendResponseHeaders(500, -1) }
            } finally {
                exchange.close()
            }
        }
        server.executor = Executors.newCachedThreadPool { runnable -> Thread(runnable).apply { isDaemon = true } }
        server.start()
    }

    /** A copy of [template] for one test to change, and its name. */
    fun copy(template: String): String {
        val name = "${template.removeSuffix(".git")}-${copies.incrementAndGet()}.git"
        File(root, template).copyRecursively(File(root, name))
        return name
    }

    fun git(repository: String, vararg arguments: String): String = Repositories.git(File(root, repository), *arguments)

    override fun close() {
        server.stop(0)
        root.deleteRecursively()
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        val parts = path.trimStart('/').split('/')
        // Only the proxy allows a page of another site, as a git host does not: a browser refuses the rest.
        if (exchange.requestMethod == "OPTIONS") return if (parts[0] == "proxy") cors(exchange) else exchange.sendResponseHeaders(404, -1)
        when (parts[0]) {
            "proxy" -> return proxy(exchange, path.removePrefix("/proxy/") + (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""))
            "new" -> return text(exchange, copy(parts[1]))
            "change" -> return text(exchange, Repositories.change(File(root, parts[1]), parts[2].toInt()))
            "answers" -> return text(exchange, Repositories.answers(File(root, parts[1])))
            "hook" -> return text(exchange, Repositories.hook(File(root, parts[1])))
            "fsck" -> return text(exchange, Repositories.fsck(File(root, parts[1])))
            "shallow" -> {
                val arguments = exchange.requestURI.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).map { URLDecoder.decode(it, Charsets.UTF_8) }
                return text(exchange, Repositories.shallow(root, parts[1], parts[2], parts[3], arguments))
            }
            "seen" -> {
                seen += exchange.requestHeaders.getFirst("Authorization") != null
                return backend(exchange, parts.drop(1), emptyMap())
            }
        }
        val rest = parts.drop(1)
        when (parts[0]) {
            "git" -> backend(exchange, rest, emptyMap())
            "old" -> backend(exchange, rest, mapOf("uploadpack.allowReachableSHA1InWant" to "true"), protocol = false)
            "oldnofilter" -> backend(exchange, rest, mapOf("uploadpack.allowFilter" to "false"), protocol = false)
            "nofilter" -> backend(exchange, rest, mapOf("uploadpack.allowFilter" to "false"))
            "nothin" -> backend(exchange, rest, emptyMap(), noThin = true)
            "auth" -> if (authorized(exchange)) backend(exchange, rest, emptyMap())
            "moved" -> redirect(exchange, "/git/" + rest.joinToString("/") + "?" + exchange.requestURI.rawQuery)
            "away" -> if (authorized(exchange)) redirect(exchange, "http://127.0.0.1:$port/seen/" + rest.joinToString("/") + "?" + exchange.requestURI.rawQuery)
            else -> exchange.sendResponseHeaders(404, -1)
        }
    }

    /** Whether the request carries `user` and `secret`; when it does not, the server has asked for them. */
    private fun authorized(exchange: HttpExchange): Boolean {
        val expected = "Basic " + Base64.getEncoder().encodeToString("user:secret".toByteArray())
        if (exchange.requestHeaders.getFirst("Authorization") == expected) return true
        exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"kgit\"")
        exchange.sendResponseHeaders(401, -1)
        return false
    }

    private fun text(exchange: HttpExchange, text: String) {
        val bytes = text.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/plain")
        exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun redirect(exchange: HttpExchange, location: String) {
        exchange.responseHeaders.add("Location", location)
        exchange.sendResponseHeaders(301, -1)
    }

    private fun cors(exchange: HttpExchange) {
        exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
        exchange.responseHeaders.add("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        exchange.responseHeaders.add("Access-Control-Allow-Headers", "Git-Protocol, Authorization, Content-Type, Accept, User-Agent")
        exchange.responseHeaders.add("Access-Control-Max-Age", "600")
        exchange.sendResponseHeaders(204, -1)
    }

    /** Forwards a request to this same server, never anywhere else, as a browser's proxy would. */
    private fun proxy(exchange: HttpExchange, address: String) {
        val target = URI(address)
        if (target.port != port || target.host !in setOf("localhost", "127.0.0.1")) return exchange.sendResponseHeaders(403, -1)
        val connection = target.toURL().openConnection() as java.net.HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = exchange.requestMethod
        for (name in listOf("Git-Protocol", "Authorization", "Content-Type", "Accept")) exchange.requestHeaders.getFirst(name)?.let { connection.setRequestProperty(name, it) }
        if (exchange.requestMethod == "POST") {
            connection.doOutput = true
            exchange.requestBody.copyTo(connection.outputStream)
        }
        val status = connection.responseCode
        connection.headerFields.forEach { (name, values) ->
            if (name != null && name.lowercase() !in setOf("transfer-encoding", "content-length", "connection", "access-control-allow-origin")) values.forEach { exchange.responseHeaders.add(name, it) }
        }
        exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
        exchange.sendResponseHeaders(status, 0)
        (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.copyTo(exchange.responseBody) }
    }

    /** Runs `git http-backend` for the request, as a web server runs it. */
    private fun backend(exchange: HttpExchange, rest: List<String>, config: Map<String, String>, protocol: Boolean = true, noThin: Boolean = false) {
        val process = ProcessBuilder("git", "http-backend").apply {
            val environment = environment()
            environment.keys.removeIf { it.startsWith("GIT_") }
            environment["GIT_PROJECT_ROOT"] = root.path
            environment["GIT_HTTP_EXPORT_ALL"] = "1"
            environment["GIT_CONFIG_NOSYSTEM"] = "1"
            environment["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment["REQUEST_METHOD"] = exchange.requestMethod
            environment["PATH_INFO"] = "/" + rest.joinToString("/")
            environment["QUERY_STRING"] = exchange.requestURI.rawQuery ?: ""
            environment["CONTENT_TYPE"] = exchange.requestHeaders.getFirst("Content-Type") ?: ""
            environment["REMOTE_ADDR"] = "127.0.0.1"
            environment["GATEWAY_INTERFACE"] = "CGI/1.1"
            if (protocol) exchange.requestHeaders.getFirst("Git-Protocol")?.let { environment["GIT_PROTOCOL"] = it }
            val settings = mapOf("uploadpack.allowFilter" to "true", "http.receivepack" to "true", "receive.unpackLimit" to "1", "receive.fsckObjects" to "true",
                // git's housekeeping after a push would race a test that checks the repository the moment the push is done.
                "receive.autogc" to "false") + config
            environment["GIT_CONFIG_COUNT"] = settings.size.toString()
            settings.entries.forEachIndexed { i, (key, value) ->
                environment["GIT_CONFIG_KEY_$i"] = key
                environment["GIT_CONFIG_VALUE_$i"] = value
            }
        }.start()
        thread(isDaemon = true) { process.errorStream.copyTo(ByteArrayOutputStream()) }
        val body = exchange.requestBody.readBytes()
        if (exchange.requestMethod == "POST" && rest.lastOrNull() == "git-upload-pack") {
            fetches += "${exchange.requestURI.rawPath.trimStart('/').substringBefore('/')} " + if (String(body, Charsets.ISO_8859_1).contains("command=")) "2" else "0"
        }
        thread(isDaemon = true) {
            process.outputStream.use { it.write(body) }
        }
        val output = process.inputStream.buffered()
        var status = 200
        while (true) {
            val line = generateSequence { output.read().takeIf { it >= 0 && it != '\n'.code } }.map { it.toChar() }.joinToString("").trimEnd('\r')
            if (line.isEmpty()) break
            val name = line.substringBefore(':').trim()
            val value = line.substringAfter(':').trim()
            if (name.equals("Status", ignoreCase = true)) status = value.substringBefore(' ').toInt() else exchange.responseHeaders.add(name, value)
        }
        exchange.sendResponseHeaders(status, 0)
        if (noThin && exchange.requestURI.rawQuery.orEmpty().contains("service=git-receive-pack") && rest.lastOrNull() == "refs") {
            exchange.responseBody.write(withNoThin(output.readBytes()))
        } else {
            output.copyTo(exchange.responseBody)
        }
        process.waitFor()
    }
}

/** Runs a server by itself, for the targets that cannot start one: `./gradlew :core:testServer`. */
/**
 * A push advertisement with `no-thin` added to the capabilities on its first reference line: after the `# service`
 * line and its flush, a pkt-line whose length is written again.
 */
private fun withNoThin(advertisement: ByteArray): ByteArray {
    fun length(at: Int) = String(advertisement, at, 4).toInt(16)
    var at = length(0)
    at += 4
    val size = length(at)
    val line = String(advertisement, at + 4, size - 4, Charsets.ISO_8859_1)
    val changed = line.trimEnd('\n') + " no-thin\n"
    val written = "%04x".format(changed.length + 4) + changed
    return advertisement.copyOf(at) + written.toByteArray(Charsets.ISO_8859_1) + advertisement.copyOfRange(at + size, advertisement.size)
}

fun main(arguments: Array<String>) {
    val server = GitServer(arguments.firstOrNull()?.toInt() ?: 8765)
    println("kgit's test server is at ${server.url}, serving ${server.root}")
    Runtime.getRuntime().addShutdownHook(Thread { server.close() })
    Thread.currentThread().join()
}
