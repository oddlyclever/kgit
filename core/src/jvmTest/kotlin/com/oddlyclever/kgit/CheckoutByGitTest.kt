package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Checking out and restoring, against git doing the same in a copy of the same repository. */
class CheckoutByGitTest {
    private val root = Files.createTempDirectory("kgit-checkout").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, ok: Boolean = true): String {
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
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (ok) check(code == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output" } else check(code != 0) { "git ${arguments.joinToString(" ")} worked in $at" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    /** A repository with branches that change files, modes, links and the shape of directories between them. */
    private fun source(vararg config: Pair<String, String>): File {
        val at = File(root, "source")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        for ((key, value) in config) git(at, "config", key, value)
        at.write("README.md", "# one\n")
        at.write("src/a.txt", "a\nb\n")
        at.write("src/gone.txt", "gone\n")
        at.write("shape", "a file\n")
        at.write("run.sh", "echo\n")
        at.write(".gitattributes", "*.crlf text eol=crlf\n")
        at.write("w.crlf", "one\ntwo\n")
        Files.createSymbolicLink(File(at, "link").toPath(), File("README.md").toPath())
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        git(at, "tag", "v1")
        git(at, "checkout", "-q", "-b", "other")
        at.write("README.md", "# other\n")
        File(at, "src/gone.txt").delete()
        File(at, "shape").delete()
        at.write("shape/inside.txt", "now a directory\n")
        at.write("deep/er/new.txt", "new\n")
        File(at, "run.sh").setExecutable(true)
        File(at, "link").delete()
        Files.createSymbolicLink(File(at, "link").toPath(), File("src/a.txt").toPath())
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "two")
        git(at, "checkout", "-q", "main")
        return at
    }

    private fun copy(from: File, name: String): File = File(root, name).also { ProcessBuilder("cp", "-a", from.path, it.path).start().waitFor() }

    /** What a person would see: each file and link, with its contents or target and whether it runs. */
    private fun tree(at: File): String = at.walk().filter { it.path != at.path && !it.path.contains("/.git/") && it.name != ".git" }.sortedBy { it.path }.joinToString("\n") { file ->
        val name = file.relativeTo(at).path
        when {
            Files.isSymbolicLink(file.toPath()) -> "$name -> ${Files.readSymbolicLink(file.toPath())}"
            file.isDirectory -> "$name/"
            else -> "$name ${if (file.canExecute()) "x" else "-"} ${file.readText().replace("\r", "\\r")}"
        }
    }

    /** kgit's result in [ours] is git's in [theirs]: files, index and HEAD, and git calls it clean. */
    private fun same(ours: File, theirs: File) {
        assertEquals(tree(theirs), tree(ours))
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        assertEquals(git(theirs, "symbolic-ref", "-q", "HEAD", ok = git(theirs, "symbolic-ref", "-q", "HEAD", ok = true).isNotEmpty().let { true }).trim(), git(ours, "symbolic-ref", "-q", "HEAD").trim())
        assertEquals("", git(ours, "status", "--porcelain"))
        git(ours, "fsck", "--no-dangling")
    }

    private suspend fun kgit(at: File, block: suspend (Repository) -> Unit) {
        val repository = Repository.open(at.path)
        try {
            block(repository)
        } finally {
            repository.close()
        }
    }

    @Test
    fun checking_out_a_branch_a_tag_and_back() = runTest {
        val source = source()
        val ours = copy(source, "ours")
        val theirs = copy(source, "theirs")
        kgit(ours) { assertTrue(it.checkout.switchTo("other").let { head -> head is Head.Branch && head.name == "refs/heads/other" }) }
        git(theirs, "checkout", "-q", "other")
        same(ours, theirs)
        kgit(ours) { assertTrue(it.checkout.switchTo("v1") is Head.Detached) }
        git(theirs, "checkout", "-q", "v1")
        assertEquals(tree(theirs), tree(ours))
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "rev-parse", "HEAD"), git(ours, "rev-parse", "HEAD"))
        kgit(ours) { it.checkout.switchTo("main") }
        git(theirs, "checkout", "-q", "main")
        same(ours, theirs)
    }

    @Test
    fun work_not_committed_is_never_lost() = runTest {
        val source = source()
        val ours = copy(source, "ours")
        val theirs = copy(source, "theirs")
        // A change to a file the other branch changes: refused, and nothing is touched.
        ours.write("README.md", "# mine\n")
        theirs.write("README.md", "# mine\n")
        val before = tree(ours)
        kgit(ours) { assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { it.checkout.switchTo("other") }.failure) }
        git(theirs, "checkout", "-q", "other", ok = false)
        assertEquals(before, tree(ours))
        // A change to a file it does not change is carried across.
        ours.write("README.md", "# one\n")
        theirs.write("README.md", "# one\n")
        ours.write("src/a.txt", "a\nb\nmine\n")
        theirs.write("src/a.txt", "a\nb\nmine\n")
        kgit(ours) { it.checkout.switchTo("other") }
        git(theirs, "checkout", "-q", "other")
        assertEquals(tree(theirs), tree(ours))
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
        // An untracked file where the other branch has one: refused; when it is ignored, written over.
        kgit(ours) { it.checkout.switchTo("main") }
        git(theirs, "checkout", "-q", "main")
        ours.write("deep/er/new.txt", "untracked\n")
        kgit(ours) { assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { it.checkout.switchTo("other") }.failure) }
        File(ours, ".git/info").mkdirs()
        File(ours, ".git/info/exclude").writeText("deep/\n")
        kgit(ours) { it.checkout.switchTo("other") }
        assertEquals("new\n", File(ours, "deep/er/new.txt").readText())
    }

    @Test
    fun discarding_changes_as_git_checkout_force() = runTest {
        val source = source()
        val ours = copy(source, "ours")
        val theirs = copy(source, "theirs")
        for (at in listOf(ours, theirs)) {
            at.write("README.md", "# mine\n")
            at.write("shape", "changed\n")
            at.write("deep/er/new.txt", "untracked in the way\n")
            at.write("elsewhere.txt", "untracked, not in the way\n")
        }
        kgit(ours) { it.checkout.switchTo("other", discardChanges = true) }
        git(theirs, "checkout", "-q", "-f", "other")
        assertEquals(tree(theirs), tree(ours))
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
    }

    @Test
    fun never_through_a_symbolic_link() = runTest {
        val source = source()
        val ours = copy(source, "ours")
        val outside = File(root, "outside").also { it.mkdirs() }
        // Where the other branch has deep/er/new.txt, an untracked link leads elsewhere.
        Files.createSymbolicLink(File(ours, "deep").toPath(), outside.toPath())
        kgit(ours) { assertEquals(GitFailure.Conflict, assertFailsWith<GitException> { it.checkout.switchTo("other") }.failure) }
        kgit(ours) { it.checkout.switchTo("other", discardChanges = true) }
        assertEquals(emptyList(), outside.list()!!.toList())
        assertTrue(File(ours, "deep/er/new.txt").isFile && !Files.isSymbolicLink(File(ours, "deep").toPath()))
    }

    @Test
    fun restoring_as_git_restore() = runTest {
        val source = source()
        val ours = copy(source, "ours")
        val theirs = copy(source, "theirs")
        for (at in listOf(ours, theirs)) {
            at.write("README.md", "# mine\n")
            at.write("src/a.txt", "mine\n")
            File(at, "src/gone.txt").delete()
        }
        kgit(ours) { it.checkout.restore("README.md", "src") }
        git(theirs, "restore", "--", "README.md", "src")
        same(ours, theirs)
        val other = git(source, "rev-parse", "other").trim()
        kgit(ours) { it.checkout.restore("src", "shape", from = ObjectId.parse(other)) }
        git(theirs, "restore", "--staged", "--worktree", "--source", other, "--", "src", "shape")
        assertEquals(tree(theirs), tree(ours))
        assertEquals(git(theirs, "ls-files", "-s"), git(ours, "ls-files", "-s"))
        assertEquals(git(theirs, "status", "--porcelain"), git(ours, "status", "--porcelain"))
    }

    @Test
    fun a_remote_branch_makes_one_to_follow_it() = runTest {
        val source = source()
        val ours = File(root, "ours")
        val theirs = File(root, "theirs")
        git(root, "clone", "-q", source.path, ours.name)
        git(root, "clone", "-q", source.path, theirs.name)
        kgit(ours) { it.checkout.switchTo("other") }
        git(theirs, "switch", "-q", "other")
        same(ours, theirs)
        assertEquals(git(theirs, "config", "--get-regexp", "^branch\\."), git(ours, "config", "--get-regexp", "^branch\\."))
    }

    @Test
    fun line_endings_written_as_git_writes_them() = runTest {
        for (autocrlf in listOf("true", "input", "false")) {
            val source = source()
            val ours = File(root, "ours-$autocrlf")
            val theirs = File(root, "theirs-$autocrlf")
            for (at in listOf(ours, theirs)) {
                git(root, "clone", "-q", "--no-checkout", "-c", "core.autocrlf=$autocrlf", source.path, at.name)
            }
            kgit(ours) { it.checkout.switchTo("main") }
            git(theirs, "checkout", "-q", "main")
            same(ours, theirs)
            source.deleteRecursively()
        }
    }
}
