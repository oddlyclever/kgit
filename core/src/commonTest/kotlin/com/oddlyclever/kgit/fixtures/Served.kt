package com.oddlyclever.kgit.fixtures

import com.oddlyclever.kgit.GitCredentials
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.GitProxy
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.MemoryStorage
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.internal.inBrowser
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter

/**
 * The test server, `GitServer` in the JVM's tests, as a test on any target reaches it: through the platform's own
 * engine, and in a browser through the server's proxy, since the browser refuses it otherwise.
 */
internal open class Served(val address: String) {
    /**
     * One client for every test of a run. A client keeps a thread waiting on its connections until it is closed, and a
     * test class is made anew for each test, so one a test would run the coroutines' dispatcher out of threads by the end.
     */
    val client: HttpClient get() = shared

    /** Every address asked for, as the proxy saw it, to count the requests a call made. */
    val requests = mutableListOf<String>()

    /** The network a test uses: through the proxy in a browser, and straight to the server elsewhere. */
    open fun network(credentials: Map<String, GitCredentials> = emptyMap(), asked: MutableList<String>? = null, direct: Boolean = false) = GitNetwork(
        client,
        proxy = GitProxy { url ->
            requests += url
            if (inBrowser && !direct) "$address/proxy/$url" else url
        },
        credentials = { host ->
            asked?.add(host)
            credentials[host]
        },
    )

    /** A network that cannot reach the server. */
    open fun nowhere() = GitNetwork(client, proxy = { "http://localhost:9/nowhere" })

    open fun url(mode: String, repository: String) = "$address/$mode/$repository"

    suspend fun text(path: String): String = client.get("$address/$path").bodyAsText()

    /** A copy of [template] that this test alone changes. */
    suspend fun copy(template: String): String = text("new/$template")

    suspend fun change(repository: String, step: Int) = text("change/$repository/$step")

    /**
     * git's own clone of [repository], called [name], cloned or fetched into ([verb]) with git's [arguments]: lines of
     * `shallow`, `commit` and `ref` for what it then has.
     */
    suspend fun git(repository: String, name: String, verb: String, vararg arguments: String): List<String> =
        text("shallow/$repository/$name/$verb?" + arguments.joinToString("&") { it.encodeURLParameter() }).lines().filter(String::isNotBlank)

    /** What git says is in [repository]: lines of `head`, `ref`, `objects`, `without-blobs` and `file`. */
    suspend fun answers(repository: String): List<String> = text("answers/$repository").lines().filter(String::isNotBlank)

    private companion object {
        val shared = HttpClient()
    }
}

/** Every file below [path] and what it holds, to look for what must never be written. */
internal suspend fun GitStorage.everything(path: String, depth: Int = 0): Map<String, ByteArray> = buildMap {
    for (name in list(path)) {
        val here = "$path/$name"
        when (kind(here)) {
            com.oddlyclever.kgit.StorageKind.Directory -> if (depth < 32) putAll(everything(here, depth + 1))
            com.oddlyclever.kgit.StorageKind.File -> open(here)?.let { file -> put(here, file.read(0, file.size.toInt())).also { file.close() } }
            else -> {}
        }
    }
}

/** Runs [check] in memory, and again in the platform's own storage, each with a new directory to clone into. */
internal suspend fun writableEverywhere(check: suspend (WritableGitStorage, String) -> Unit) {
    check(MemoryStorage(), "/clones")
    withPlace { place -> check(place.storage as WritableGitStorage, "${place.root}/clones") }
}
