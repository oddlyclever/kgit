package com.oddlyclever.kgit

import io.ktor.client.HttpClient

/**
 * How kgit reaches other repositories: the application's own HTTP client, what it answers when a server asks who is
 * there, and, for addresses such as `git@github.com:owner/repo.git`, what connects over SSH.
 *
 * ```kotlin
 * val network = GitNetwork(httpClient) { host -> if (host == "github.com") GitCredentials("me", token) else null }
 * val repository = Repository.clone("https://github.com/owner/repo.git", "/home/someone/repo", network)
 * ```
 *
 * kgit speaks git's protocol: version 2 for fetching, which GitHub, GitLab and any git since 2.18 serve, and version 0
 * for fetching from a server that offers nothing newer, and for pushing, as git does. It connects over HTTPS, or over
 * SSH through [ssh]; plain HTTP is refused unless the address is this machine. The client is used as the application configured it,
 * with its engine, timeouts and proxy, except that kgit follows redirects itself, so that credentials never follow one
 * to another host. Give the client a timeout: kgit waits as long as it lets a server take.
 *
 * In a browser most git hosts refuse a page from another site, so there [proxy] must be given.
 *
 * @property client the application's client, which kgit does not close.
 * @property credentials asked when a server asks for credentials, for that host. kgit keeps them for the one clone,
 *   fetch or read that asked, and never stores, logs or writes them, or puts them in an error.
 *   They are for HTTPS: an SSH server is never answered with them.
 * @property proxy where to send a request instead of to the server, for a browser.
 * @property ssh what connects to an SSH server. Without it an SSH address is refused, with [GitFailure.Unsupported].
 *   kgit has none of its own, and follows none a repository names: `core.sshCommand` and `GIT_SSH_COMMAND` are ignored.
 */
class GitNetwork(
    val client: HttpClient,
    val proxy: GitProxy? = null,
    val ssh: GitSsh? = null,
    val credentials: GitCredentialsProvider? = null,
)

/** What a server is told when it asks who is there: a user name and a password, or, for most hosts, a token as the password. */
class GitCredentials(
    /** The user name. Hosts that take a token often take any name with it; see what yours asks for. */
    val user: String,
    /** The password or token. */
    val password: String,
) {
    /** Never the password. */
    override fun toString(): String = "GitCredentials($user, password hidden)"
}

/** Gives the credentials for a host when its server asks for them; see [GitNetwork.credentials]. */
fun interface GitCredentialsProvider {
    /**
     * The credentials for [host], such as `github.com`, or null to give none, which ends the clone, fetch or read with
     * [GitFailure.Credentials]. Asked at most once for each host in each of them; credentials the server refuses end it
     * the same way.
     */
    suspend fun credentialsFor(host: String): GitCredentials?
}

/**
 * Sends requests through a server of the application's own, which a browser needs: most git hosts do not allow requests
 * from a page of another site, and the browser refuses to make them.
 *
 * ```kotlin
 * val network = GitNetwork(client, proxy = { url -> "https://proxy.example.com/" + url.removePrefix("https://") })
 * ```
 *
 * The proxy forwards each request to the address it was made from, and the answer back, with headers that allow the
 * page's site; it must let a page send the `Git-Protocol`, `Authorization` and `Content-Type` headers. Credentials are
 * still asked for, and sent, for the git host, not the proxy, so the proxy sees them: give one you run yourself.
 */
fun interface GitProxy {
    /** The address to send the request for [url] to. */
    fun addressFor(url: String): String
}

/**
 * How far a clone or fetch has come, given as objects arrive.
 *
 * Objects arrive first, then those stored as deltas are rebuilt; [deltasResolved] counts up to [deltas] only after every
 * object has arrived.
 */
class TransferProgress internal constructor(
    /** How many objects have arrived. */
    val objectsReceived: Long,
    /** How many objects the server is sending, or 0 before it says. */
    val objects: Long,
    /** How many bytes of objects have arrived. */
    val bytesReceived: Long,
    /** How many of the objects stored as deltas have been rebuilt. */
    val deltasResolved: Long,
    /** How many of the objects are stored as deltas, known once all have arrived. */
    val deltas: Long,
) {
    override fun toString(): String = "$objectsReceived of $objects objects, $bytesReceived bytes, $deltasResolved of $deltas deltas"
}
