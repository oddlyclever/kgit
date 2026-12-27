package com.oddlyclever.kgit

/** What kind of thing went wrong, in terms an application can act on. Each [GitException] has one. */
enum class GitFailure {
    /** There is no git repository at the path, or around it. */
    NotARepository,

    /**
     * The repository or the server uses something kgit does not, which the message names: another git can still read
     * the repository. Also an address kgit does not connect to, such as plain HTTP to another machine,
     * or SSH when [GitNetwork.ssh] was not given.
     */
    Unsupported,

    /** There is no such object, reference, file or remote in the repository, or no such branch on the server. */
    NotFound,

    /** The abbreviated object id fits more than one object. A longer one is needed. */
    Ambiguous,

    /** The repository's data, or what the server sent, is corrupt, cut short, or made to mislead. */
    Damaged,

    /** Something is larger, more or nested deeper than the repository was opened to accept, or a server's answer; see [GitLimits]. */
    TooLarge,

    /** The files could not be read or written: a permission, a full or disconnected drive, or a file that went away meanwhile. */
    Storage,

    /**
     * The server could not be reached, or the connection failed partway: no network, a name that does not resolve, a
     * timeout, or, in a browser, a request the browser refused. Also an object a partial clone needs to fetch when the
     * repository was opened without a [GitNetwork]. Trying again later may work.
     */
    Network,

    /**
     * The server answered, and refused: no such repository, no access, or an error of its own, which the message gives.
     * Also something git itself refuses unless forced, such as staging a file that is ignored.
     */
    Refused,

    /** The server asked for credentials and none were given, or it refused those given. */
    Credentials,

    /**
     * Doing it would lose work that is not committed: a change in the working tree or the index, or a file git does not
     * track, in the way. The message names the paths. Commit, stage or move them first, or ask for them to be discarded.
     */
    Conflict,
}

/**
 * The one exception kgit throws for anything that goes wrong with a repository or a server.
 *
 * @property failure what went wrong, to decide what to do about it. The message is for a log or a developer, and may name
 *   paths and references of the repository and the server's address, never the contents of its files or any
 *   credentials.
 */
class GitException(val failure: GitFailure, message: String, cause: Throwable? = null) : Exception(message, cause)

internal fun damaged(message: String, cause: Throwable? = null): Nothing = throw GitException(GitFailure.Damaged, message, cause)

internal fun notFound(message: String): Nothing = throw GitException(GitFailure.NotFound, message)

internal fun unsupported(message: String): Nothing = throw GitException(GitFailure.Unsupported, message)

internal fun tooLarge(message: String): Nothing = throw GitException(GitFailure.TooLarge, message)

internal fun refused(message: String): Nothing = throw GitException(GitFailure.Refused, message)

internal fun conflict(message: String): Nothing = throw GitException(GitFailure.Conflict, message)

internal fun unreachable(message: String, cause: Throwable? = null): Nothing = throw GitException(GitFailure.Network, message, cause)
