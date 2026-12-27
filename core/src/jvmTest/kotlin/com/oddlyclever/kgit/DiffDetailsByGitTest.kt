package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Copies, word differences, the function lines of git's built-in and configured drivers, and drivers git would run as
 * programs, against `git diff` doing the same over the same repository.
 */
class DiffDetailsByGitTest {
    private val root = Files.createTempDirectory("kgit-diff-details").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String): String {
        val process = ProcessBuilder("git", "-c", "core.quotepath=true", "-c", "color.ui=false", "-c", "core.abbrev=40", *arguments).directory(at).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A"
            environment()["GIT_AUTHOR_EMAIL"] = "a@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C"
            environment()["GIT_COMMITTER_EMAIL"] = "c@example.com"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val error = process.errorStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}:\n$output$error" }
        return output
    }

    private fun repository(name: String): File = File(root, name).also {
        it.mkdirs()
        git(it, "init", "-q", "-b", "main")
        git(it, "config", "core.abbrev", "40")
    }

    private fun commit(at: File, message: String) {
        git(at, "add", "-A")
        git(at, "commit", "-q", "--allow-empty", "-m", message)
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun id(at: File, name: String) = ObjectId.parse(git(at, "rev-parse", name).trim())

    @Test
    fun copiesAreFoundAsGitFindsThem() = runTest {
        val at = repository("copies")
        at.write("a.txt", (1..40).joinToString("") { "$it\n" })
        at.write("d.txt", (100..140).joinToString("") { "$it\n" })
        at.write("u.txt", (200..240).joinToString("") { "$it\n" })
        at.write("m.txt", (300..340).joinToString("") { "$it\n" })
        at.write("dir/deep.txt", (400..440).joinToString("") { "$it\n" })
        commit(at, "one")
        at.write("a.txt", (1..40).joinToString("") { "$it\n" } + "extra\n")
        at.write("b.txt", (1..40).joinToString("") { "$it\n" } + "copied\n")
        at.write("e.txt", (100..140).joinToString("") { "$it\n" })
        at.write("f.txt", (100..140).joinToString("") { "$it\n" })
        File(at, "d.txt").delete()
        at.write("v.txt", (200..240).joinToString("") { "$it\n" })
        at.write("m.txt", (300..338).joinToString("") { "$it\n" })
        at.write("n.txt", (300..340).joinToString("") { "$it\n" } + "z\n")
        at.write("other/deep.txt", (400..440).joinToString("") { "$it\n" } + "more\n")
        commit(at, "two")
        val repository = Repository.open(at.path)
        try {
            val old = id(at, "HEAD~1")
            val new = id(at, "HEAD")
            val cases = listOf(
                listOf("-M") to Triple(CopyDetection.None, 50, true),
                listOf("-C") to Triple(CopyDetection.Changed, 50, true),
                listOf("-C", "-C") to Triple(CopyDetection.All, 50, true),
                listOf("-C30%") to Triple(CopyDetection.Changed, 30, true),
                listOf("-C", "-C", "-M90%", "-C90%") to Triple(CopyDetection.All, 90, true),
                listOf("--no-renames") to Triple(CopyDetection.None, 50, false),
            )
            for ((flags, expected) in cases) {
                val (copies, similarity, renames) = expected
                val ours = repository.differences.between(old, new, renames = renames, copies = copies, similarity = similarity)
                val theirs = git(at, "diff", *flags.toTypedArray(), "HEAD~1", "HEAD")
                assertEquals(theirs, repository.differences.patch(ours), "git diff ${flags.joinToString(" ")}")
            }
            // With none asked for, `diff.renames = copies` looks among changed files, as git's diff does.
            git(at, "config", "diff.renames", "copies")
            assertEquals(git(at, "diff", "HEAD~1", "HEAD"), repository.differences.patch(repository.differences.between(old, new)))
        } finally {
            repository.close()
        }
    }

    private fun porcelain(output: String): List<String> =
        output.split(Regex("(?m)^(?=@@ )")).drop(1).map { it }

    @Test
    fun wordsAreToldAsGitTellsThem() = runTest {
        val at = repository("words")
        val random = Random(5)
        val vocabulary = listOf("alpha", "beta", "gamma", "x", "=", "foo(bar,", "baz);", "if", "(a", "&&", "b)", "{", "}", "return", "1;")
        fun line() = (1..random.nextInt(1, 9)).joinToString(if (random.nextInt(5) == 0) "  " else " ") { vocabulary[random.nextInt(vocabulary.size)] }
        val texts = List(60) { (1..random.nextInt(3, 25)).joinToString("") { if (random.nextInt(9) == 0) "\n" else line() + "\n" } }
        texts.forEachIndexed { i, text -> at.write("w$i.txt", text) }
        at.write("tail.txt", "one two\nthree four")
        commit(at, "one")
        texts.forEachIndexed { i, text ->
            at.write("w$i.txt", text.lines().joinToString("\n") { line ->
                when (random.nextInt(6)) {
                    0 -> line.split(' ').map { if (random.nextInt(3) == 0) vocabulary[random.nextInt(vocabulary.size)] else it }.joinToString(" ")
                    1 -> line.replace(" ", "\t")
                    2 -> line + " " + vocabulary[random.nextInt(vocabulary.size)]
                    3 -> ""
                    else -> line
                }
            })
        }
        at.write("tail.txt", "one TWO\nthree four five")
        commit(at, "two")
        val repository = Repository.open(at.path)
        try {
            val differences = repository.differences.between(id(at, "HEAD~1"), id(at, "HEAD"))
            val differing = ArrayList<String>()
            for (regex in listOf(null, "[a-z]+|[^[:space:]]", "[^[:space:]()]+")) {
                for (d in differences) {
                    val flags = listOfNotNull("--word-diff=porcelain", regex?.let { "--word-diff-regex=$it" })
                    val theirs = porcelain(git(at, "diff", *flags.toTypedArray(), "HEAD~1", "HEAD", "--", d.newPath!!))
                    val ours = repository.differences.words(d, regex = regex).hunks.map { it.header + "\n" + it.porcelain }
                    if (theirs != ours) differing += "${d.newPath} with ${regex ?: "white space"}"
                }
            }
            assertEquals(emptyList(), differing.toList())
            // The repository's diff.wordRegex when none is given.
            git(at, "config", "diff.wordRegex", "[a-z]+|[^[:space:]]")
            val d = differences.first()
            assertEquals(
                porcelain(git(at, "diff", "--word-diff=porcelain", "HEAD~1", "HEAD", "--", d.newPath!!)),
                repository.differences.words(d).hunks.map { it.header + "\n" + it.porcelain },
            )
        } finally {
            repository.close()
        }
    }

    private val languages = listOf(
        "java.java", "kotlin.kt", "python.py", "cpp.cpp", "golang.go", "rust.rs", "ruby.rb", "bash.sh", "css.css",
        "markdown.md", "html.html", "php.php", "csharp.cs", "perl.pl", "tex.tex", "objc.m",
    )

    @Test
    fun functionLinesAreGitsForEachBuiltInDriver() = runTest {
        val at = repository("functions")
        at.write(".gitattributes", languages.joinToString("") { "*.${it.substringAfter('.')} diff=${it.substringBefore('.')}\n" })
        val samples = languages.associateWith { javaClass.getResource("/functions/$it")!!.readText() }
        samples.forEach { (name, text) -> at.write(name, text) }
        commit(at, "one")
        for (step in listOf(3, 4, 7)) {
            samples.forEach { (name, text) -> at.write(name, text.lines().mapIndexed { i, line -> if (i % step == step - 1) "$line // $step" else line }.joinToString("\n")) }
            commit(at, "step $step")
            val repository = Repository.open(at.path)
            try {
                val differences = repository.differences.between(id(at, "HEAD~1"), id(at, "HEAD"))
                for (context in listOf(0, 1, 3)) {
                    assertEquals(git(at, "diff", "-U$context", "HEAD~1", "HEAD"), repository.differences.patch(differences, context = context), "step $step, context $context")
                }
            } finally {
                repository.close()
            }
        }
    }

    @Test
    fun configuredFunctionLinesAndDrivers() = runTest {
        val at = repository("drivers")
        at.write(".gitattributes", "*.ext diff=mine\n*.old diff=basic\n*.up diff=upper\n*.bin diff=opaque\n*.nope diff=absent\n")
        at.write("a.ext", "== Heading one ==\ntext\nmore\nlines\n\n== Heading two ==\nbody\nbody two\nend\n")
        at.write("b.old", "section one\ntext\nmore\nlines\nsection two\nbody\nbody two\nend\n")
        at.write("c.up", "hello world\nsecond line\nthird\n")
        at.write("d.bin", "plain text\nsecond\n")
        at.write("e.nope", "plain\nsecond\n")
        commit(at, "one")
        at.write("a.ext", "== Heading one ==\ntext\nmore\nlines\n\n== Heading two ==\nbody\nbody 2\nend\n")
        at.write("b.old", "section one\ntext\nmore\nlines\nsection two\nbody\nbody 2\nend\n")
        at.write("c.up", "hello there world\nsecond line\nthird\n")
        at.write("d.bin", "plain text\nsecond changed\n")
        at.write("e.nope", "plain\nsecond changed\n")
        commit(at, "two")
        git(at, "config", "diff.mine.xfuncname", "^== (.*) ==$")
        git(at, "config", "diff.basic.funcname", "^section \\([a-z]*\\)")
        git(at, "config", "diff.upper.textconv", "tr a-z A-Z <")
        git(at, "config", "diff.opaque.binary", "true")
        git(at, "config", "diff.absent.textconv", "tr a-z A-Z <")
        val repository = Repository.open(at.path)
        try {
            val upper = TextConverter { _, bytes -> bytes.decodeToString().uppercase().encodeToByteArray() }
            val drivers = DiffDrivers(textconv = mapOf("upper" to upper, "absent" to upper))
            val differences = repository.differences.between(id(at, "HEAD~1"), id(at, "HEAD"))
            assertEquals(git(at, "diff", "-U1", "HEAD~1", "HEAD"), repository.differences.patch(differences, context = 1, drivers = drivers))
            // Without a converter for a driver git would run, the file is compared as it is, and the result says so.
            val nope = differences.single { it.newPath == "e.nope" }
            val bare = repository.differences.lines(nope)
            assertEquals("absent", bare.missingDriver)
            assertEquals(git(at, "diff", "--no-textconv", "HEAD~1", "HEAD", "--", "e.nope"), repository.differences.patch(listOf(nope)))
            assertNull(repository.differences.lines(nope, drivers = drivers).missingDriver)
            assertTrue(repository.differences.lines(differences.single { it.newPath == "d.bin" }).binary)
        } finally {
            repository.close()
        }
    }
}
