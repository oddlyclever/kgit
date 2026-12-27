package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.Ignores
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/** Each of many `.gitignore` patterns against many paths, as `git check-ignore` decides them. */
class IgnoreByGitTest {
    private val root = Files.createTempDirectory("kgit-ignore").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private val patterns = listOf(
        "*.log", "/root.txt", "build/", "doc/*.txt", "doc/**/*.pdf", "**/cache", "**/cache/", "a/**", "a/**/b", "x?z", "[ab]*", "[!ab]*.c",
        "[a-c]x", "[[:digit:]]*", "\\#hash", "\\!bang", "name\\ ", "foo/*/bar", "*/deep", "**", "dir/**/", "*.[oa]", "[]]", "[!]]x",
        "te*st", "**/a/**/b/**", "abc/**/", "/**/q", "a*b*c", "[\\]]", "[a-]", "*.TXT", "x[", "[[:alpha:][:digit:]]q",
    )

    private val paths = listOf(
        "a.log", "dir/a.log", "root.txt", "sub/root.txt", "build", "build/x.o", "doc/a.txt", "doc/sub/a.txt", "doc/sub/deep/a.pdf", "doc/a.pdf",
        "cache", "src/cache", "src/cache/x", "a/x", "a/b", "a/x/y/b", "xyz", "x/z", "apple", "cat.c", "bat.c", "bx", "dx", "7up", "#hash",
        "!bang", "name ", "foo/1/bar", "foo/1/2/bar", "q/deep", "x/q/deep", "dir/sub/x", "f.o", "f.a", "]", "]x", "test", "teeest",
        "z/a/y/b/w", "abc/d", "q", "w/q", "aXbYc", "a.txt", "a.TXT", "x[", "Aq", "5q",
    )

    private fun git(at: File, vararg arguments: String): Int {
        val process = ProcessBuilder("git", *arguments).directory(at).redirectErrorStream(true).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        }.start()
        process.outputStream.close()
        process.inputStream.readBytes()
        return process.waitFor()
    }

    @Test
    fun patterns_decide_as_git_does() = runTest {
        val at = File(root, "repo")
        at.mkdirs()
        git(at, "init", "-q")
        git(at, "config", "core.ignorecase", "false")
        // Every path as a file, and directories where a path goes through one, so git knows which is which.
        val directories = paths.filter { p -> paths.any { it.startsWith("$p/") } }.toSet() + setOf("build", "cache", "q")
        for (path in paths) {
            val file = File(at, path)
            if (path in directories) file.mkdirs() else {
                file.parentFile.mkdirs()
                file.writeText("x")
            }
        }
        val wrong = ArrayList<String>()
        for (pattern in patterns) {
            File(at, ".gitignore").writeText("$pattern\n")
            val ignores = Ignores(diskStorage(), at.path, "${at.path}/.git", GitLimits(), false, emptyList())
            for (path in paths) {
                val file = File(at, path)
                if (!file.exists()) continue
                // As git, a path in an ignored directory is ignored with it.
                val git = git(at, "check-ignore", "-q", "--no-index", "--", path) == 0
                val parts = path.split('/')
                val ours = (1 until parts.size).any { ignores.ignored(parts.take(it).joinToString("/"), directory = true) } || ignores.ignored(path, file.isDirectory)
                if (git != ours) wrong += "'$pattern' $path: git ${if (git) "ignores" else "does not"}"
            }
        }
        assertEquals(emptyList(), wrong)
    }
}
