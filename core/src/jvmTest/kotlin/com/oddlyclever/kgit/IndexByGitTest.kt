package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * The index, status and staging against git itself: working trees git made, read by kgit, and what kgit wrote, read by
 * git. Status is compared with `git status --porcelain=v2`, renames off, every untracked file listed.
 */
class IndexByGitTest {
    private val root = Files.createTempDirectory("kgit-index").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, input: String? = null): String {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment().withoutMaintenance()
            environment()["GIT_AUTHOR_NAME"] = "A"
            environment()["GIT_AUTHOR_EMAIL"] = "a@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C"
            environment()["GIT_COMMITTER_EMAIL"] = "c@example.com"
        }.start()
        if (input != null) process.outputStream.use { it.write(input.toByteArray()) } else process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" }
        return output
    }

    private fun repository(name: String, vararg config: Pair<String, String>): File {
        val at = File(root, name)
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        git(at, "config", "core.ignorecase", "false")
        git(at, "config", "core.precomposeunicode", "false")
        for ((key, value) in config) git(at, "config", key, value)
        return at
    }

    private fun File.write(path: String, text: String, executable: Boolean = false): File {
        val file = File(this, path)
        file.parentFile.mkdirs()
        file.writeText(text)
        if (executable) Files.setPosixFilePermissions(file.toPath(), Files.getPosixFilePermissions(file.toPath()) + PosixFilePermission.OWNER_EXECUTE)
        return file
    }

    /** git's status, in the shape of [Status.toString]. */
    private fun gitStatus(at: File, ignored: Boolean = false): String {
        val lines = git(at, "status", "--porcelain=v2", "--untracked-files=all", "--no-renames", *(if (ignored) arrayOf("--ignored=matching") else emptyArray())).lines()
        val files = ArrayList<String>()
        val conflicted = ArrayList<String>()
        val untracked = ArrayList<String>()
        val ignoredFiles = ArrayList<String>()
        for (line in lines.filter(String::isNotBlank)) when (line[0]) {
            '1' -> files += line.substring(2, 4) + " " + line.split(' ', limit = 9)[8]
            'u' -> conflicted += line.split(' ', limit = 11)[10]
            '?' -> untracked += line.substring(2)
            '!' -> ignoredFiles += line.substring(2)
            else -> error(line)
        }
        return buildString {
            files.sortedBy { it.substring(3) }.forEach { appendLine(it) }
            conflicted.sorted().forEach { appendLine("UU $it") }
            untracked.sorted().forEach { appendLine("?? $it") }
            ignoredFiles.sorted().forEach { appendLine("!! $it") }
        }.trimEnd()
    }

    private suspend fun kgitStatus(at: File, ignored: Boolean = false): String =
        Repository.open(at.path).let { r -> r.index.status(StatusOptions(ignored = ignored)).toString().also { r.close() } }

    private suspend fun agree(at: File, ignored: Boolean = false) = assertEquals(gitStatus(at, ignored), kgitStatus(at, ignored), "status in $at")

    @Test
    fun status_as_git_says_it() = runTest {
        val at = repository("everyday")
        at.write("README.md", "# hello\n")
        at.write("src/main.c", "int main;\n")
        at.write("src/util.c", "util\n")
        at.write("docs/a.txt", "a\n")
        at.write("gone.txt", "gone\n")
        at.write("both.txt", "one\n")
        at.write("run.sh", "echo\n")
        at.write(".gitignore", "*.log\nbuild/\n!keep.log\n/root-only\n")
        at.write("src/.gitignore", "*.tmp\n/local\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        agree(at)
        assertTrue(Repository.open(at.path).index.status().isClean)

        at.write("README.md", "# hello, changed\n")
        git(at, "add", "README.md")
        at.write("src/main.c", "int main(void);\n")
        File(at, "gone.txt").delete()
        at.write("both.txt", "two\n")
        git(at, "add", "both.txt")
        at.write("both.txt", "three\n")
        at.write("new-staged.txt", "new\n")
        git(at, "add", "new-staged.txt")
        git(at, "rm", "-q", "--cached", "src/util.c")
        at.write("docs/b.txt", "b\n")
        at.write("fresh/deep/x.txt", "x\n")
        at.write("app.log", "log\n")
        at.write("keep.log", "kept\n")
        at.write("build/out.o", "o\n")
        at.write("src/x.tmp", "t\n")
        at.write("src/local", "l\n")
        at.write("src/deeper/local", "not anchored here\n")
        at.write("root-only", "r\n")
        at.write("src/root-only", "s\n")
        File(at, "empty/inside").mkdirs()
        at.write("run.sh", "echo\n", executable = true)
        agree(at)
        agree(at, ignored = true)
        // A repository inside, untracked.
        val inner = File(at, "inner")
        inner.mkdirs()
        git(inner, "init", "-q")
        agree(at)
    }

    @Test
    fun a_file_changed_in_the_moment_the_index_was_written_is_seen() = runTest {
        val at = repository("racy")
        val file = at.write("a.txt", "aaaa\n")
        git(at, "add", "a.txt")
        git(at, "commit", "-q", "-m", "one")
        // Same size, same second as the index: only its contents tell.
        val index = File(at, ".git/index")
        file.writeText("bbbb\n")
        file.setLastModified(index.lastModified())
        val time = Files.getLastModifiedTime(index.toPath())
        Files.setLastModifiedTime(file.toPath(), time)
        assertEquals(".M a.txt", kgitStatus(at))
    }

    @Test
    fun line_endings_and_modes_as_git_has_them() = runTest {
        val at = repository("endings", "core.autocrlf" to "input")
        at.write(".gitattributes", "*.bin binary\n*.crlf text eol=crlf\nforced.txt text\nauto.txt text=auto\n")
        at.write("plain.txt", "one\ntwo\n")
        at.write("forced.txt", "one\ntwo\n")
        at.write("auto.txt", "one\ntwo\n")
        at.write("data.bin", "one\r\ntwo\r\n")
        at.write("x.crlf", "one\ntwo\n")
        at.write("tool.sh", "echo\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        // Rewritten with CRLF: text files are unchanged to git, a binary one is not.
        at.write("plain.txt", "one\r\ntwo\r\n")
        at.write("forced.txt", "one\r\ntwo\r\n")
        at.write("auto.txt", "one\r\ntwo\r\n")
        at.write("x.crlf", "one\r\ntwo\r\n")
        at.write("data.bin", "one\ntwo\n")
        at.write("tool.sh", "echo\n", executable = true)
        agree(at)
        git(at, "config", "core.filemode", "false")
        agree(at)
        git(at, "config", "core.autocrlf", "false")
        agree(at)
    }

    @Test
    fun staging_leaves_the_index_git_would() = runTest {
        val at = repository("staging")
        at.write("a.txt", "a\n")
        at.write("b.txt", "b\n")
        at.write("dir/c.txt", "c\n")
        at.write(".gitignore", "*.log\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        at.write("a.txt", "a, changed\n")
        File(at, "b.txt").delete()
        at.write("dir/d.txt", "d\n")
        at.write("dir/e.log", "e\n")
        at.write("new.sh", "run\n", executable = true)
        val twin = File(root, "staging-git")
        ProcessBuilder("cp", "-a", at.path, twin.path).start().waitFor()

        val repository = Repository.open(at.path)
        repository.index.stage("a.txt", "b.txt", "dir", "new.sh")
        git(twin, "add", "-A", "--", "a.txt", "b.txt", "dir", "new.sh")
        assertEquals(git(twin, "ls-files", "-s"), git(at, "ls-files", "-s"))
        agree(at)
        git(at, "fsck", "--strict", "--no-dangling")
        assertFailsWith<GitException> { repository.index.stage("dir/e.log") }.let { assertEquals(GitFailure.Refused, it.failure) }

        repository.index.unstage("a.txt", "dir")
        git(twin, "restore", "--staged", "--", "a.txt", "dir")
        assertEquals(git(twin, "ls-files", "-s"), git(at, "ls-files", "-s"))
        agree(at)
        repository.close()
    }

    @Test
    fun staging_converts_line_endings_as_git_does() = runTest {
        for (autocrlf in listOf("false", "input", "true")) {
            val at = repository("crlf-$autocrlf", "core.autocrlf" to autocrlf)
            at.write(".gitattributes", "*.bin binary\nforced.txt text\nauto.txt text=auto\nkept.txt text=auto\nlf.txt eol=lf\nlegacy.txt crlf=input\n")
            // Committed with a CR, which a guess of text then leaves alone.
            File(at, "kept.txt").writeBytes("one\r\ntwo\r\n".toByteArray())
            git(at, "-c", "core.autocrlf=false", "add", "--", "kept.txt", ".gitattributes")
            git(at, "commit", "-q", "-m", "one")
            for (name in listOf("plain.txt", "forced.txt", "auto.txt", "kept.txt", "lf.txt", "legacy.txt", "data.bin", "lone.txt", "nul.txt")) {
                val text = when (name) {
                    "lone.txt" -> "one\rtwo\r\n"
                    "nul.txt" -> "one\u0000\r\ntwo\r\n"
                    else -> "one\r\ntwo\r\nthree\r\n"
                }
                File(at, name).writeBytes(text.toByteArray())
            }
            val twin = File(root, "crlf-$autocrlf-git")
            ProcessBuilder("cp", "-a", at.path, twin.path).start().waitFor()
            val repository = Repository.open(at.path)
            repository.index.stage(".")
            repository.close()
            git(twin, "add", "-A")
            assertEquals(git(twin, "ls-files", "-s"), git(at, "ls-files", "-s"), "core.autocrlf=$autocrlf")
            agree(at)
        }
    }

    @Test
    fun indexes_of_every_version_read_and_written() = runTest {
        val at = repository("versions")
        at.write("a.txt", "a\n")
        at.write("deep/er/b.txt", "b\n")
        at.write("deep/er/c.txt", "c\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        at.write("later.txt", "l\n")
        git(at, "add", "-N", "later.txt")
        for (version in listOf("2", "3", "4")) {
            if (version != "3") git(at, "update-index", "--index-version", version)
            val expected = git(at, "ls-files", "-s", "--debug")
            val repository = Repository.open(at.path)
            assertEquals(git(at, "ls-files", "-s").lines().filter(String::isNotBlank).map { it.replace('\t', ' ') }, repository.index.entries().map { "${modeText(it.mode)} ${it.id} ${it.stage} ${it.path}" })
            assertTrue(repository.index.entries().single { it.path == "later.txt" }.intentToAdd)
            agree(at)
            // Written back by staging something unrelated, then read by git.
            at.write("a.txt", "a$version\n")
            repository.index.stage("a.txt")
            git(at, "status", "--porcelain")
            assertTrue(git(at, "ls-files", "-s").contains("later.txt"))
            assertEquals(expected.lines().size, git(at, "ls-files", "-s", "--debug").lines().size)
            repository.close()
        }
    }

    private fun modeText(mode: FileMode) = when (mode) {
        FileMode.File -> "100644"
        FileMode.Executable -> "100755"
        FileMode.SymbolicLink -> "120000"
        FileMode.Submodule -> "160000"
        FileMode.Directory -> "040000"
    }
}
