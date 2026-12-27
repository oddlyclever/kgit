package com.oddlyclever.kgit

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** Differences against `git diff`: which files, renames among them, and the patch to the byte. */
class DiffByGitTest {
    private val root = Files.createTempDirectory("kgit-diff").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private fun git(at: File, vararg arguments: String, input: String? = null): String {
        val process = ProcessBuilder("git", "-c", "core.quotepath=true", "-c", "diff.noprefix=false", "-c", "color.ui=false", *arguments).directory(at).redirectErrorStream(false).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_AUTHOR_NAME"] = "A"
            environment()["GIT_AUTHOR_EMAIL"] = "a@example.com"
            environment()["GIT_COMMITTER_NAME"] = "C"
            environment()["GIT_COMMITTER_EMAIL"] = "c@example.com"
        }.start()
        if (input != null) process.outputStream.use { it.write(input.toByteArray()) } else process.outputStream.close()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        val error = process.errorStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} in $at:\n$output$error" }
        return output
    }

    private fun File.write(path: String, text: String) = File(this, path).also { it.parentFile.mkdirs(); it.writeText(text) }
    private fun File.writeBytes(path: String, bytes: ByteArray) = File(this, path).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }

    private fun code(functions: Int, change: (Int) -> String? = { null }) = buildString {
        for (f in 0 until functions) {
            append("int function$f(int x) {\n")
            append("    if (x > $f) {\n")
            append("        return x * $f;\n")
            append("    }\n")
            change(f)?.let { append(it) }
            append("    return 0;\n")
            append("}\n\n")
        }
    }

    private fun repository(): Pair<File, Pair<String, String>> {
        val at = File(root, "repo")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        val random = Random(5)
        val long = (1..300).joinToString("") { "line $it ${random.nextInt(1000)}\n" }
        at.write("src/code.c", code(12))
        at.write("src/blocks.c", code(4))
        at.write("long.txt", long)
        at.write("moved/same.txt", "the same contents, moved\nacross two lines\n")
        at.write("moved/similar.txt", (1..20).joinToString("") { "similar line $it\n" })
        at.write("gone.txt", "gone\n")
        at.write("tail.txt", "no newline at the end")
        at.writeBytes("data.bin", byteArrayOf(1, 2, 0, 3, 4))
        at.write("mode.sh", "echo\n")
        at.write("crlf.txt", "one\r\ntwo\r\nthree\r\n")
        at.write("naïve.txt", "unicode name\n")
        Files.createSymbolicLink(File(at, "link").toPath(), File("long.txt").toPath())
        at.write("becomes-link", "a file\n")
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        val first = git(at, "rev-parse", "HEAD").trim()

        at.write("src/code.c", code(12) { f -> if (f % 4 == 1) "    log($f);\n" else null }.replace("return x * 7;", "return x * 70;"))
        // A block added inside, where sliding decides which braces the hunk shows.
        at.write("src/blocks.c", code(4).replace("    return 0;\n}\n\nint function2", "    return 0;\n}\n\nint helper(void) {\n    return 1;\n}\n\nint function2"))
        val lines = long.lines().filter(String::isNotEmpty).toMutableList()
        for (i in listOf(5, 6, 50, 120, 121, 122, 200, 299)) lines[i] = "changed ${lines[i]}"
        lines.add(150, "inserted")
        lines.removeAt(80)
        at.write("long.txt", lines.joinToString("") { "$it\n" })
        File(at, "elsewhere").mkdirs()
        check(File(at, "moved/same.txt").renameTo(File(at, "elsewhere/same.txt")))
        File(at, "moved/similar.txt").delete()
        at.write("elsewhere/similar.txt", (1..20).joinToString("") { if (it == 10) "a changed line\n" else "similar line $it\n" })
        File(at, "gone.txt").delete()
        at.write("tail.txt", "no newline at the end, still")
        at.writeBytes("data.bin", byteArrayOf(1, 2, 0, 3, 5))
        File(at, "mode.sh").setExecutable(true)
        at.write("crlf.txt", "one\r\ntwo, changed\r\nthree\r\n")
        at.write("naïve.txt", "unicode name, changed\n")
        at.write("added.txt", "new\n")
        at.write("empty.txt", "")
        File(at, "becomes-link").delete()
        Files.createSymbolicLink(File(at, "becomes-link").toPath(), File("long.txt").toPath())
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "two")
        val second = git(at, "rev-parse", "HEAD").trim()
        return at to (first to second)
    }

    private fun nameStatus(differences: List<FileDifference>) = differences.joinToString("\n") {
        when (it.kind) {
            DifferenceKind.Renamed -> "R${it.similarity.toString().padStart(3, '0')}\t${it.oldPath}\t${it.newPath}"
            DifferenceKind.Copied -> "C${it.similarity.toString().padStart(3, '0')}\t${it.oldPath}\t${it.newPath}"
            DifferenceKind.Added -> "A\t${it.newPath}"
            DifferenceKind.Removed -> "D\t${it.oldPath}"
            DifferenceKind.Modified -> "M\t${it.newPath}"
            DifferenceKind.TypeChanged -> "T\t${it.newPath}"
        }
    }

    @Test
    fun ids_are_as_long_as_git_shows_them() = runTest {
        // Enough packed objects that git shows more than seven digits by default.
        val at = File(root, "large")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        val stream = buildString {
            append("commit refs/heads/main\ncommitter C <c@example.com> 1700000000 +0000\ndata 5\nmany\n\n")
            for (i in 0 until 17_000) {
                val text = "file $i\n"
                append("M 100644 inline f/$i.txt\ndata ${text.length}\n$text\n")
            }
        }
        git(at, "fast-import", "--quiet", input = stream)
        git(at, "checkout", "-q", "-f", "main")
        at.write("f/7.txt", "changed\n")
        git(at, "commit", "-q", "-am", "change")
        val repository = Repository.open(at.path)
        val (first, second) = git(at, "rev-parse", "HEAD~1", "HEAD").trim().lines().map(ObjectId::parse)
        // That this repository is one git shows more than seven digits for.
        assertTrue(git(at, "diff", "HEAD~1", "HEAD").lines().first { it.startsWith("index ") }.removePrefix("index ").substringBefore("..").length > 7)
        for (setting in listOf(null, "auto", "12", "4", "no")) {
            if (setting != null) git(at, "config", "core.abbrev", setting)
            val ours = Repository.open(at.path).let { r -> r.differences.patch(r.differences.between(first, second)).also { r.close() } }
            assertEquals(git(at, "diff", "HEAD~1", "HEAD"), ours, "core.abbrev $setting")
        }
        // A merge's conflict labels name the base as git does.
        git(at, "config", "core.abbrev", "auto")
        git(at, "checkout", "-q", "-b", "topic")
        at.write("f/9.txt", "topic\n")
        git(at, "commit", "-q", "-am", "topic")
        git(at, "checkout", "-q", "main")
        at.write("f/9.txt", "main\n")
        git(at, "commit", "-q", "-am", "main")
        val twin = File(root, "large-git")
        check(ProcessBuilder("cp", "-a", at.path, twin.path).start().waitFor() == 0)
        val merged = Repository.open(at.path).let { r ->
            r.merges.merge("topic", MergeOptions(conflictStyle = ConflictStyle.Diff3, committer = Person("C", "c@example.com", kotlin.time.Instant.fromEpochSeconds(1_700_000_100)))).also { r.close() }
        }
        assertTrue(merged is MergeResult.Conflicted)
        val process = ProcessBuilder("git", "-c", "merge.conflictStyle=diff3", "merge", "topic").directory(twin).apply {
            environment().keys.removeIf { it.startsWith("GIT_") }
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            environment()["GIT_COMMITTER_NAME"] = "C"
            environment()["GIT_COMMITTER_EMAIL"] = "c@example.com"
        }.start()
        process.outputStream.close()
        process.inputStream.readBytes()
        process.waitFor()
        assertEquals(File(twin, "f/9.txt").readText(), File(at, "f/9.txt").readText())
        assertTrue(File(at, "f/9.txt").readText().lines().first { it.startsWith("|||||||") }.substringAfter(' ').length > 7)
        repository.close()
    }

    @Test
    fun between_commits_as_git_diff() = runTest {
        val (at, commits) = repository()
        val (first, second) = commits
        val repository = Repository.open(at.path)
        val differences = repository.differences.between(ObjectId.parse(first), ObjectId.parse(second))
        assertEquals(git(at, "diff", "--name-status", "-M", "-z", first, second).split('\u0000').filter(String::isNotEmpty).let { parts ->
            buildList {
                var i = 0
                while (i < parts.size) {
                    val status = parts[i++]
                    add(if (status.startsWith("R")) "$status\t${parts[i++]}\t${parts[i++]}" else "$status\t${parts[i++]}")
                }
            }.joinToString("\n")
        }, nameStatus(differences))
        assertEquals(git(at, "diff", "-M", first, second), repository.differences.patch(differences))
        // And without renames.
        assertEquals(git(at, "diff", "--no-renames", first, second), repository.differences.patch(repository.differences.between(ObjectId.parse(first), ObjectId.parse(second), renames = false)))
        // From nothing, as for a first commit.
        assertEquals(git(at, "diff", "4b825dc642cb6eb9a060e54bf8d69288fbee4904", first), repository.differences.patch(repository.differences.between(null, ObjectId.parse(first))))
        repository.close()
    }

    @Test
    fun the_patch_applies() = runTest {
        val (at, commits) = repository()
        val (first, second) = commits
        val repository = Repository.open(at.path)
        val patch = repository.differences.patch(repository.differences.between(ObjectId.parse(first), ObjectId.parse(second)))
        repository.close()
        val other = File(root, "other")
        git(root, "clone", "-q", at.path, other.name)
        git(other, "checkout", "-q", first)
        // A binary file is named in the patch and not given, so git applies the rest, and the file is copied.
        git(other, "apply", "--check", "--exclude=data.bin", "-", input = patch)
        git(other, "apply", "--exclude=data.bin", "-", input = patch)
        File(at, "data.bin").copyTo(File(other, "data.bin"), overwrite = true)
        git(other, "add", "-A")
        assertEquals(git(at, "rev-parse", "$second^{tree}"), git(other, "write-tree"))
    }

    @Test
    fun staged_and_unstaged_as_git_diff() = runTest {
        val (at, _) = repository()
        at.write("src/code.c", code(12).replace("return x * 3;", "return x * 33;"))
        git(at, "add", "src/code.c")
        at.write("src/code.c", code(12).replace("return x * 3;", "return x * 333;"))
        at.write("added.txt", "new, changed in the working tree\n")
        File(at, "long.txt").delete()
        check(File(at, "elsewhere/same.txt").renameTo(File(at, "staged-rename.txt")))
        git(at, "add", "-A", "--", "elsewhere/same.txt", "staged-rename.txt")
        val repository = Repository.open(at.path)
        assertEquals(git(at, "diff", "--cached", "-M"), repository.differences.patch(repository.differences.staged()))
        assertEquals(git(at, "diff", "-M"), repository.differences.patch(repository.differences.unstaged()))
        assertEquals(git(at, "diff", "--", "src"), repository.differences.patch(repository.differences.unstaged(listOf("src"))))
        repository.close()
    }

    @Test
    fun hunks_as_git_slides_them() = runTest {
        // Many small random edits to text of repeated lines, where where a hunk goes is a choice.
        val random = Random(17)
        val at = File(root, "random")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        val pool = listOf("{", "}", "", "    x();", "    y();", "        z();", "return;", "if (a) {", "} else {", "// note")
        var text = (1..400).map { pool[random.nextInt(pool.size)] }
        at.write("f.txt", text.joinToString("") { "$it\n" })
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "0")
        for (round in 1..12) {
            val lines = text.toMutableList()
            repeat(random.nextInt(1, 12)) {
                when (random.nextInt(3)) {
                    0 -> lines.add(random.nextInt(lines.size + 1), pool[random.nextInt(pool.size)])
                    1 -> if (lines.isNotEmpty()) lines.removeAt(random.nextInt(lines.size))
                    else -> if (lines.isNotEmpty()) lines[random.nextInt(lines.size)] = pool[random.nextInt(pool.size)]
                }
            }
            text = lines
            at.write("f.txt", text.joinToString("") { "$it\n" })
            git(at, "add", "-A")
            git(at, "commit", "-q", "-m", "$round")
            val repository = Repository.open(at.path)
            val head = repository.resolve("HEAD")
            val parent = repository.objects.commit(head).parents.single()
            assertEquals(git(at, "diff", "HEAD~1", "HEAD"), repository.differences.patch(repository.differences.between(parent, head)), "round $round")
            repository.close()
        }
    }
}
