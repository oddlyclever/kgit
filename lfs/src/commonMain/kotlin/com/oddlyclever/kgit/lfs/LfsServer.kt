package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.FilterBody
import com.oddlyclever.kgit.FilterRequests
import com.oddlyclever.kgit.FilterResponse
import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSshAddress
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * An LFS server, spoken to as its batch API has it: asked about files a hundred at a time, it says where each is to be
 * fetched from or sent to, which is often another host. Files go by the `basic` transfer, a request for each.
 */
internal class LfsServer private constructor(
    private val requests: FilterRequests,
    private val direction: LfsDirection,
    /** Where it is asked, unless signing in over SSH gives another address. */
    val address: String,
    /** Where to ask to be signed in, for a repository reached over SSH, and the path to ask with. */
    private val ssh: Pair<GitSshAddress, String>?,
    private val branch: String?,
) {
    /** Where to ask, and with what headers, until [until]. */
    private class SignedIn(val address: String, val headers: Map<String, String>, val until: () -> Boolean)

    private var signedIn: SignedIn? = null

    /** What the server said, and when it did, which says when an address it gave is past its time. */
    class Answered(private val answers: Map<String, Answer>) {
        private val at = TimeSource.Monotonic.markNow()

        operator fun get(file: LfsPointer): Answer? = answers[file.oid]

        /** Whether [action] may no longer be used. A time that was past when it was given is a clock that is wrong. */
        fun isOver(action: Action): Boolean {
            val lasts = lasts(action.expiresIn, action.expiresAt)?.takeIf { it > Duration.ZERO } ?: return false
            return at.elapsedNow() > lasts - minOf(EARLY, lasts / 2)
        }
    }

    /** Asks the server about [files], at most [MOST_AT_ONCE], and gives what it says of each. */
    suspend fun ask(files: List<LfsPointer>): Answered {
        val signed = signedIn?.takeIf { it.until() } ?: signIn().also { signedIn = it }
        val question = Question(direction.text, listOf("basic"), branch?.let(::Ref), files.map { Described(it.oid, it.size) }, "sha256")
        val body = json.encodeToString(Question.serializer(), question).encodeToByteArray()
        val answers = requests.send("POST", "${signed.address}/objects/batch", signed.headers, accept = JSON, body = { FilterBody(JSON, body) }) { response ->
            if (!response.isSuccess) refuse(response)
            val text = response.readAll(MOST_ANSWER).decodeToString()
            try {
                json.decodeFromString(Answers.serializer(), text)
            } catch (e: SerializationException) {
                throw GitException(GitFailure.Damaged, "The server's answer about large files cannot be read", e)
            } catch (e: IllegalArgumentException) {
                throw GitException(GitFailure.Damaged, "The server's answer about large files cannot be read", e)
            }
        }
        if (answers.transfer != null && answers.transfer != "basic") {
            throw GitException(GitFailure.Unsupported, "The server wants large files sent by \"${answers.transfer.take(40)}\", which was not offered")
        }
        return Answered(answers.objects.associateBy { it.oid })
    }

    /**
     * Fetches the file [action] leads to into [part], from where it ends: all of it, when the server would rather not send
     * the rest alone.
     */
    suspend fun download(action: Action, part: LfsPart) {
        val from = part.size
        if (from > 0) {
            val sent = requests.send("GET", action.href, action.header.orEmpty() + ("Range" to "bytes=$from-"), signed = true) { response ->
                if (response.status == 416) return@send false
                if (!response.isSuccess) refuse(response)
                if (response.status == 206) {
                    val starts = response.header("Content-Range")?.trim()?.removePrefix("bytes ")?.substringBefore('-')?.trim()?.toLongOrNull()
                    if (starts != from) return@send false
                } else {
                    part.restart()
                }
                receive(response, part)
                true
            }
            if (sent) return
            part.restart()
        }
        requests.send("GET", action.href, action.header.orEmpty(), signed = true) { response ->
            if (!response.isSuccess) refuse(response)
            receive(response, part)
        }
    }

    private suspend fun receive(response: FilterResponse, part: LfsPart) {
        while (true) {
            val bytes = response.read()
            if (bytes.isEmpty()) return
            part.write(bytes)
        }
    }

    /** Sends [file] where [action] leads, [write] writing its bytes. */
    suspend fun upload(action: Action, file: LfsPointer, write: suspend (suspend (ByteArray) -> Unit) -> Unit) =
        requests.send("PUT", action.href, action.header.orEmpty(), body = { FilterBody("application/octet-stream", file.size, write) }, signed = true) { response ->
            if (!response.isSuccess) refuse(response)
        }

    /** Tells the server at [action] that [file] was sent, where it asked to be told, and has it check. */
    suspend fun verify(action: Action, file: LfsPointer) {
        val body = json.encodeToString(Described.serializer(), Described(file.oid, file.size)).encodeToByteArray()
        requests.send("POST", action.href, action.header.orEmpty(), accept = JSON, body = { FilterBody(JSON, body) }, signed = true) { response ->
            if (!response.isSuccess) refuse(response)
        }
    }

    /** Where to ask: over SSH the server says, and gives what signs the requests in; otherwise it is known. */
    private suspend fun signIn(): SignedIn {
        val (server, path) = ssh ?: return SignedIn(address, emptyMap()) { true }
        val word = if (path.all { it.isLetterOrDigit() && it.code < 128 || it in "._/-" }) path else GitSshAddress.quoted(path)
        val started = TimeSource.Monotonic.markNow()
        val answer = requests.run(server, "git-lfs-authenticate $word ${direction.text}")
        // A server that does not have the command may still have LFS over HTTPS, without what the command gives.
        if (answer.status == NO_COMMAND) return SignedIn(address, emptyMap()) { true }
        if (answer.status != 0) {
            val why = answer.error.ifEmpty { "its command ended with status ${answer.status}" }
            throw GitException(GitFailure.Refused, "The server at ${server.host} refused to sign in for large files: $why")
        }
        val given = try {
            json.decodeFromString(Authenticated.serializer(), answer.output)
        } catch (e: IllegalArgumentException) {
            throw GitException(GitFailure.Damaged, "What the server at ${server.host} answered to sign in for large files cannot be read", e)
        }
        val left = lasts(given.expiresIn, given.expiresAt)
        return SignedIn(given.href?.trimEnd('/')?.takeIf(String::isNotEmpty) ?: address, given.header.orEmpty()) {
            left == null || started.elapsedNow() < left - EARLY
        }
    }

    private suspend fun refuse(response: FilterResponse): Nothing {
        // A server says what is wrong in a message, but one of storage's may answer with anything.
        val said = try {
            json.decodeFromString(Said.serializer(), response.readAll(MOST_SAID).decodeToString()).message
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: GitException) {
            null
        }
        val error = GitException(GitFailure.Refused, "the server answered ${response.status}" + shown(said).let { if (it.isEmpty()) "" else ": $it" })
        val after = response.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.seconds
        // Busy or broken for now; one that wants to be left alone for longer than this has refused.
        if (response.status in passing && (after == null || after <= MOST_WAIT)) throw TryAgain(error, after)
        throw error
    }

    @Serializable
    private class Question(
        @SerialName("operation") val operation: String,
        @SerialName("transfers") val transfers: List<String>,
        @SerialName("ref") val ref: Ref?,
        @SerialName("objects") val objects: List<Described>,
        @SerialName("hash_algo") val hash: String,
    )

    @Serializable
    private class Ref(@SerialName("name") val name: String)

    @Serializable
    private class Described(@SerialName("oid") val oid: String, @SerialName("size") val size: Long)

    @Serializable
    private class Answers(@SerialName("transfer") val transfer: String? = null, @SerialName("objects") val objects: List<Answer> = emptyList())

    /** What the server says of one file: what to do, or what is wrong. Neither, for an upload, means it has the file. */
    @Serializable
    class Answer(
        @SerialName("oid") val oid: String,
        @SerialName("actions") val actions: Actions? = null,
        @SerialName("error") val error: Problem? = null,
    )

    @Serializable
    class Actions(
        @SerialName("download") val download: Action? = null,
        @SerialName("upload") val upload: Action? = null,
        @SerialName("verify") val verify: Action? = null,
    )

    @Serializable
    class Action(
        @SerialName("href") val href: String,
        @SerialName("header") val header: Map<String, String>? = null,
        @SerialName("expires_in") val expiresIn: Long? = null,
        @SerialName("expires_at") val expiresAt: String? = null,
    )

    @Serializable
    class Problem(@SerialName("code") val code: Int = 0, @SerialName("message") val message: String? = null)

    @Serializable
    private class Said(@SerialName("message") val message: String? = null)

    @Serializable
    private class Authenticated(
        @SerialName("href") val href: String? = null,
        @SerialName("header") val header: Map<String, String>? = null,
        @SerialName("expires_in") val expiresIn: Long? = null,
        @SerialName("expires_at") val expiresAt: String? = null,
    )

    companion object {
        const val MOST_AT_ONCE = 100
        private const val JSON = "application/vnd.git-lfs+json"
        private const val MOST_ANSWER = 8 * 1024 * 1024
        private const val MOST_SAID = 64 * 1024
        private const val NO_COMMAND = 127

        /** The answers of a server that may do better later. */
        private val passing = setOf(408, 429, 500, 502, 503, 504)

        /** The longest a server's `Retry-After` is waited for. */
        private val MOST_WAIT = 60.seconds

        /** How long before a sign-in or an address ends it is asked for again. */
        private val EARLY = 30.seconds

        /** How long what a server gave lasts from now, where it says. */
        private fun lasts(seconds: Long?, until: String?): Duration? =
            seconds?.takeIf { it > 0 }?.seconds ?: until?.let { Instant.parseOrNull(it) }?.let { it - Clock.System.now() }

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        /**
         * The server for [remote], where [settings] say it is. [branch] is the reference the files are for, where there is
         * one, which some servers decide by.
         *
         * @throws GitException [GitFailure.NotFound] when the remote has no address, and [GitFailure.Unsupported] when it
         *   is not one large files can be fetched from.
         */
        fun of(requests: FilterRequests, settings: LfsSettings, direction: LfsDirection, remote: String, branch: String?): LfsServer {
            val (named, derived) = settings.server(direction, remote)
                ?: throw GitException(GitFailure.NotFound, "The remote $remote has no address, so there is no server to look for large files on")
            val address = named.trimEnd('/')
            val suffix = when {
                !derived -> ""
                address.endsWith(".git") -> "/info/lfs"
                else -> ".git/info/lfs"
            }
            val ssh = GitSshAddress.parse(address)
            if (ssh != null) {
                // As written, `ssh://` having its path from the first slash and `host:path` from after the colon.
                val path = if ("://" in address) "/" + ssh.path.removePrefix("/") else ssh.path
                val host = if (':' in ssh.host) "[${ssh.host}]" else ssh.host
                val web = "https://$host" + (if ("://" in address) path else "/$path") + suffix
                return LfsServer(requests, direction, web, ssh to path, branch)
            }
            val web = if (address.startsWith("git://")) "https://" + address.removePrefix("git://") else address
            if (!web.startsWith("https://") && !web.startsWith("http://")) {
                throw GitException(GitFailure.Unsupported, "Large files are fetched over HTTPS, and the remote $remote is at an address of another kind")
            }
            return LfsServer(requests, direction, web + suffix, null, branch)
        }

        /** What a server said, short enough and fit to be shown. */
        fun shown(text: String?): String = text.orEmpty().map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(200)
    }
}

/** What went wrong may go right a little later, [after] so long where the server said. [error] is what it is until then. */
internal class TryAgain(val error: GitException, val after: Duration? = null) : Exception(error.message, error)
