package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

/**
 * Which files are under a filter, against `git check-attr`; and a working tree a filter filled in, as `git-lfs` fills
 * one: git runs a program that stores a pointer in place of the file.
 */
class FiltersByGitTest {
    private val root = Files.createTempDirectory("kgit-filters").toRealPath().toFile()
    private val me = Person("C", "c@example.com", Instant.fromEpochSeconds(1_700_500_000), 0)

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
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

    private fun repository(name: String): File = File(root, name).also { it.mkdirs(); git(it, "init", "-q", "-b", "main") }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private suspend fun <T> kgit(at: File, call: suspend (Repository) -> T): T = Repository.open(at.path).let { r -> try { call(r) } finally { r.close() } }

    /** Whether kgit refuses to stage [path], as it must exactly where git finds a filter named. */
    private suspend fun agree(at: File, path: String) {
        val said = git(at, "check-attr", "filter", "--", path).trim().substringAfterLast("filter: ", "")
        val named = said !in setOf("unspecified", "set", "unset", "")
        val staged = runCatching { kgit(at) { it.index.stage(path) } }
        assertEquals(named, staged.isFailure, "$path, whose filter git says is \"$said\": ${staged.exceptionOrNull()}")
        staged.exceptionOrNull()?.let { assertTrue("$path (filter=$said)" in it.message!!, it.message) }
    }

    @Test
    fun the_files_git_would_filter_are_the_ones_refused() = runTest {
        val at = repository("attributes")
        at.write(
            ".gitattributes",
            "[attr]big filter=up -text\n[attr]huge big\n*.h huge\nn.h !big\nm.h big !huge\nk.h huge filter=k\nj.h filter=j huge\n*.a filter=up\n*.b filter\n*.c -filter\n*.d filter=up\nx.d !filter\ny.d -filter\n*.e filter=\n*.m big\nn.m !big\no.m -big\ndeep/** filter=up\n",
        )
        at.write("deep/.gitattributes", "*.txt !filter\n*.md filter=other\n")
        File(at, ".git/info").mkdirs()
        at.write(".git/info/attributes", "last.a -filter\nlast.txt filter=up\n")
        val paths = listOf("p.a", "last.a", "p.b", "p.c", "p.d", "x.d", "y.d", "p.e", "p.m", "n.m", "o.m", "p.h", "n.h", "m.h", "k.h", "j.h", "p.txt", "last.txt", "deep/p.txt", "deep/p.md", "deep/p.c", "deep/in/p.txt", "deep/in/p.x")
        for (path in paths) at.write(path, "hello\n")
        for (path in paths) agree(at, path)
        // Deleted and not staged, a .gitattributes still counts, from the index.
        git(at, "add", ".gitattributes", "deep/.gitattributes")
        File(at, ".gitattributes").delete()
        File(at, "deep/.gitattributes").delete()
        for (path in paths) at.write(path, "hello again\n")
        for (path in paths) agree(at, path)
    }

    @Test
    fun links_are_not_filtered() = runTest {
        val at = repository("links")
        at.write(".gitattributes", "link filter=up\n")
        Files.createSymbolicLink(File(at, "link").toPath(), File("target").toPath())
        kgit(at) { it.index.stage("") }
        assertEquals("target", git(at, "cat-file", "blob", ":link"))
    }

    @Test
    fun a_tree_a_filter_filled_in() = runTest {
        val at = repository("filled")
        // As git-lfs does it: a pointer made of the file's hash and size.
        val clean = root.write("clean.sh", "cat > \"\$0.\$\$\"\nprintf 'version https://git-lfs.github.com/spec/v1\\noid sha256:%s\\nsize %s\\n' \"\$( (sha256sum \"\$0.\$\$\" 2>/dev/null || shasum -a 256 \"\$0.\$\$\") | cut -c1-64)\" \"\$(wc -c < \"\$0.\$\$\" | tr -d ' ')\"\nrm \"\$0.\$\$\"\n")
        git(at, "config", "filter.lfs.clean", "sh '${clean.path}'")
        at.write(".gitattributes", "*.bin filter=lfs -text\n")
        val large = "large\n".repeat(5000)
        at.write("large.bin", large)
        at.write("notes.txt", "one\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        val pointer = git(at, "cat-file", "blob", ":large.bin")
        assertTrue(pointer.startsWith("version https://git-lfs.github.com/"), pointer)
        val staged = git(at, "ls-files", "-s", "large.bin")
        // Later than the files, as it is once time has passed: files of the same moment are read to be sure.
        File(at, ".git/index").setLastModified(System.currentTimeMillis() + 5000)

        // Everything staged, the large file with it, which has not changed: its pointer stays.
        at.write("notes.txt", "two\n")
        kgit(at) { it.index.stage("") }
        assertEquals(staged, git(at, "ls-files", "-s", "large.bin"))
        assertEquals("M  notes.txt", git(at, "status", "--porcelain").trim())
        // A stash of the rest leaves it too.
        kgit(at) { it.stash.push(person = me) }
        assertEquals(pointer, git(at, "show", "stash@{0}:large.bin"))
        assertEquals(large, File(at, "large.bin").readText())
        assertEquals("one\n", File(at, "notes.txt").readText())

        // Changed, it is refused, and its contents are nowhere among the objects.
        at.write("large.bin", large + "more\n")
        val refused = assertFailsWith<GitException> { kgit(at) { it.index.stage("") } }
        assertEquals(GitFailure.Unsupported, refused.failure)
        assertFailsWith<GitException> { kgit(at) { it.stash.push(person = me) } }
        assertEquals(staged, git(at, "ls-files", "-s", "large.bin"))
        val id = git(at, "hash-object", "--no-filters", "large.bin").trim()
        assertTrue(id !in git(at, "cat-file", "--batch-all-objects", "--batch-check"), "the large file was stored")
        // git, which has the filter, then stages it, and kgit goes on from there.
        git(at, "add", "large.bin")
        kgit(at) { it.commits.create("two", me, me) }
        assertEquals("", git(at, "status", "--porcelain"))
        git(at, "fsck", "--strict")
    }

    @Test
    fun staging_everything_leaves_what_a_sparse_checkout_left_out() = runTest {
        val at = repository("sparse")
        at.write("a/1.txt", "1\n")
        at.write("b/2.txt", "2\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        git(at, "sparse-checkout", "set", "a")
        kgit(at) { it.index.stage("") }
        assertEquals("", git(at, "status", "--porcelain"))
    }
}
