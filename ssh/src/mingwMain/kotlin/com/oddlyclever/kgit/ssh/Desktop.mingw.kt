package com.oddlyclever.kgit.ssh

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.minusAssign
import kotlin.concurrent.atomics.plusAssign
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CancelIoEx
import platform.windows.CloseHandle
import platform.windows.CreatePipe
import platform.windows.CreateProcessW
import platform.windows.DeleteProcThreadAttributeList
import platform.windows.EXTENDED_STARTUPINFO_PRESENT
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetExitCodeProcess
import platform.windows.GetFileAttributesW
import platform.windows.GetLastError
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.HANDLE_FLAG_INHERIT
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.InitializeProcThreadAttributeList
import platform.windows.LPPROC_THREAD_ATTRIBUTE_LIST
import platform.windows.PROCESS_INFORMATION
import platform.windows.ReadFile
import platform.windows.SIZE_TVar
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOEXW
import platform.windows.SetHandleInformation
import platform.windows.Sleep
import platform.windows.TRUE
import platform.windows.TerminateProcess
import platform.windows.UpdateProcThreadAttribute
import platform.windows.WCHARVar
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile

internal actual fun desktop(): Desktop = WindowsDesktop

@OptIn(ExperimentalForeignApi::class)
private object WindowsDesktop : Desktop {
    /** `PROC_THREAD_ATTRIBUTE_HANDLE_LIST`, a macro the platform library leaves out: the only handles a program is given. */
    private const val PROC_THREAD_ATTRIBUTE_HANDLE_LIST: ULong = 0x00020002u

    override val isWindows: Boolean get() = true

    override fun variable(name: String): String? = memScoped {
        // The first call says how much room it needs, the end included.
        val size = GetEnvironmentVariableW(name, null, 0u)
        if (size == 0u) return null
        val buffer = allocArray<WCHARVar>(size.toInt())
        if (GetEnvironmentVariableW(name, buffer, size) == 0u) null else buffer.toKString()
    }

    override fun isProgram(path: String): Boolean = GetFileAttributesW(path).let {
        it != INVALID_FILE_ATTRIBUTES && it and FILE_ATTRIBUTE_DIRECTORY.toUInt() == 0u
    }

    override fun start(program: String, arguments: List<String>, variables: Map<String, String>): Child = memScoped {
        val open = mutableListOf<HANDLE?>()
        fun failed(call: String): Nothing {
            val reason = GetLastError()
            open.forEach { CloseHandle(it) }
            throw NotStarted("$call failed with Windows error $reason")
        }

        fun pipe(): Pair<HANDLE?, HANDLE?> {
            val read = alloc<HANDLEVar>()
            val write = alloc<HANDLEVar>()
            if (CreatePipe(read.ptr, write.ptr, null, 64u * 1024u) == 0) failed("CreatePipe")
            open += read.value
            open += write.value
            return read.value to write.value
        }
        val (itsInput, input) = pipe()
        val (output, itsOutput) = pipe()
        val (error, itsError) = pipe()
        val its = listOf(itsInput, itsOutput, itsError)
        for (handle in its) if (SetHandleInformation(handle, HANDLE_FLAG_INHERIT.convert(), HANDLE_FLAG_INHERIT.convert()) == 0) failed("SetHandleInformation")

        val size = alloc<SIZE_TVar>()
        InitializeProcThreadAttributeList(null, 1u, 0u, size.ptr)
        val attributes: LPPROC_THREAD_ATTRIBUTE_LIST = allocArray<ByteVar>(size.value.toLong()).reinterpret()
        if (InitializeProcThreadAttributeList(attributes, 1u, 0u, size.ptr) == 0) failed("InitializeProcThreadAttributeList")
        val info = alloc<PROCESS_INFORMATION>()
        try {
            // Only these three, or it would also hold whatever else this process lets others inherit.
            val inherited = allocArray<HANDLEVar>(its.size)
            its.forEachIndexed { index, handle -> inherited[index] = handle }
            val listed = UpdateProcThreadAttribute(
                attributes, 0u, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, inherited, (sizeOf<HANDLEVar>() * its.size).convert(), null, null,
            )
            if (listed == 0) failed("UpdateProcThreadAttribute")
            val startup = alloc<STARTUPINFOEXW>()
            startup.StartupInfo.cb = sizeOf<STARTUPINFOEXW>().convert()
            startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES.convert()
            startup.StartupInfo.hStdInput = itsInput
            startup.StartupInfo.hStdOutput = itsOutput
            startup.StartupInfo.hStdError = itsError
            startup.lpAttributeList = attributes
            val started = CreateProcessW(
                program,
                // Written to by CreateProcessW, so a buffer of its own.
                windowsCommandLine(listOf(program) + arguments).wcstr.getPointer(this),
                null, null, TRUE,
                // No window: an application without a console would otherwise show one while ssh runs.
                (EXTENDED_STARTUPINFO_PRESENT or CREATE_UNICODE_ENVIRONMENT or CREATE_NO_WINDOW).convert(),
                environment(variables).wcstr.getPointer(this), null, startup.StartupInfo.ptr, info.ptr,
            )
            if (started == 0) failed("CreateProcessW")
        } finally {
            DeleteProcThreadAttributeList(attributes)
        }
        CloseHandle(info.hThread)
        its.forEach { CloseHandle(it) }
        WindowsChild(info.hProcess, input, output, error)
    }

    /** This process's environment with [variables] set, as CreateProcessW takes one: sorted, each ended by a null. */
    private fun MemScope.environment(variables: Map<String, String>): String {
        val all = mutableListOf<String>()
        val block = GetEnvironmentStringsW() ?: throw NotStarted("the environment could not be read")
        var at = 0
        while (block[at] != 0.toUShort()) {
            val entry = (block + at)!!.toKString()
            all += entry
            at += entry.length + 1
        }
        FreeEnvironmentStringsW(block)
        // Windows keeps entries of its own whose name begins with an equals sign.
        fun name(entry: String) = entry.take(1) + entry.drop(1).substringBefore('=')
        val kept = all.filterNot { entry -> isLeftByWindowsSsh(name(entry)) || variables.keys.any { it.equals(name(entry), ignoreCase = true) } }
        return (kept + variables.map { "${it.key}=${it.value}" }).sortedBy { name(it).uppercase() }.joinToString("") { "$it\u0000" }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class WindowsChild(private val process: HANDLE?, private val input: HANDLE?, private val output: HANDLE?, private val error: HANDLE?) : Child {
    @Volatile
    private var stopped = false
    private val waiting = AtomicInt(0)
    private var inputOpen = true

    override fun output(into: ByteArray): Int = read(output, into)

    override fun error(into: ByteArray): Int = read(error, into)

    private fun read(handle: HANDLE?, into: ByteArray): Int = counted {
        memScoped {
            val count = alloc<UIntVar>()
            while (!stopped) {
                // It fails once nothing holds the other end, which is the end, and when [stop] has it return.
                if (into.usePinned { ReadFile(handle, it.addressOf(0), into.size.convert(), count.ptr, null) } == 0) return@counted -1
                // A write of nothing is not the end.
                if (count.value > 0u) return@counted count.value.toInt()
            }
            -1
        }
    }

    override fun input(bytes: ByteArray, from: Int): Int = counted {
        memScoped {
            val count = alloc<UIntVar>()
            if (stopped || bytes.usePinned { WriteFile(input, it.addressOf(from), (bytes.size - from).convert(), count.ptr, null) } == 0) throw Gone()
            count.value.toInt()
        }
    }

    private inline fun <T> counted(call: () -> T): T {
        waiting += 1
        try {
            return call()
        } finally {
            waiting -= 1
        }
    }

    override fun closeInput() {
        if (inputOpen) CloseHandle(input)
        inputOpen = false
    }

    override fun exit(): Exit? = memScoped {
        // Asked of the handle, since 259 is both "still running" and a status a program may end with.
        if (WaitForSingleObject(process, 0u) != 0u) return null
        val status = alloc<UIntVar>()
        Exit(if (GetExitCodeProcess(process, status.ptr) != 0) status.value.toInt() else null)
    }

    /** Windows has no way to ask a program with no window, so both end it. */
    override fun end(now: Boolean) {
        TerminateProcess(process, 1u)
    }

    override fun stop() {
        stopped = true
        // Again until none is left: one may have been about to wait.
        while (waiting.load() > 0) {
            CancelIoEx(output, null)
            CancelIoEx(error, null)
            if (inputOpen) CancelIoEx(input, null)
            Sleep(1u)
        }
    }

    override fun release() {
        closeInput()
        CloseHandle(output)
        CloseHandle(error)
        CloseHandle(process)
    }
}
