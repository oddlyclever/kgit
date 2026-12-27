package com.oddlyclever.kgit.ssh

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.linux.posix_spawn
import platform.linux.posix_spawn_file_actions_adddup2
import platform.linux.posix_spawn_file_actions_destroy
import platform.linux.posix_spawn_file_actions_init
import platform.linux.posix_spawn_file_actions_t
import platform.linux.posix_spawnattr_destroy
import platform.linux.posix_spawnattr_init
import platform.linux.posix_spawnattr_setflags
import platform.linux.posix_spawnattr_setsigdefault
import platform.linux.posix_spawnattr_setsigmask
import platform.linux.posix_spawnattr_t
import platform.posix.AF_UNIX
import platform.posix.EAGAIN
import platform.posix.ECHILD
import platform.posix.EINTR
import platform.posix.F_DUPFD_CLOEXEC
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.MSG_NOSIGNAL
import platform.posix.O_CLOEXEC
import platform.posix.O_NONBLOCK
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.WNOHANG
import platform.posix.X_OK
import platform.posix.__environ
import platform.posix.access
import platform.posix.dlsym
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getenv
import platform.posix.kill
import platform.posix.pid_tVar
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.send
import platform.posix.sigemptyset
import platform.posix.sigfillset
import platform.posix.sigset_t
import platform.posix.socketpair
import platform.posix.stat
import platform.posix.strerror
import platform.posix.waitpid

internal actual fun desktop(): Desktop = PosixDesktop(LinuxCalls)

/** Linux. Kotlin/Native builds against an old glibc, so POSIX_SPAWN_SETSID (2.26) is spelled out, and closing the rest (2.34) is found when it runs. */
@OptIn(ExperimentalForeignApi::class)
private object LinuxCalls : PosixCalls {
    private const val POSIX_SPAWN_SETSIGDEF = 0x04
    private const val POSIX_SPAWN_SETSIGMASK = 0x08
    private const val POSIX_SPAWN_SETSID = 0x80

    override fun variable(name: String): String? = getenv(name)?.toKString()

    override fun isProgram(path: String): Boolean = memScoped {
        val about = alloc<stat>()
        stat(path, about.ptr) == 0 && (about.st_mode.toInt() and S_IFMT) == S_IFREG && access(path, X_OK) == 0
    }

    override fun environment(): List<String> = buildList {
        val all = __environ ?: return@buildList
        var index = 0
        while (true) add((all[index++] ?: break).toKString())
    }

    override fun spawn(program: String, arguments: List<String>, environment: List<String>): PosixStreams = memScoped {
        val open = mutableListOf<Int>()
        fun failed(reason: Int): Nothing {
            open.forEach { platform.posix.close(it) }
            throw NotStarted(strerror(reason)?.toKString() ?: "error $reason")
        }

        // Both ends, kept from other programs this process starts, and numbered above the three a program is given.
        fun pair(make: (CPointer<IntVar>) -> Int): Pair<Int, Int> {
            val made = allocArray<IntVar>(2)
            if (make(made) != 0) failed(errno)
            val ends = listOf(made[0], made[1])
            val kept = ends.map { fcntl(it, F_DUPFD_CLOEXEC, 3) }
            val reason = errno
            ends.forEach { platform.posix.close(it) }
            open += kept.filter { it >= 0 }
            if (kept.any { it < 0 }) failed(reason)
            return kept[0] to kept[1]
        }
        // A socket and not a pipe for its input: writing to a pipe nothing reads raises a signal that ends this process.
        val (input, itsInput) = pair { socketpair(AF_UNIX, SOCK_STREAM or SOCK_CLOEXEC, 0, it) }
        val (output, itsOutput) = pair(::pipe)
        val (error, itsError) = pair(::pipe)
        fcntl(input, F_SETFL, fcntl(input, F_GETFL) or O_NONBLOCK)
        val actions = alloc<posix_spawn_file_actions_t>()
        val attributes = alloc<posix_spawnattr_t>()
        posix_spawn_file_actions_init(actions.ptr)
        posix_spawnattr_init(attributes.ptr)
        try {
            posix_spawn_file_actions_adddup2(actions.ptr, itsInput, 0)
            posix_spawn_file_actions_adddup2(actions.ptr, itsOutput, 1)
            posix_spawn_file_actions_adddup2(actions.ptr, itsError, 2)
            // What this process has open that is not kept from other programs, where glibc can close it.
            val _ = dlsym(null, "posix_spawn_file_actions_addclosefrom_np")?.reinterpret<CFunction<(CPointer<posix_spawn_file_actions_t>?, Int) -> Int>>()?.invoke(actions.ptr, 3)
            val signals = alloc<sigset_t>()
            sigfillset(signals.ptr)
            posix_spawnattr_setsigdefault(attributes.ptr, signals.ptr)
            sigemptyset(signals.ptr)
            posix_spawnattr_setsigmask(attributes.ptr, signals.ptr)
            posix_spawnattr_setflags(attributes.ptr, (POSIX_SPAWN_SETSID or POSIX_SPAWN_SETSIGDEF or POSIX_SPAWN_SETSIGMASK).convert())
            fun strings(of: List<String>) = allocArray<CPointerVar<ByteVar>>(of.size + 1).also { array ->
                of.forEachIndexed { index, text -> array[index] = text.cstr.getPointer(this) }
                array[of.size] = null
            }
            val pid = alloc<pid_tVar>()
            val result = posix_spawn(pid.ptr, program, actions.ptr, attributes.ptr, strings(listOf(program) + arguments), strings(environment))
            if (result != 0) failed(result)
            for (its in listOf(itsInput, itsOutput, itsError)) platform.posix.close(its)
            PosixStreams(pid.value, input, output, error)
        } finally {
            posix_spawn_file_actions_destroy(actions.ptr)
            posix_spawnattr_destroy(attributes.ptr)
        }
    }

    /** pipe2, which glibc has had since 2.9 but its headers give only when asked: kept from other programs from the first. */
    private fun pipe(ends: CPointer<IntVar>): Int {
        val call = dlsym(null, "pipe2") ?: return platform.posix.pipe(ends)
        return call.reinterpret<CFunction<(CPointer<IntVar>?, Int) -> Int>>()(ends, O_CLOEXEC)
    }

    override fun ready(fd: Int, writing: Boolean, millis: Int): Boolean = memScoped {
        val wanted = alloc<pollfd>()
        wanted.fd = fd
        wanted.events = (if (writing) POLLOUT else POLLIN).convert()
        wanted.revents = 0
        // Ready, closed at the other end or in error: in each case the call that follows says which.
        poll(wanted.ptr, 1u, millis) > 0
    }

    override fun read(fd: Int, into: ByteArray): Int {
        val count = into.usePinned { platform.posix.read(fd, it.addressOf(0), into.size.convert()) }
        return if (count >= 0) count.toInt() else if (errno == EINTR || errno == EAGAIN) PosixCalls.AGAIN else 0
    }

    override fun write(fd: Int, bytes: ByteArray, from: Int): Int {
        val count = bytes.usePinned { send(fd, it.addressOf(from), (bytes.size - from).convert(), MSG_NOSIGNAL) }
        return if (count >= 0) count.toInt() else if (errno == EINTR || errno == EAGAIN) PosixCalls.AGAIN else -1
    }

    override fun close(fd: Int) {
        platform.posix.close(fd)
    }

    override fun signal(pid: Int, signal: Int) {
        kill(pid, signal)
    }

    override fun exit(pid: Int): Exit? = memScoped {
        val status = alloc<IntVar>()
        when (waitpid(pid, status.ptr, WNOHANG)) {
            pid -> exitOf(status.value)
            0 -> null
            // Reaped by something else in this process, or not kept because it ignores its children: how it ended is lost.
            else -> if (errno == ECHILD) Exit(null) else null
        }
    }
}
