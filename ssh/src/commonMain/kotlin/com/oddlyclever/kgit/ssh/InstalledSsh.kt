package com.oddlyclever.kgit.ssh

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.GitSsh
import com.oddlyclever.kgit.GitSshConnection
import com.oddlyclever.kgit.GitSshRequest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withContext

/**
 * Connects kgit to SSH servers by starting the `ssh` program already installed, as git does, so the person's own keys,
 * agent, hardware keys, `~/.ssh/config` and known hosts are used, and an application holds none of them.
 *
 * ```kotlin
 * val network = GitNetwork(httpClient, ssh = InstalledSsh())
 * val repository = Repository.clone("git@example.com:acme/notes.git", "/home/someone/notes", network)
 * ```
 *
 * It never waits for a person: `ssh` is told to ask nothing. A key with a passphrase works only when an agent holds it, a
 * password never does, and a host the person has not connected to before is an error rather than a question. An agent
 * may still ask something of its own, such as a touch or a confirmation, and `ssh` waits for that.
 *
 * `ssh` checks the server's host key, by the person's own settings, and nothing here turns that off.
 *
 * What goes wrong reaches the application as a [GitException]. Where `ssh` itself could not connect for one of the
 * reasons an application can act on, its cause is an [SshException] that says which.
 */
class InstalledSsh internal constructor(
    private val program: String?,
    /** Given to the program before anything else. Tests name a configuration of their own with it. */
    private val before: List<String>,
    private val desktop: Desktop,
) : GitSsh {
    /**
     * @param program the absolute path of the `ssh` to start: OpenSSH's, or one that takes the same options. When null,
     *   the first `ssh` in a folder of the `PATH` that is given in full is used, then, on Windows, the one that comes with
     *   the system. A batch file is refused, since it runs in a shell. What a repository's
     *   configuration names, `core.sshCommand`, is never used, nor are `GIT_SSH` and `GIT_SSH_COMMAND`.
     */
    constructor(program: String? = null) : this(program, emptyList(), desktop())

    /**
     * Starts `ssh` for [request]. It is started directly, never through a shell, and with no terminal. Whether it
     * reaches the server is known only once the connection is read from.
     *
     * @throws GitException [GitFailure.Unsupported] when there is no `ssh` to start, and [GitFailure.Refused] for a
     *   request it could take for an option.
     */
    override suspend fun connect(request: GitSshRequest): GitSshConnection {
        val arguments = before + arguments(request, desktop.isWindows)
        var started: ProgramConnection? = null
        try {
            withContext(blocking) {
                val path = find(program, desktop)
                val child = try {
                    desktop.start(path, arguments, request.environment)
                } catch (e: NotStarted) {
                    throw noProgram("$path could not be started: ${e.message}", e)
                }
                started = ProgramConnection(child, request.host)
            }
            return started!!
        } catch (e: CancellationException) {
            // Started, and the caller went away before it could be given.
            started?.close()
            throw e
        }
    }
}

/** What stopped `ssh` from connecting, where an application can do something about it: the cause of the [GitException] thrown. */
class SshException internal constructor(
    /** What to act on. */
    val problem: SshProblem,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** What an application, or the person using it, can put right. */
enum class SshProblem {
    /** There is no `ssh` to start, or it could not be started. The failure is [GitFailure.Unsupported]. */
    NoProgram,

    /**
     * The person's `ssh` does not know the server's host key yet. The failure is [GitFailure.Refused]. They can connect
     * to the host once with `ssh` in a terminal, check the key it shows, and accept it.
     */
    UnknownHost,

    /**
     * The server's host key is not the one the person's `ssh` knows, or has been revoked: another server may be in its
     * place. The failure is [GitFailure.Refused]. Do not offer to go on: the person must find out why it changed.
     */
    ChangedHostKey,

    /**
     * The server accepted no key `ssh` could use without asking. The failure is [GitFailure.Credentials]. Either the
     * server does not know the person's keys, or the key has a passphrase and no agent holds it.
     */
    RefusedKey,
}

internal fun noProgram(message: String, cause: Throwable? = null): GitException =
    GitException(GitFailure.Unsupported, message, SshException(SshProblem.NoProgram, message, cause))

/** The program to start: the one [named], or the first `ssh` on the `PATH`. */
internal fun find(named: String?, desktop: Desktop): String {
    val windows = desktop.isWindows
    if (named != null) {
        // Relative, it would be looked for in whatever folder the application is in, which may be a repository's.
        if (!isAbsolute(named, windows)) throw noProgram("The ssh to start must be given by its full path, not as $named")
        if (windows && (named.endsWith(".bat", ignoreCase = true) || named.endsWith(".cmd", ignoreCase = true))) {
            throw noProgram("$named is a batch file, which runs in a shell; give the program itself")
        }
        if (!desktop.isProgram(named)) throw noProgram("There is no program at $named")
        return named
    }
    val folders = (desktop.variable("PATH") ?: if (windows) "" else "/usr/bin:/bin").split(if (windows) ';' else ':')
        .map { it.trim('"') }.filter { isAbsolute(it, windows) }
        .plus(if (windows) listOfNotNull(desktop.variable("SystemRoot")?.let { "$it\\System32\\OpenSSH" }) else emptyList())
    return folders.asSequence().map { if (windows) "${it.trimEnd('\\', '/')}\\ssh.exe" else "${it.trimEnd('/')}/ssh" }.firstOrNull(desktop::isProgram)
        ?: throw noProgram("There is no ssh program on this computer's PATH, and connecting over SSH needs one: install OpenSSH")
}

private fun isAbsolute(path: String, windows: Boolean): Boolean =
    if (windows) path.length > 2 && path[1] == ':' && path[2] in "\\/" || path.startsWith("\\\\") else path.startsWith('/')

/** What `ssh` is given for [request], each argument apart: every option first, then the host, then the command. */
internal fun arguments(request: GitSshRequest, windows: Boolean): List<String> {
    fun refuse(what: String): Nothing = throw GitException(GitFailure.Refused, "ssh was not started: $what")
    val texts = listOfNotNull(request.host, request.user, request.command) + request.environment.flatMap { listOf(it.key, it.value) }
    // kgit gives none of these; a request from elsewhere might.
    if (texts.any { '\u0000' in it }) refuse("the request has a null character")
    if (listOfNotNull(request.host, request.user, request.command).any { it.isEmpty() || it.startsWith('-') }) refuse("the host, user or command is empty or could be taken for an option")
    if (request.environment.keys.any { name -> name.isEmpty() || !name.all { it == '_' || it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' } }) refuse("the environment has a name that is not one")
    // On Windows a program is given one line, and splits it by rules a quote inside an argument can escape.
    if (windows && texts.any { '"' in it }) refuse("the repository's path has a double quote, which cannot be passed safely on Windows")
    return buildList {
        // Asks nothing: no passphrase, no password, and no question about a host that is not known.
        add("-o"); add("BatchMode=yes")
        // No terminal at the server either, whatever the settings say: it would change the bytes.
        add("-T")
        for (name in request.environment.keys) {
            add("-o"); add("SendEnv=$name")
        }
        request.port?.let { add("-p"); add(it.toString()) }
        add(request.user?.let { "$it@${request.host}" } ?: request.host)
        add(request.command)
    }
}
