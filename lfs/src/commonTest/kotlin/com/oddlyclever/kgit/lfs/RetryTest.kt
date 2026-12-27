package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.GitException
import com.oddlyclever.kgit.GitFailure
import com.oddlyclever.kgit.Head
import com.oddlyclever.kgit.MemoryStorage
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/** Trying again, and going on from where a download broke off. */
class RetryTest {
    private val problems = ArrayList<LfsProblem>()
    private val progress = ArrayList<LfsProgress>()
    private val one = Random(1).nextBytes(400_000)
    private val oid = pointerTo(one).oid
    private val short = oid.take(8)

    /** A repository whose files are pointers in the working tree, with none of them on the device. */
    private suspend fun work(host: Host, files: Map<String, ByteArray> = mapOf("one.bin" to one), settings: String = Host.HASTY): Work {
        val lfs = Lfs(LfsDownload.WhenAsked, problems::add, progress::add)
        return Work(MemoryStorage(), "/work", Host.ORIGIN + settings, host.network(), lfs).start().apply {
            val before = (repository.references.head() as Head.Branch).id
            for ((path, bytes) in files) {
                put(path, bytes)
                host.add(bytes)
            }
            repository.index.stage("")
            repository.commits.create("Files", me, me)
            repository.checkout.switchTo("$before")
            for (bytes in files.values) storage.remove("$top/${kept(pointerTo(bytes))}")
            repository.checkout.switchTo("main")
        }
    }

    private suspend fun Work.fetch() = Lfs().fetch(repository, progress = progress::add)

    private suspend fun Work.fetched() {
        val done = fetch()
        assertEquals(emptyList(), done.problems.map { "$it" })
        assertContentEquals(one, read("one.bin"))
        assertEquals(emptyList(), leftovers())
    }

    /** Leaves [bytes] where a download that was stopped leaves them. */
    private suspend fun Work.left(name: String, bytes: ByteArray) {
        storage.makeDirectory("$top/.git/lfs/incomplete")
        put(".git/lfs/incomplete/$name", bytes)
    }

    @Test
    fun a_download_goes_on_from_where_it_broke_off() = runTest {
        val host = Host()
        // More breaks than there are tries, but each brings some of it.
        host.hiccups[oid] = MutableList(5) { null }
        work(host).fetched()
        assertEquals(listOf("all", "200000-", "300000-", "350000-", "375000-", "387500-").map { "$short $it" }, host.ranges.toList())
        // Asked again for the address each time.
        assertEquals(6, host.batches.size)
        assertEquals("1 of 1 files, 400000 of 400000 bytes", progress.last().toString())
        assertTrue(progress.all { it.bytes in 0..400_000 })
    }

    @Test
    fun what_may_pass_is_tried_again() = runTest {
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            val host = Host()
            host.hiccups[oid] = mutableListOf(status, status)
            work(host).fetched()
            assertEquals(3, host.ranges.size, "$status")
        }
        // The batch as well.
        val host = Host()
        var times = 0
        host.batch = {
            if (++times == 2) host.batch = null
            respond("", HttpStatusCode.ServiceUnavailable)
        }
        work(host).fetched()
        assertEquals(2, times)
        // And only so often.
        val never = Host()
        never.hiccups[oid] = MutableList(9) { 503 }
        assertEquals("the server answered 503", work(never).fetch().problems.single().error.message)
        assertEquals(3, never.ranges.size)
    }

    @Test
    fun what_will_not_pass_is_not() = runTest {
        for (status in listOf(400, 403, 404, 410, 501, 507)) {
            val host = Host()
            host.hiccups[oid] = MutableList(9) { status }
            assertEquals("the server answered $status", work(host).fetch().problems.single().error.message)
            assertEquals(1, host.ranges.size, "$status")
        }
        // Contents that are not the file's.
        val wrong = Host()
        wrong.instead[oid] = { respond(ByteArray(one.size)) }
        work(wrong).run {
            assertEquals(GitFailure.Damaged, fetch().problems.single().error.failure)
            assertEquals(emptyList(), leftovers())
        }
        assertEquals(1, wrong.ranges.size)
        // No connection to begin with, though a try would wait ten seconds at the end.
        val none = Host().apply { authorization = null }
        none.batch = { throw IllegalStateException("no route") }
        val taken = measureTime { assertEquals(GitFailure.Network, assertFailsWith<GitException> { work(none, settings = "").fetch() }.failure) }
        assertEquals(1, none.seen.count { it.endsWith("batch") })
        assertTrue(taken < 5.seconds, "$taken")
    }

    @Test
    fun it_waits_as_long_as_it_is_told() = runTest {
        suspend fun taken(settings: String, after: String?): Pair<Duration, Int> {
            val host = Host()
            var times = 0
            host.instead[oid] = {
                if (++times == 2) host.instead.clear()
                respond("", HttpStatusCode.TooManyRequests, if (after != null) headersOf(HttpHeaders.RetryAfter, after) else headersOf())
            }
            return work(host, settings = settings).run { measureTime { fetch() } to host.ranges.size }
        }
        // By itself a quarter of a second, and then half.
        taken("", null).let { (time, tries) -> assertTrue(tries == 3 && time in 700.milliseconds..5.seconds, "$time, $tries") }
        taken(Host.HASTY, "1").let { (time, tries) -> assertTrue(tries == 3 && time in 1900.milliseconds..8.seconds, "$time, $tries") }
        taken(Host.HASTY, "3600").let { (time, tries) -> assertTrue(tries == 1 && time < 5.seconds, "$time, $tries") }
    }

    @Test
    fun what_a_stopped_download_left_is_gone_on_from() = runTest {
        val host = Host()
        work(host).run {
            // git-lfs's, kgit's, and one too large to be any of it: the most there is.
            left("$oid.part", one.copyOf(1000))
            left("$oid-12ab.part", one.copyOf(150_000))
            left("$oid-34cd.part", one + 1)
            fetched()
        }
        assertEquals(listOf("$short 150000-"), host.ranges.toList())
        assertEquals(400_000, progress.last().bytes)

        // All of it was here.
        val all = Host()
        work(all).run {
            left("$oid-12ab.part", one)
            fetched()
        }
        assertEquals(emptyList(), all.ranges.toList())
    }

    @Test
    fun a_cancelled_download_is_gone_on_from() = runTest {
        val host = Host()
        val gate = Host.Gate()
        host.instead[oid] = {
            val channel = ByteChannel()
            channel.writeFully(one, 0, 100_000)
            channel.flush()
            respond(channel)
        }
        work(host).run {
            val lfs = Lfs(onProgress = { if (it.bytes >= 100_000) gate.reached.complete(Unit) })
            val fetching = async { lfs.fetch(repository) }
            gate.reached.await()
            fetching.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { fetching.await() }
            assertEquals(1, leftovers().size)
            host.instead.clear()
            fetched()
        }
        assertEquals(listOf("$short all", "$short 100000-"), host.ranges.toList())
    }

    @Test
    fun a_server_that_will_not_send_the_rest() = runTest {
        val half = one.copyOf(200_000)
        // Sends it all.
        val whole = Host()
        whole.instead[oid] = { respond(one) }
        work(whole).run {
            left("$oid.part", half)
            fetched()
        }
        assertEquals(listOf("$short 200000-"), whole.ranges.toList())
        // Refuses, or sends another part than was asked for.
        for (answer in listOf(HttpStatusCode.RequestedRangeNotSatisfiable, HttpStatusCode.PartialContent)) {
            val host = Host()
            host.instead[oid] = {
                host.instead.clear()
                respond(one.copyOfRange(100, 200), answer, headersOf(HttpHeaders.ContentRange, "bytes 100-199/400000"))
            }
            work(host).run {
                left("$oid.part", half)
                fetched()
            }
            assertEquals(listOf("$short 200000-", "$short all"), host.ranges.toList())
        }
    }

    @Test
    fun what_was_kept_is_not_trusted() = runTest {
        for (size in listOf(200_000, 400_000)) {
            val host = Host()
            work(host).run {
                left("$oid.part", one.copyOf(size).also { it[77]++ })
                fetched()
            }
            assertEquals("$short all", host.ranges.last())
        }
    }

    @Test
    fun an_address_past_its_time_is_asked_for_again() = runTest {
        val host = Host()
        host.lasts = 1
        val files = (0 until 8).associate { "$it.bin" to Random(it).nextBytes(100) }
        work(host, files).run {
            // The first four take longer than the others' addresses last.
            for (bytes in files.values) host.instead[pointerTo(bytes).oid] = {
                withContext(Dispatchers.Default) { delay(700) }
                respond(bytes)
            }
            assertEquals(8, fetch().files.size)
        }
        assertEquals(listOf(8, 4), host.batches.map { it.size })
        assertEquals(8, host.ranges.size)
    }

    @Test
    fun a_connection_lost_for_good_is_given_up_on() = runTest {
        val host = Host()
        val files = (0 until 250).associate { "$it.bin" to Random(it).nextBytes(100) }
        work(host, files).run {
            // They go in order of path.
            for ((_, bytes) in files.entries.sortedBy { it.key }.drop(10)) host.instead[pointerTo(bytes).oid] = { throw IllegalStateException("gone") }
            val done = fetch()
            assertEquals(10, done.files.size)
            assertEquals(240, done.problems.size)
            assertTrue(done.problems.all { it.error.failure == GitFailure.Network })
        }
        // Not one for each file, let alone three.
        assertTrue(host.ranges.size < 60, "${host.ranges.size}")
    }

    @Test
    fun several_that_never_come_hold_up_no_other() = runTest {
        val host = Host()
        val files = (0 until 20).associate { "${'a' + it}.bin" to Random(it).nextBytes(100) }
        work(host, files).run {
            val first = files.entries.take(8)
            for ((_, bytes) in first) host.hiccups[pointerTo(bytes).oid] = MutableList(99) { 503 }
            val done = fetch()
            assertEquals(first.map { it.key }, done.problems.map { it.path }.sorted())
            assertEquals(12, done.files.size)
        }
    }

    @Test
    fun one_file_that_never_comes_holds_up_no_other() = runTest {
        val host = Host()
        val files = (0 until 150).associate { "$it.bin" to Random(it).nextBytes(100) }
        work(host, files).run {
            host.instead[pointerTo(files.getValue("3.bin")).oid] = { throw IllegalStateException("reset") }
            val done = fetch()
            assertEquals(listOf("3.bin"), done.problems.map { it.path })
            assertEquals(149, done.files.size)
        }
    }

    @Test
    fun an_upload_is_tried_again_from_its_start() = runTest {
        val host = Host()
        work(host).run {
            val two = Random(2).nextBytes(300_000)
            put("two.bin", two)
            repository.index.stage("")
            repository.commits.create("Two", me, me)
            host.hiccups[pointerTo(two).oid] = mutableListOf(503, 429)
            progress.clear()
            repository.push()
            assertContentEquals(two, host.files[pointerTo(two).oid])
            assertEquals(3, host.ranges.size)
            assertTrue(host.main != null)
            assertEquals("2 of 2 files, 700000 of 700000 bytes", progress.last().toString())
        }
    }
}
