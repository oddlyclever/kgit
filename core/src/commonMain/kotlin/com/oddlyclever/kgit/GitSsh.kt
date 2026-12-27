package com.oddlyclever.kgit

/**
 * Connects to SSH servers for kgit, which speaks git's protocol over the connection but starts no program, opens no
 * socket and holds no key: whose key is used, and which servers are trusted, are this provider's to decide.
 *
 * ```kotlin
 * val network = GitNetwork(httpClient, ssh = { request ->
 *     val session = sshLibrary.connect(request.host, request.port ?: 22, request.user ?: "git")
 *     MyConnection(session.exec(request.command, request.environment))
 * })
 * val repository = Repository.clone("git@example.com:acme/notes.git", "/home/someone/notes", network)
 * ```
 *
 * On a desktop, `InstalledSsh` in `com.oddlyclever.kgit:kgit-ssh` is one, which starts the `ssh` already installed.
 *
 * A provider must check the server's host key, and refuse one that is unknown or has changed: nothing else tells the
 * server from another in its place. A repository's submodules may name any host, so a provider that signs in with a key
 * can refuse those the application does not expect.
 */
fun interface GitSsh {
    /**
     * Connects to [request]'s host, signs in, and runs its command there. Called once for each clone, fetch, push, or read
     * of a file a partial clone left out, each closing the connection it was given.
     *
     * A [GitException] thrown here, or by the connection, reaches the application as it is, so a provider that knows what
     * went wrong can say: [GitFailure.Credentials] for a key the server refuses, say. Anything else thrown is reported as
     * [GitFailure.Network]. When cancelled, it leaves nothing open.
     */
    suspend fun connect(request: GitSshRequest): GitSshConnection
}

/**
 * A command to run on an SSH server.
 *
 * The host, user and command never begin with `-`, and none has a control character. The host and user have no
 * character a shell gives a meaning to.
 */
class GitSshRequest(
    /** The server's name or address, an IPv6 one without brackets. It may be an alias the provider knows. */
    val host: String,
    /** The port, or null when the address has none. */
    val port: Int?,
    /** The user to sign in as, or null when the address has none. */
    val user: String?,
    /** The command, one line for the server's shell, its argument quoted as git quotes it: `git-upload-pack '/acme/notes.git'`. */
    val command: String,
    /**
     * What to ask the server to set in the command's environment: `GIT_PROTOCOL`, to have the newer version of git's
     * protocol. Many servers allow none of it, and that is not an error: kgit then speaks the older version.
     */
    val environment: Map<String, String>,
) {
    override fun toString(): String = "GitSshRequest(${user?.let { "$it@" }.orEmpty()}$host${port?.let { ":$it" }.orEmpty()}, $command)"
}

/**
 * A command running on an SSH server, as [GitSsh] gives it.
 *
 * [read] and [write] are called at the same time, each by one caller, since the server may stop reading until it is
 * read from. Each suspends rather than blocks its thread, and ends when its coroutine is cancelled.
 */
interface GitSshConnection {
    /**
     * Puts what the command has written to its standard output, at least one byte, into [into] from [from] and before
     * [to], waiting for it, and returns how many; -1 when the command has closed it and all of it was read.
     */
    suspend fun read(into: ByteArray, from: Int, to: Int): Int

    /** Sends the bytes of [bytes] from [from] and before [to] to the command's standard input, all of them, without holding any back. */
    suspend fun write(bytes: ByteArray, from: Int, to: Int)

    /**
     * How the command ended, waiting until it has. Asked only after [read] has returned -1, when that was too soon, to
     * say why.
     */
    suspend fun end(): GitSshEnd

    /** Closes the connection, whether or not the command has ended, and ends any [read] and [write] still waiting. Called once. */
    suspend fun close()
}

/** How a command on an SSH server ended. */
class GitSshEnd(
    /**
     * The command's exit status, or null when there is none because the connection was lost. 255 is taken for the
     * connection's own failure, as the `ssh` program uses it.
     */
    val status: Int?,
    /**
     * What was written to the command's standard error, or its last few thousand characters: a server may write without
     * end. The end of it goes into the [GitException], without control characters.
     */
    val error: String,
) {
    override fun toString(): String = "GitSshEnd($status, $error)"
}
