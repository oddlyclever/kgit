package com.oddlyclever.kgit

import com.oddlyclever.kgit.fixtures.Handmade
import com.oddlyclever.kgit.fixtures.Handmade.putFile
import com.oddlyclever.kgit.fixtures.Handmade.putObject
import com.oddlyclever.kgit.fixtures.Handmade.putPack
import com.oddlyclever.kgit.fixtures.detached
import com.oddlyclever.kgit.fixtures.everyday
import com.oddlyclever.kgit.fixtures.packed
import com.oddlyclever.kgit.fixtures.packedOld
import com.oddlyclever.kgit.fixtures.unborn
import com.oddlyclever.kgit.internal.Shattered
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/** Repositories that are broken, or were made to break whoever opens them. Each ends in kgit's own error. */
class HostileTest {
    private val plenty = 2.minutes

    private suspend fun failure(storage: MemoryStorage, id: ObjectId, limits: GitLimits = GitLimits()): GitFailure =
        assertFailsWith<GitException> { Repository.open("/", storage, limits).objects.read(id) }.failure

    private fun blob(size: Int) = ByteArray(size) { (it * 7).toByte() }

    @Test
    fun handmade_objects_are_read_when_they_are_right() = runTest {
        val storage = unborn.inMemory()
        for (size in listOf(0, 1, 100, 32 * 1024, 65_535, 65_536, 200_000)) {
            val id = storage.putObject("blob", blob(size))
            assertContentEquals(blob(size), (Repository.open("/", storage).objects.read(id) as Blob).bytes)
        }
        val entries = listOf(10, 70_000, 33, 100_000).map { Handmade.whole(blob(it)) }
        val other = unborn.inMemory()
        other.putPack(entries)
        for (entry in entries) assertEquals(entry.size, (Repository.open("/", other).objects.read(entry.id) as Blob).bytes.size.toLong())
    }

    @Test
    fun a_loose_object_cut_short_anywhere() = runTest(timeout = plenty) {
        val (name, whole) = everyday.files.first { (path, bytes) -> "/objects/" in path && bytes != null && bytes.size in 100..200 }
        val id = ObjectId.parse(name.substringAfter("objects/").replace("/", ""))
        for (length in whole!!.indices) {
            val storage = unborn.inMemory()
            storage.putFile(id, whole.copyOf(length))
            assertEquals(GitFailure.Damaged, failure(storage, id), "$length of ${whole.size} bytes")
        }
    }

    /** Changes bytes of one file at random, and reads everything: each answer is right or is an error. */
    private suspend fun changed(fixture: com.oddlyclever.kgit.fixtures.Fixture, suffix: String, rounds: Int) {
        val random = Random(20261214)
        val ids = everyday.answer("objects").lines().map { ObjectId.parse(it.substringBefore(' ')) }
        val (path, bytes) = fixture.files.first { it.first.endsWith(suffix) }
        var refused = 0
        repeat(rounds) { round ->
            val storage = fixture.inMemory()
            val broken = bytes!!.copyOf(if (round % 5 == 0) random.nextInt(bytes.size) else bytes.size)
            if (broken.isNotEmpty()) repeat(random.nextInt(1, 6)) { broken[random.nextInt(broken.size)] = random.nextInt().toByte() }
            storage.put(path, broken)
            val repository = Repository.open("/", storage, GitLimits(maxObjectBytes = 1 shl 20))
            for (id in ids) {
                // Whatever is returned was checked against its id; anything thrown that is not kgit's fails the test.
                try {
                    repository.objects.read(id)
                } catch (_: GitException) {
                    refused++
                }
            }
        }
        assertTrue(refused > 0, "nothing was refused")
    }

    @Test
    fun a_pack_with_bytes_changed() = runTest(timeout = plenty) { changed(packed, ".pack", 60) }

    @Test
    fun a_pack_with_reference_deltas_and_bytes_changed() = runTest(timeout = plenty) { changed(packedOld, ".pack", 60) }

    @Test
    fun an_index_with_bytes_changed() = runTest(timeout = plenty) { changed(packed, ".idx", 60) }

    @Test
    fun an_old_index_with_bytes_changed() = runTest(timeout = plenty) { changed(packedOld, ".idx", 60) }

    @Test
    fun one_object_stored_as_another() = runTest {
        val storage = unborn.inMemory()
        val id = Handmade.id("blob", blob(5))
        storage.putFile(id, Handmade.zlib("blob 6\u0000".encodeToByteArray() + blob(6)))
        assertEquals(GitFailure.Damaged, failure(storage, id))
        storage.putFile(id, Handmade.zlib("tree 5\u0000".encodeToByteArray() + blob(5)))
        assertEquals(GitFailure.Damaged, failure(storage, id))
    }

    @Test
    fun what_does_not_begin_as_an_object() = runTest {
        val storage = unborn.inMemory()
        val id = Handmade.id("blob", blob(5))
        for (start in listOf("", "blob", "blob 5", "blob  5\u0000", "blob -5\u0000", "blob +5\u0000", "blob 5 \u0000", "blob five\u0000", "thing 5\u0000", "blob 99999999999999999999\u0000", "blob 4\u0000", "blob 6\u0000")) {
            storage.putFile(id, Handmade.zlib(start.encodeToByteArray() + blob(5)))
            assertEquals(GitFailure.Damaged, failure(storage, id), "\"$start\"")
        }
        for (file in listOf(ByteArray(0), ByteArray(100), blob(100))) {
            storage.putFile(id, file)
            assertEquals(GitFailure.Damaged, failure(storage, id))
        }
    }

    @Test
    fun sizes_are_limited_before_they_are_believed() = runTest {
        val storage = unborn.inMemory()
        val id = Handmade.id("blob", blob(5))
        // More than the limit is refused for what it says; less is believed only as far as it is filled.
        storage.putFile(id, Handmade.zlib("blob 2000000000\u0000".encodeToByteArray()))
        assertEquals(GitFailure.TooLarge, failure(storage, id))
        storage.putFile(id, Handmade.zlib("blob 2000000000\u0000".encodeToByteArray()))
        assertEquals(GitFailure.Damaged, failure(storage, id, GitLimits(maxObjectBytes = 2_000_000_001)))

        for (fixture in listOf(everyday, packed)) {
            val repository = Repository.open("/", fixture.inMemory(), GitLimits(maxObjectBytes = 39_999))
            val main = repository.resolve("main")
            // 40,000 zeros, which are a few dozen bytes compressed.
            assertEquals(GitFailure.TooLarge, assertFailsWith<GitException> { repository.files.read(main, "docs/zeros.bin") }.failure)
            assertTrue(repository.files.read(main, "docs/guide.txt").bytes.isNotEmpty())
        }
        val packs = unborn.inMemory()
        packs.putPack(listOf(Handmade.Entry(3, 2_000_000_000, ByteArray(0), Handmade.zlib(blob(5)), id)))
        assertEquals(GitFailure.TooLarge, failure(packs, id))
        assertEquals(GitFailure.Damaged, failure(packs, id, GitLimits(maxObjectBytes = 2_000_000_001)))
        packs.putPack(listOf(Handmade.Entry(3, Long.MAX_VALUE ushr 1, ByteArray(0), Handmade.zlib(blob(5)), id)))
        assertTrue(failure(packs, id) in setOf(GitFailure.TooLarge, GitFailure.Damaged))
    }

    private val base = Handmade.whole("0123456789".encodeToByteArray())

    private fun delta(instructions: ByteArray, says: ObjectId = Handmade.id("blob", "x".encodeToByteArray())) =
        Handmade.Entry(7, instructions.size.toLong(), base.id.toByteArray(), Handmade.zlib(instructions), says)

    @Test
    fun deltas_that_do_not_add_up() = runTest {
        // From 10 bytes to 4: copy 2 from the third, then take "ab".
        val right = byteArrayOf(10, 4, 0x91.toByte(), 2, 2, 2, 'a'.code.toByte(), 'b'.code.toByte())
        val good = delta(right, Handmade.id("blob", "23ab".encodeToByteArray()))
        val storage = unborn.inMemory()
        storage.putPack(listOf(base, good))
        assertEquals("23ab", (Repository.open("/", storage).objects.read(good.id) as Blob).text())

        for ((why, wrong) in mapOf(
            "for a base of another size" to byteArrayOf(9, 1, 1, 65),
            "makes less than it says" to byteArrayOf(10, 5, 1, 65),
            "makes more than it says" to byteArrayOf(10, 1, 2, 65, 65),
            "copies from past the end" to byteArrayOf(10, 4, 0x91.toByte(), 8, 4),
            "copies from far past the end" to byteArrayOf(10, 4, 0x9f.toByte(), -1, -1, -1, -1, 4),
            "copies 64 KiB when no size is given" to byteArrayOf(10, 4, 0x80.toByte()),
            "takes more than there is" to byteArrayOf(10, 4, 4, 65),
            "stops in the middle of an instruction" to byteArrayOf(10, 4, 0x91.toByte(), 2),
            "has the instruction git keeps for later" to byteArrayOf(10, 4, 0, 4, 65, 65, 65, 65),
            "has a size that never ends" to ByteArray(20) { -1 },
            "is empty" to ByteArray(0),
        )) {
            val entry = delta(wrong)
            storage.putPack(listOf(base, entry))
            assertEquals(GitFailure.Damaged, failure(storage, entry.id), why)
        }
        // Says it makes 2^35 bytes, out of a handful.
        val huge = delta(byteArrayOf(10, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 1, 0x80.toByte()))
        storage.putPack(listOf(base, huge))
        assertEquals(GitFailure.TooLarge, failure(storage, huge.id))
    }

    @Test
    fun deltas_round_in_a_circle_or_without_end() = runTest {
        val one = Handmade.id("blob", "1".encodeToByteArray())
        val other = Handmade.id("blob", "2".encodeToByteArray())
        val instructions = byteArrayOf(1, 1, 1, 65)
        val storage = unborn.inMemory()
        storage.putPack(listOf(
            Handmade.Entry(7, 4, other.toByteArray(), Handmade.zlib(instructions), one),
            Handmade.Entry(7, 4, one.toByteArray(), Handmade.zlib(instructions), other),
        ))
        assertEquals(GitFailure.TooLarge, failure(storage, one))
        // A base that is not in the pack.
        storage.putPack(listOf(Handmade.Entry(7, 4, other.toByteArray(), Handmade.zlib(instructions), one)))
        assertEquals(GitFailure.Damaged, failure(storage, one))
        // Offsets that lead to itself, before the pack, and into its header.
        for (back in listOf(byteArrayOf(0), byteArrayOf(1), byteArrayOf(0x80.toByte(), 0x7f), ByteArray(12) { -1 })) {
            storage.putPack(listOf(Handmade.Entry(6, 4, back, Handmade.zlib(instructions), one)))
            assertEquals(GitFailure.Damaged, failure(storage, one), back.toHexString())
        }

        val repository = Repository.open("/", packed.inMemory(), GitLimits(maxDeltaDepth = 1, cacheBytes = 0))
        val failures = everyday.answer("objects").lines().mapNotNull { line ->
            runCatching { repository.objects.read(ObjectId.parse(line.substringBefore(' '))) }.exceptionOrNull()
        }
        assertTrue(failures.isNotEmpty())
        assertTrue(failures.all { it is GitException && it.failure == GitFailure.TooLarge })
    }

    @Test
    fun an_index_that_misleads() = runTest {
        val entries = listOf(Handmade.whole(blob(50)), Handmade.whole(blob(60)))
        for (wrong in listOf<(Int, Long) -> Long>({ _, _ -> 0 }, { _, at -> at + 1 }, { _, _ -> 11 }, { _, _ -> 1_000_000 }, { _, _ -> 0xffffffffL }, { i, _ -> if (i == 0) 60 else 12 })) {
            val storage = unborn.inMemory()
            storage.putPack(entries, offset = wrong)
            for (entry in entries) assertEquals(GitFailure.Damaged, failure(storage, entry.id))
        }
        val storage = unborn.inMemory()
        storage.putPack(entries, count = 3)
        assertEquals(GitFailure.Damaged, failure(storage, entries[0].id))
    }

    @Test
    fun a_tree_that_leads_out() = runTest {
        val storage = unborn.inMemory()
        val file = storage.putObject("blob", blob(3))
        val objects = Repository.open("/", storage).objects
        for (name in listOf("..", ".", "", "a/b", "../../out", "/etc", ".git", ".GIT", ".Git", ".git.", ".git ", ".git . .", ".git::\$INDEX_ALLOCATION", "git~1", "GIT~1", ".g‌it", "﻿.git", ".gi‍T")) {
            val tree = storage.putObject("tree", Handmade.tree(name to file))
            assertEquals(GitFailure.Damaged, assertFailsWith<GitException>("\"$name\"") { objects.read(tree) }.failure, "\"$name\"")
            val commit = storage.putObject("commit", "tree $tree\nauthor A <a@example.com> 1 +0000\ncommitter A <a@example.com> 1 +0000\n\nm\n".encodeToByteArray())
            assertFailsWith<GitException> { Repository.open("/", storage).files.list(commit) }
        }
        for (name in listOf("...", ".gitignore", ".github", "git", "a.git", "git~10", "a\\b", "con", "é")) {
            assertEquals(name, (objects.read(storage.putObject("tree", Handmade.tree(name to file))) as Tree).entries.single().name)
        }
    }

    @Test
    fun objects_that_are_not_what_they_say() = runTest {
        val storage = unborn.inMemory()
        val id = "1".repeat(40)
        val who = "author A <a@example.com> 1 +0000\ncommitter A <a@example.com> 1 +0000"
        for ((kind, contents) in listOf(
            "commit" to "", "commit" to "tree\n", "commit" to "tree $id", "commit" to "tree ${id}1\n\n", "commit" to "tree ${"x".repeat(40)}\n\n", "commit" to "$who\n\n",
            "commit" to "tree $id\nparent 12\n$who\n\nm", "commit" to "tree $id\nparent $id\nparent ${"x".repeat(40)}\n$who\n\nm",
            "tag" to "", "tag" to "object $id\n", "tag" to "object $id\ntype thing\ntag a\n\n", "tag" to "object $id\ntype commit\n\n",
            "tree" to "100644", "tree" to "100644 a", "tree" to "100644 a\u0000short", "tree" to "10x644 a\u0000${"i".repeat(20)}", "tree" to " a\u0000${"i".repeat(20)}", "tree" to "0 a\u0000${"i".repeat(20)}", "tree" to "77777777777 a\u0000${"i".repeat(20)}",
        )) assertEquals(GitFailure.Damaged, failure(storage, storage.putObject(kind, contents.encodeToByteArray())), "$kind \"$contents\"")
    }

    @Test
    fun people_written_badly_are_read_as_far_as_they_go() = runTest {
        val storage = unborn.inMemory()
        for ((line, expected) in mapOf(
            "A B <a@example.com> 100 -0130" to listOf("A B", "a@example.com", 100L, -90),
            "<a@example.com> 100 +0000" to listOf("", "a@example.com", 100L, 0),
            "A <> 100 +0000" to listOf("A", "", 100L, 0),
            "A <a@example.com>" to listOf("A", "a@example.com", 0L, 0),
            "A <a@example.com> soon" to listOf("A", "a@example.com", 0L, 0),
            "A <a> b> 100 +9900000" to listOf("A", "a", 100L, 0),
            "nobody" to listOf("nobody", "", 0L, 0),
            "A <a@example.com> 99999999999999999999 +0000" to listOf("A", "a@example.com", 0L, 0),
        )) {
            val commit = storage.putObject("commit", "tree ${"1".repeat(40)}\nauthor $line\n\nm".encodeToByteArray())
            val author = Repository.open("/", storage).objects.commit(commit).author
            assertEquals(expected, listOf(author.name, author.email, author.at.epochSeconds, author.utcOffsetMinutes), line)
        }
    }

    @Test
    fun tags_of_tags_without_end() = runTest {
        val storage = detached.inMemory()
        var id = ObjectId.parse(detached.answer("head"))
        var kind = "commit"
        repeat(40) {
            id = storage.putObject("tag", "object $id\ntype $kind\ntag t\n\nm".encodeToByteArray())
            kind = "tag"
        }
        val objects = Repository.open("/", storage).objects
        assertEquals(GitFailure.TooLarge, assertFailsWith<GitException> { objects.commit(id) }.failure)
        assertEquals(detached.answer("head"), "${Repository.open("/", storage, GitLimits(maxTagDepth = 40)).objects.commit(id).id}")
    }

    @Test
    fun a_parent_that_is_not_a_commit() = runTest {
        val storage = unborn.inMemory()
        val blob = storage.putObject("blob", blob(3))
        val tree = storage.putObject("tree", Handmade.tree("a" to blob))
        val commit = storage.putObject("commit", "tree $tree\nparent $blob\ncommitter A <a> 1 +0000\n\nm".encodeToByteArray())
        val repository = Repository.open("/", storage)
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { repository.history.from(commit).toList() }.failure)
        val odd = storage.putObject("commit", "tree $blob\ncommitter A <a> 1 +0000\n\nm".encodeToByteArray())
        assertEquals(GitFailure.Damaged, assertFailsWith<GitException> { repository.files.list(odd) }.failure)
    }

    @Test
    fun alternates_in_a_circle() = runTest {
        val storage = detached.inMemory()
        storage.put("/.git/objects/info/alternates", "../../other/objects\n".encodeToByteArray())
        storage.put("/other/objects/info/alternates", "../../.git/objects\n/not/there\n".encodeToByteArray())
        val repository = Repository.open("/", storage)
        assertEquals(detached.answer("head"), "${repository.objects.commit(repository.resolve("HEAD")).id}")
        assertEquals(GitFailure.NotFound, assertFailsWith<GitException> { repository.resolve("1".repeat(40)).let { repository.objects.read(it) } }.failure)
    }

    @Test
    fun an_object_built_to_collide() {
        // No pair is known that collides as git objects, whose hash begins with their kind and size; so this is the check
        // every object goes through, given the pair that is known, whose hash does match its id.
        val id = ObjectId.parse("f92d74e3874587aaf443d1db961d4e26dde13e9c")
        for (file in Shattered.pair.toList()) {
            val refused = assertFailsWith<GitException> { ObjectDatabase.verify(id, file) }
            assertEquals(GitFailure.Damaged, refused.failure)
            assertTrue("same id as another" in refused.message!!)
            assertFailsWith<GitException> { ObjectDatabase.verify(id, file.copyOfRange(0, 100), file.copyOfRange(100, 320)) }
        }
        ObjectDatabase.verify(Handmade.id("blob", blob(5)), "blob 5\u0000".encodeToByteArray(), blob(5))
    }
}
