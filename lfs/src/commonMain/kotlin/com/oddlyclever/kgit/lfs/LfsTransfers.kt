package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A file to be moved, at the first path it was found at and any others. */
internal class Wanted(val pointer: LfsPointer, val paths: List<String>)

/** One entry for each of [files]' contents, which may be at several paths. */
internal fun wanted(files: List<Pair<String, LfsPointer>>): List<Wanted> =
    files.filter { it.second.size > 0 }.groupBy({ it.second }, { it.first }).map { (pointer, paths) -> Wanted(pointer, paths) }

/**
 * Moves files between [store] and [server], a few at a time. What goes wrong with one does not stop the others, and what
 * may pass is tried again, at most [retries] times in a row that bring nothing, with a wait before each that doubles up
 * to [longest].
 */
internal class LfsTransfers(
    private val store: LfsStore,
    private val server: LfsServer,
    private val direction: LfsDirection,
    private val all: List<Wanted>,
    private val retries: Int,
    private val longest: Duration,
    private val progress: ((LfsProgress) -> Unit)?,
) {
    private val lock = Mutex()
    private val total = all.sumOf { it.pointer.size }
    private var files = 0
    private var bytes = 0L

    /** What went wrong, and with which files. */
    val problems = ArrayList<LfsProblem>()

    private val missing = HashSet<LfsPointer>()

    /** Whether [problems] has only files that are on neither this device nor the server. */
    var onlyMissing = true
        private set

    /** Those neither moved nor among [problems]: every one, until [run] has got to them. */
    var left: List<Wanted> = all
        private set

    /** Moves them all. What it throws concerns the server, and not one file. */
    suspend fun run() {
        var tries = 0
        var answered = false
        while (left.isNotEmpty()) {
            val round = Round()
            val some = left.take(LfsServer.MOST_AT_ONCE)
            // Of the server, and so of every file.
            var broken: TryAgain? = null
            try {
                val answers = server.ask(some.map { it.pointer })
                answered = true
                round.move(some, answers)
            } catch (e: TryAgain) {
                broken = e
            } catch (e: GitException) {
                // With no connection to begin with, there is nothing to wait for.
                if (!answered || e.failure != GitFailure.Network) throw e
                broken = TryAgain(e)
            }
            val again = round.again
            if (broken == null) {
                left = left.drop(some.size)
                if (again.isEmpty()) {
                    tries = 0
                    continue
                }
            }
            if (round.advanced) tries = 0
            if (tries == retries) {
                if (broken != null) throw broken.error
                for ((file, why) in again) problem(file, why.error)
                // Nothing went through any more: the files not come to yet would do no better.
                if (round.isHopeless) {
                    for (file in left) problem(file, again.last().second.error)
                    left = emptyList()
                }
                tries = 0
                continue
            }
            left = again.map { it.first } + left
            val usual = minOf(FIRST_WAIT * (1 shl minOf(tries, 16)), longest)
            val wait = if (broken != null) broken.after ?: usual else again.maxOf { it.second.after ?: usual }
            tries++
            delay(wait)
        }
    }

    /** One go at some files. */
    private inner class Round {
        private val failing = ArrayList<Pair<Wanted, TryAgain>>()
        private val untried = ArrayList<Pair<Wanted, TryAgain>>()

        /** Those worth another try, and what went wrong; first those that did not get theirs, for what went wrong with others. */
        val again: List<Pair<Wanted, TryAgain>> get() = untried + failing

        /** Whether anything was moved for good: a file, or more of one than was there before. */
        var advanced = false
            private set
        private var failed = 0

        /** Whether as many as go at once have failed in a row, so that the others would as well. */
        val isHopeless: Boolean get() = failed >= AT_ONCE

        suspend fun move(some: List<Wanted>, answers: LfsServer.Answered) {
            val waiting = ArrayDeque(some)
            coroutineScope {
                repeat(AT_ONCE) {
                    launch {
                        while (true) {
                            val file = lock.withLock { if (isHopeless) null else waiting.removeFirstOrNull() } ?: break
                            attempt(file, answers)
                        }
                    }
                }
            }
            waiting.mapTo(untried) { it to failing.last().second }
        }

        private suspend fun attempt(file: Wanted, answers: LfsServer.Answered) {
            try {
                move(file, answers)
                lock.withLock {
                    failed = 0
                    advanced = true
                }
                moved(0, done = true)
            } catch (e: TryAgain) {
                failed(file, e)
            } catch (e: GitException) {
                if (e.failure == GitFailure.Network) failed(file, TryAgain(e)) else problem(file, e)
            }
        }

        private suspend fun failed(file: Wanted, why: TryAgain) = lock.withLock {
            failed++
            failing += file to why
        }

        private suspend fun move(file: Wanted, answers: LfsServer.Answered) {
            val answer = answers[file.pointer] ?: refused("the server said nothing of it")
            answer.error?.let { refuse(it) }
            when (direction) {
                LfsDirection.Download -> download(file, answers.fresh(answer.actions?.download ?: refused("the server did not say where it is")))
                LfsDirection.Upload -> {
                    // With nothing to do, the server has it already.
                    val action = answer.actions?.upload
                    if (action == null) moved(file.pointer.size) else upload(file, answers.fresh(action))
                    answer.actions?.verify?.let {
                        try {
                            server.verify(it, file.pointer)
                        } catch (e: Exception) {
                            moved(-file.pointer.size)
                            throw e
                        }
                    }
                }
            }
        }

        private suspend fun download(file: Wanted, action: LfsServer.Action) {
            val part = store.begin(file.pointer) { moved(it) }
            try {
                if (part.size < file.pointer.size) server.download(action, part)
                part.finish()
            } catch (e: Throwable) {
                if (part.leave()) lock.withLock { advanced = true }
                throw e
            }
        }

        private suspend fun upload(file: Wanted, action: LfsServer.Action) {
            if (!store.has(file.pointer)) {
                lock.withLock { missing += file.pointer }
                throw GitException(GitFailure.NotFound, "it is on neither this device nor the server")
            }
            store.check(file.pointer)
            var sent = 0L
            try {
                server.upload(action, file.pointer) { write ->
                    // Begun again, it is counted again.
                    if (sent > 0) moved(-sent)
                    sent = 0
                    store.send(file.pointer) { part ->
                        write(part)
                        sent += part.size
                        moved(part.size.toLong())
                    }
                }
            } catch (e: Exception) {
                moved(-sent)
                throw e
            }
        }

        /** [action], unless its time is over: then the server is asked for another. */
        private fun LfsServer.Answered.fresh(action: LfsServer.Action): LfsServer.Action =
            if (isOver(action)) throw TryAgain(GitException(GitFailure.Refused, "the server's address for it ran out"), Duration.ZERO) else action
    }

    private suspend fun problem(file: Wanted, error: GitException) = lock.withLock {
        if (file.pointer !in missing) onlyMissing = false
        file.paths.mapTo(problems) { LfsProblem(it, file.pointer, error) }
    }

    private suspend fun moved(size: Long, done: Boolean = false) = lock.withLock {
        bytes += size
        if (done) files++
        progress?.invoke(LfsProgress(direction, files, all.size, bytes, total))
    }

    private fun refuse(problem: LfsServer.Problem): Nothing {
        val said = LfsServer.shown(problem.message).ifEmpty { "it cannot be had" }
        val failure = if (problem.code == 404 || problem.code == 410) GitFailure.NotFound else GitFailure.Refused
        throw GitException(failure, "the server says: $said")
    }

    private fun refused(why: String): Nothing = throw GitException(GitFailure.Refused, why)

    private companion object {
        /** How many files move at the same time. */
        const val AT_ONCE = 4

        /** The wait before the first other try, which doubles with each. */
        val FIRST_WAIT = 250.milliseconds
    }
}
