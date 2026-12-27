package com.oddlyclever.kgit.ssh

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** One for all the tests, stopped as the JVM ends. Not on Windows, whose sshd is a service: there it is given. */
private val started: TestServer? by lazy {
    if (desktop().isWindows) return@lazy null
    val folder = Files.createTempDirectory("kgit").toRealPath().toFile()
    // Two ports in a row that nothing is using.
    val port = generateSequence { ServerSocket(0).use { it.localPort } }.first { it < 65_000 && runCatching { ServerSocket(it + 1).close() }.isSuccess }
    val process = ProcessBuilder("sh", "fixtures/server.sh", "serve", folder.path, port.toString()).redirectErrorStream(true).start()
    val said = process.inputStream.bufferedReader()
    val lines = generateSequence { said.readLine() }.takeWhile { it != "ready" }.toList()
    check(process.isAlive) { "The test server did not start:\n${lines.joinToString("\n")}" }
    Runtime.getRuntime().addShutdownHook(Thread {
        // It stops when its input closes.
        process.outputStream.close()
        process.waitFor(10, TimeUnit.SECONDS)
        folder.deleteRecursively()
    })
    TestServer(File(folder, "config").path, File(folder, "repositories").path)
}

internal actual fun testServer(): TestServer? = testServerGiven() ?: started
