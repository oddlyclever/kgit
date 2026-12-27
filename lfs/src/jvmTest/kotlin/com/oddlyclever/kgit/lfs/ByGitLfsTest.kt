package com.oddlyclever.kgit.lfs

import com.oddlyclever.kgit.CloneOptions
import com.oddlyclever.kgit.GitFilter
import com.oddlyclever.kgit.GitNetwork
import com.oddlyclever.kgit.Repository
import com.oddlyclever.kgit.StashApplied
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest

/**
 * Against git with the `git-lfs` program: the same pointers and the same files kept, each finding the other's, and each
 * calling the other's working tree unchanged. Passed over, saying so, where `git-lfs` is not installed.
 */
class ByGitLfsTest {
    private val root = Files.createTempDirectory("kgit-lfs").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun test(body: suspend () -> Unit): TestResult = runTest {
        if (installed) body() else println("git-lfs is not installed: passed over")
    }

    private fun git(at: File, vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            // git's tidying in the background would race a check of the repository straight after.
            environment()["GIT_CONFIG_COUNT"] = "1"
            environment()["GIT_CONFIG_KEY_0"] = "maintenance.auto"
            environment()["GIT_CONFIG_VALUE_0"] = "false"
            environment()["GIT_TERMINAL_PROMPT"] = "0"
            for (who in listOf("AUTHOR", "COMMITTER")) {
                environment()["GIT_${who}_NAME"] = "A"
                environment()["GIT_${who}_EMAIL"] = "a@example.com"
            }
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun repository(name: String): File = File(root, name).also {
        it.mkdirs()
        git(it, "init", "-q", "-b", "main")
        useLfs(it)
        it.write(".gitattributes", "*.bin filter=lfs diff=lfs merge=lfs -text\n".encodeToByteArray())
    }

    private fun useLfs(at: File) {
        git(at, "config", "filter.lfs.clean", "git-lfs clean -- %f")
        git(at, "config", "filter.lfs.smudge", "git-lfs smudge -- %f")
        git(at, "config", "filter.lfs.process", "git-lfs filter-process")
        git(at, "config", "filter.lfs.required", "true")
    }

    private fun File.write(path: String, bytes: ByteArray) = File(this, path).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }

    private suspend fun <T> kgit(at: File, vararg filters: GitFilter = arrayOf(Lfs()), network: GitNetwork? = null, call: suspend (Repository) -> T): T =
        Repository.open(at.path, network = network, filters = filters.toList()).let { r -> try { call(r) } finally { r.close() } }

    /** Every file kept, by its place in the store, with its size. */
    private fun kept(at: File, folder: String = ".git/lfs"): Map<String, Long> =
        File(at, "$folder/objects").walk().filter { it.isFile }.associate { it.relativeTo(File(at, folder)).path to it.length() }

    /** Both call the tree unchanged, the times git goes by made to say nothing. */
    private suspend fun clean(at: File) {
        for (touched in listOf(false, true)) {
            if (touched) at.walk().onEnter { it.name != ".git" }.filter { it.isFile && it.name != ".git" }.forEach { it.setLastModified(1_600_000_000_000) }
            assertEquals("", kgit(at) { it.index.status().toString() }, "kgit's status of $at")
        }
        assertEquals("", git(at, "status", "--porcelain"), "git's status of $at")
    }

    @Test
    fun the_same_pointers_and_the_same_files_kept() = test {
        val random = Random(11)
        val oid = "0123456789abcdef".repeat(4)
        val pointer = LfsPointer(oid, 12).text
        val files = mapOf(
            "empty" to "", "short" to "hello\n", "pointer" to pointer, "trimmed" to pointer.trimEnd(), "crlf" to pointer.replace("\n", "\r\n"),
            "more" to pointer + "x y\n", "blank" to pointer + "\n", "zero" to pointer.replace("size 12", "size 0"), "led" to pointer.replace("size 12", "size 012"),
            "minus" to pointer.replace("size 12", "size -1"), "upper" to pointer.replace(oid, oid.uppercase()), "swapped" to pointer.lines().let { "${it[0]}\n${it[2]}\n${it[1]}\n" },
            "hawser" to pointer.replace("git-lfs", "hawser"), "media" to pointer.replace("https://git-lfs.github.com/spec/v1", "http://git-media.io/v/2"),
            "other" to pointer.replace("spec/v1", "spec/v2"), "extended" to pointer.replace("oid", "ext-0-foo sha256:$oid\noid"), "padded" to pointer + " ".repeat(2000),
            "before" to "\n\n$pointer", "nohash" to pointer.replace("sha256", "md5"),
        ).mapValues { it.value.encodeToByteArray() } + listOf(1, 133, 1023, 1024, 1025, 70_000, 5_000_000).associate { "random$it" to random.nextBytes(it) }
        val theirs = repository("theirs")
        val ours = repository("ours")
        for (at in listOf(theirs, ours)) for ((name, bytes) in files) at.write("files/$name.bin", bytes)
        git(theirs, "add", "-A")
        kgit(ours) { it.index.stage("") }
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(kept(theirs), kept(ours))
        for ((name, _) in kept(theirs)) assertContentEquals(File(theirs, ".git/lfs/$name").readBytes(), File(ours, ".git/lfs/$name").readBytes())
        assertEquals(emptyList(), File(ours, ".git/lfs/tmp").list().orEmpty().toList())
    }

    @Test
    fun each_works_in_the_others_tree() = test {
        val random = Random(12)
        val versions = List(3) { random.nextBytes(100_000 + it) }
        for (gitFirst in listOf(true, false)) {
            val at = repository(if (gitFirst) "git-first" else "kgit-first")
            suspend fun commit(byGit: Boolean, message: String) {
                if (byGit) {
                    git(at, "add", "-A")
                    git(at, "commit", "-q", "-m", message)
                } else {
                    kgit(at) { it.index.stage(""); it.commits.create(message, me, me) }
                }
            }
            for ((i, bytes) in versions.withIndex()) {
                at.write("art/large.bin", bytes)
                at.write("notes.txt", "notes $i\n".encodeToByteArray())
                // Before it is staged, both see the same change of the same pointer.
                if (i > 0) {
                    val lines = kgit(at) { r -> r.differences.unstaged().flatMap { file -> r.differences.lines(file).hunks.flatMap { it.lines } }.map { it.text } }
                    val theirs = git(at, "diff").lines().filter { it.startsWith("+oid ") || it.startsWith("-oid ") }.map { it.drop(1) }
                    assertEquals(2, theirs.size)
                    assertEquals(theirs, lines.filter { it.startsWith("oid ") })
                }
                commit(gitFirst == (i % 2 == 0), "Version $i")
                clean(at)
            }
            git(at, "fsck", "--strict")
            git(at, "lfs", "fsck")
            // Back through the versions, one doing what the other did.
            for (i in 1..2) {
                val target = git(at, "rev-parse", "main~$i").trim()
                kgit(at) { it.checkout.switchTo(target) }
                assertContentEquals(versions[2 - i], File(at, "art/large.bin").readBytes())
                clean(at)
                git(at, "checkout", "-q", "main")
                assertContentEquals(versions[2], File(at, "art/large.bin").readBytes())
                clean(at)
            }
            // A stash of git's applied by kgit, and one of kgit's by git.
            val changed = random.nextBytes(3000)
            at.write("art/large.bin", changed)
            git(at, "stash", "-q")
            assertEquals(StashApplied.Applied, kgit(at) { it.stash.pop() })
            assertContentEquals(changed, File(at, "art/large.bin").readBytes())
            kgit(at) { it.stash.push(person = me) }
            clean(at)
            git(at, "stash", "pop", "-q")
            assertContentEquals(changed, File(at, "art/large.bin").readBytes())
        }
    }

    @Test
    fun worktrees_and_submodules_use_it_too() = test {
        val at = repository("main")
        val bytes = Random(13).nextBytes(50_000)
        at.write("large.bin", bytes)
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        val linked = File(root, "linked")
        kgit(at) { it.worktrees.add(linked.path, newBranch = "side", person = me) }
        assertContentEquals(bytes, File(linked, "large.bin").readBytes())
        clean(linked)
        // What is staged there is kept where the repository keeps everything.
        val more = Random(14).nextBytes(60_000)
        linked.write("more.bin", more)
        kgit(linked) { it.index.stage("") }
        assertTrue(File(at, ".git/lfs/${place(pointerTo(more))}").isFile)
        git(linked, "commit", "-q", "-m", "more")
        clean(linked)

        // A submodule's own large file, changed and not: the repository around it can tell.
        val around = File(root, "around").also { it.mkdirs(); git(it, "init", "-q", "-b", "main") }
        git(around, "-c", "protocol.file.allow=always", "submodule", "add", "-q", at.path, "inside")
        val inside = File(around, "inside")
        useLfs(inside)
        File(around, ".git/modules/inside/lfs").deleteRecursively()
        File(at, ".git/lfs").copyRecursively(File(around, ".git/modules/inside/lfs"))
        kgit(inside) { it.checkout.restore("large.bin") }
        assertContentEquals(bytes, File(inside, "large.bin").readBytes())
        git(around, "commit", "-q", "-m", "around")
        File(inside, "large.bin").setLastModified(1_600_000_000_000)
        assertEquals("", kgit(around) { it.index.status().toString() })
        File(inside, "large.bin").appendBytes(byteArrayOf(1))
        assertTrue(kgit(around) { it.index.status().toString() }.isNotEmpty())
    }

    @Test
    fun missing_files_are_the_pointers_git_lfs_leaves() = test {
        val at = repository("missing")
        for (name in listOf("a", "b")) at.write("$name.bin", Random(name.hashCode()).nextBytes(9000))
        kgit(at) { it.index.stage(""); it.commits.create("one", me, me) }
        val pointer = pointerTo(File(at, "a.bin").readBytes())
        File(at, ".git/lfs/${place(pointer)}").delete()
        kgit(at) { it.checkout.restore("") }
        assertEquals(pointer.text, File(at, "a.bin").readText())
        clean(at)
        // git-lfs marks what is a pointer in the working tree with a dash, and a file with a star.
        assertEquals(listOf("- a.bin", "* b.bin"), git(at, "lfs", "ls-files", "--long").trim().lines().map { it.substring(65) })
        assertEquals(listOf("a.bin"), kgit(at) { r -> Lfs().pointers(r).map { it.path } })
    }

    @Test
    fun the_folder_git_lfs_is_told_to_use() = test {
        val at = repository("storage")
        git(at, "config", "lfs.storage", "media")
        val bytes = Random(15).nextBytes(4000)
        at.write("large.bin", bytes)
        kgit(at) { it.index.stage(""); it.commits.create("one", me, me) }
        assertEquals(1, kept(at, ".git/media").size)
        File(at, "large.bin").delete()
        git(at, "checkout", "--", "large.bin")
        assertContentEquals(bytes, File(at, "large.bin").readBytes())
    }

    /** Has git sign in, and `git-lfs` upload before a push, as `git lfs install` does. */
    private fun signedIn(at: File) {
        git(at, "config", "credential.helper", "!f() { echo username=user; echo password=secret; }; f")
        File(at, ".git/hooks").mkdirs()
        File(at, ".git/hooks/pre-push").apply { writeText("#!/bin/sh\nexec git-lfs pre-push \"$@\"\n"); setExecutable(true) }
    }

    @Test
    fun through_one_server() = test {
        LocalServer(File(root, "server")).use { server ->
            val random = Random(16)
            val bare = File(root, "server/art.git").also { it.mkdirs(); git(it, "init", "-q", "--bare", "-b", "main") }
            val one = random.nextBytes(3_000_000)
            val two = random.nextBytes(70_000)

            // Pushed by kgit: the server's files are the ones, and git with git-lfs clones them.
            val ours = repository("ours")
            git(ours, "remote", "add", "origin", server.url("art.git"))
            ours.write("one.bin", one)
            ours.write("same/one.bin", one)
            kgit(ours, network = server.network()) { it.index.stage(""); it.commits.create("one", me, me); it.push() }
            assertEquals(listOf("PUT ${pointerTo(one).oid}"), server.moved.toList())
            assertContentEquals(one, server.file(pointerTo(one).oid).readBytes())
            git(bare, "fsck", "--strict")
            val theirs = File(root, "theirs").also { it.mkdirs(); git(it, "init", "-q", "-b", "main") }
            useLfs(theirs)
            signedIn(theirs)
            git(theirs, "remote", "add", "origin", server.url("art.git"))
            git(theirs, "pull", "-q", "origin", "main")
            assertContentEquals(one, File(theirs, "same/one.bin").readBytes())

            // Pushed by git with git-lfs: kgit pulls them, and clones them afresh.
            theirs.write("two.bin", two)
            git(theirs, "add", "-A")
            git(theirs, "commit", "-q", "-m", "two")
            git(theirs, "push", "-q", "origin", "main")
            server.moved.clear()
            val problems = ArrayList<LfsProblem>()
            val lfs = Lfs(onProblem = problems::add)
            kgit(ours, lfs, network = server.network()) { r ->
                r.fetch()
                r.merges.merge("origin/main")
            }
            assertContentEquals(two, File(ours, "two.bin").readBytes())
            assertEquals(listOf("GET ${pointerTo(two).oid}"), server.moved.toList())
            clean(ours)
            val fresh = File(root, "fresh")
            Repository.clone(server.url("art.git"), fresh.path, server.network(), options = CloneOptions(checkout = true), filters = listOf(lfs)).close()
            assertContentEquals(one, File(fresh, "same/one.bin").readBytes())
            assertContentEquals(two, File(fresh, "two.bin").readBytes())
            useLfs(fresh)
            clean(fresh)
            git(fresh, "lfs", "fsck")
            assertEquals(emptyList(), problems.toList())

            // Left as pointers, and fetched by either for the other to find.
            val later = File(root, "later")
            val asked = Lfs(LfsDownload.WhenAsked)
            val cloned = Repository.clone(server.url("art.git"), later.path, server.network(), options = CloneOptions(checkout = true), filters = listOf(asked))
            assertEquals(3, asked.pointers(cloned).size)
            assertEquals(listOf("two.bin"), asked.fetch(cloned, listOf("two.bin")).files)
            useLfs(later)
            signedIn(later)
            git(later, "lfs", "pull")
            assertEquals(emptyList(), asked.pointers(cloned))
            assertContentEquals(one, File(later, "one.bin").readBytes())
            cloned.close()
            clean(later)
        }
    }

    @Test
    fun a_broken_connection_and_what_git_lfs_left() = test {
        LocalServer(File(root, "server")).use { server ->
            git(File(root, "server/art.git").also { it.mkdirs() }, "init", "-q", "--bare", "-b", "main")
            val at = repository("source")
            val bytes = Random(17).nextBytes(2_000_000)
            at.write("large.bin", bytes)
            git(at, "remote", "add", "origin", server.url("art.git"))
            kgit(at, network = server.network()) { it.index.stage(""); it.commits.create("all", me, me); it.push() }

            val copy = File(root, "copy").also { it.mkdirs() }
            git(copy, "init", "-q", "-b", "main")
            useLfs(copy)
            signedIn(copy)
            git(copy, "remote", "add", "origin", server.url("art.git"))
            git(copy, "config", "lfs.transfer.maxretries", "1")
            git(copy, "fetch", "-q", "origin")
            server.breaks.set(100)
            assertTrue(runCatching { git(copy, "checkout", "-q", "-b", "main", "origin/main") }.isFailure)
            val part = File(copy, ".git/lfs/incomplete").listFiles()!!.single()
            assertTrue(part.length() in 1 until bytes.size, "${part.length()}")
            val left = part.length()
            server.ranges.clear()
            // Broken off once more, and gone on from there.
            server.breaks.set(1)
            git(copy, "reset", "-q")
            kgit(copy, network = server.network()) { it.checkout.switchTo("origin/main", discardChanges = true) }
            assertContentEquals(bytes, File(copy, "large.bin").readBytes())
            assertEquals("bytes=$left-", server.ranges.first())
            assertEquals(2, server.ranges.size, "${server.ranges}")
            assertEquals(0, File(copy, ".git/lfs/incomplete").list()!!.size)

            // What kgit leaves does not trouble git-lfs.
            val pointer = pointerTo(bytes)
            File(copy, ".git/lfs/objects").deleteRecursively()
            File(copy, "large.bin").delete()
            File(copy, ".git/lfs/incomplete/${pointer.oid}-12ab.part").writeBytes(bytes.copyOf(1000))
            git(copy, "lfs", "pull")
            git(copy, "checkout", "--", "large.bin")
            assertContentEquals(bytes, File(copy, "large.bin").readBytes())
            git(copy, "lfs", "fsck")
        }
    }

    @Test
    fun the_same_files_are_left_out() = test {
        LocalServer(File(root, "server")).use { server ->
            git(File(root, "server/art.git").also { it.mkdirs() }, "init", "-q", "--bare", "-b", "main")
            val at = repository("source")
            val names = listOf("a.bin", "media/b.bin", "media/old/c.bin", "x/media/d.bin", "x/e.big.bin", "old/f.bin")
            for ((i, name) in names.withIndex()) at.write(name, Random(i).nextBytes(2000))
            git(at, "remote", "add", "origin", server.url("art.git"))
            kgit(at, network = server.network()) { it.index.stage(""); it.commits.create("all", me, me); it.push() }
            for ((include, exclude) in listOf("media" to "", "" to "media", "/media" to "", "*.bin" to "old", "media/**" to "", "media/*" to "", "x/, a.bin" to "*.big.bin", "" to "/old", "*" to "x/media", "./media" to "", "!media" to "", "media/old/c.bin,old" to "")) {
                val by = listOf("git", "kgit").map { who ->
                    val copy = File(root, "$who-copy").also { it.deleteRecursively(); it.mkdirs() }
                    git(copy, "init", "-q", "-b", "main")
                    useLfs(copy)
                    signedIn(copy)
                    git(copy, "remote", "add", "origin", server.url("art.git"))
                    if (include.isNotEmpty()) git(copy, "config", "lfs.fetchinclude", include)
                    if (exclude.isNotEmpty()) git(copy, "config", "lfs.fetchexclude", exclude)
                    git(copy, "fetch", "-q", "origin")
                    if (who == "git") git(copy, "checkout", "-q", "-b", "main", "origin/main") else kgit(copy, network = server.network()) { it.checkout.switchTo("origin/main") }
                    names.filter { File(copy, it).length() == 2000L }
                }
                assertEquals(by[0], by[1], "include \"$include\", exclude \"$exclude\"")
            }
        }
    }

    private fun place(pointer: LfsPointer) = "objects/${pointer.oid.take(2)}/${pointer.oid.substring(2, 4)}/${pointer.oid}"

    private companion object {
        val installed = runCatching { ProcessBuilder("git-lfs", "version").start().waitFor() == 0 }.getOrDefault(false)
    }
}
