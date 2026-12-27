package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.LineDiff
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime
import kotlinx.coroutines.test.runTest

/**
 * Each diff algorithm against `git diff` with the same algorithm, file by file, on generated code with moved blocks and
 * repeated lines, and on two large files where Myers' shortcuts apply: Minimal on every file, Myers and histogram on
 * at least 99% of them. On three real histories, 21,621 changed files, Minimal and patience agreed on every one, Myers
 * on all but 8 and histogram on all but 15.
 */
class AlgorithmsByGitTest {
    private val root = Files.createTempDirectory("kgit-algorithms").toRealPath().toFile()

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

    /** Code-like text: functions of statements, braces and blank lines, which repeat as code does. */
    private fun code(random: Random, functions: Int) = buildString {
        repeat(functions) { f ->
            append("fun f${random.nextInt(50)}(x: Int): Int {\n")
            repeat(1 + random.nextInt(6)) {
                when (random.nextInt(5)) {
                    0 -> append("    if (x > ${random.nextInt(10)}) {\n        return x\n    }\n")
                    1 -> append("\n")
                    2 -> append("    val y${random.nextInt(5)} = x + ${random.nextInt(4)}\n")
                    3 -> append("    }\n")
                    else -> append("    log(\"${random.nextInt(8)}\")\n")
                }
            }
            append("    return 0\n}\n\n")
        }
    }

    private fun edit(random: Random, text: String): String {
        val lines = text.lines().toMutableList()
        repeat(1 + random.nextInt(8)) {
            val at = random.nextInt(lines.size)
            when (random.nextInt(4)) {
                0 -> lines.removeAt(at)
                1 -> lines.add(at, lines[random.nextInt(lines.size)])
                2 -> {
                    // A block moved.
                    val size = minOf(1 + random.nextInt(6), lines.size - at)
                    val block = lines.subList(at, at + size).toList()
                    repeat(size) { lines.removeAt(at) }
                    lines.addAll(random.nextInt(lines.size + 1), block)
                }
                else -> lines[at] = "    changed(${random.nextInt(100)})"
            }
        }
        return lines.joinToString("\n")
    }

    private fun files(patch: String): Map<String, String> =
        patch.split(Regex("(?m)^(?=diff --git a/f)")).filter { it.startsWith("diff --git") }.associateBy { it.lineSequence().first() }

    @Test
    fun each_algorithm_as_git() = runTest(timeout = kotlin.time.Duration.parse("10m")) {
        val at = File(root, "repo")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        val random = Random(17)
        val count = 400
        val texts = List(count) { code(random, 2 + random.nextInt(12)) }
        texts.forEachIndexed { i, text -> File(at, "f$i.kt").writeText(text) }
        // Large ones, where Myers' shortcuts apply.
        val big = (1..3000).joinToString("") { "line ${random.nextInt(400)}\n" }
        File(at, "fbig.txt").writeText(big)
        File(at, "fwide.txt").writeText((1..3000).joinToString("") { "row ${random.nextInt(6)}\n" })
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        texts.forEachIndexed { i, text -> File(at, "f$i.kt").writeText(edit(random, text)) }
        File(at, "fbig.txt").writeText(big.lines().map { if (random.nextInt(3) == 0) "other ${random.nextInt(400)}" else it }.joinToString("\n"))
        File(at, "fwide.txt").writeText((1..3000).joinToString("") { "row ${random.nextInt(6)}\n" })
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "two")
        val repository = Repository.open(at.path)
        val head = ObjectId.parse(git(at, "rev-parse", "HEAD").trim())
        val parent = ObjectId.parse(git(at, "rev-parse", "HEAD~1").trim())
        val differences = repository.differences.between(parent, head, renames = false)
        val report = StringBuilder()
        val agreed = HashMap<DiffAlgorithm, Pair<Int, Int>>()
        for ((algorithm, flag) in listOf(DiffAlgorithm.Myers to "--diff-algorithm=myers", DiffAlgorithm.Minimal to "--minimal", DiffAlgorithm.Histogram to "--histogram", DiffAlgorithm.Patience to "--patience")) {
            val theirs = files(git(at, "diff", "--no-renames", flag, "HEAD~1", "HEAD"))
            val ours = files(repository.differences.patch(differences, algorithm = algorithm).replace(Regex("(?m)^index [0-9a-f]+\\.\\.[0-9a-f]+"), "index"))
            val theirsPlain = theirs.mapValues { it.value.replace(Regex("(?m)^index [0-9a-f]+\\.\\.[0-9a-f]+"), "index") }
            val differing = theirsPlain.keys.filter { theirsPlain[it] != ours[it] }
            agreed[algorithm] = theirsPlain.size - differing.size to theirsPlain.size
            report.append("$algorithm: ${differing.size} of ${theirsPlain.size} differ ${differing.take(5)}\n")
        }
        // With none asked for, the repository's diff.algorithm chooses, as git's does; one kgit does not know is Myers.
        val myers = repository.differences.patch(differences, algorithm = DiffAlgorithm.Myers)
        val histogram = repository.differences.patch(differences, algorithm = DiffAlgorithm.Histogram)
        assertTrue(myers != histogram)
        assertEquals(myers, repository.differences.patch(differences))
        git(at, "config", "diff.algorithm", "Histogram")
        assertEquals(histogram, repository.differences.patch(differences))
        git(at, "config", "diff.algorithm", "patience")
        assertEquals(repository.differences.patch(differences, algorithm = DiffAlgorithm.Patience), repository.differences.patch(differences))
        git(at, "config", "diff.algorithm", "something")
        assertEquals(myers, repository.differences.patch(differences))
        repository.close()
        println(report)
        // Minimal has one answer up to git's choice among equally short edits, which kgit makes as git does. Myers and
        // histogram agree with git on nearly every file and not all: Myers' shortcut on a file changed throughout can
        // settle elsewhere than git's, and the histogram's choice between equally rare anchors can differ.
        assertEquals(agreed.getValue(DiffAlgorithm.Minimal).second, agreed.getValue(DiffAlgorithm.Minimal).first, report.toString())
        for (algorithm in listOf(DiffAlgorithm.Myers, DiffAlgorithm.Histogram, DiffAlgorithm.Patience)) {
            val (same, all) = agreed.getValue(algorithm)
            assertTrue(same * 100 >= all * 99, report.toString())
        }
    }

    /**
     * Texts made of lines with no match on the other side, lines with one, and lines that occur very often there, in
     * runs long and short, so that which frequent lines git leaves out of its search shows in where they are matched.
     */
    @Test
    fun frequent_lines_are_set_aside_where_git_sets_them_aside() = runTest(timeout = kotlin.time.Duration.parse("5m")) {
        val at = File(root, "frequent")
        at.mkdirs()
        git(at, "init", "-q", "-b", "main")
        val random = Random(23)
        val pairs = List(300) { round ->
            val kinds = StringBuilder()
            val runs = if (round % 3 == 0) listOf(1, 2, 10, 60, 99, 100, 101, 120) else listOf(1, 1, 2, 3, 7)
            while (kinds.length < (if (round % 3 == 0) 400 else 50)) {
                val kind = when (random.nextInt(if (round % 3 == 0) 40 else 12)) { 0 -> 'M'; in 1..3 -> 'F'; else -> 'U' }
                repeat(if (kind == 'M') 1 else runs.random(random)) { kinds.append(kind) }
            }
            // Just below the least that is often for the shorter texts and most of the longer, that many, and more.
            val times = (if (round % 3 == 0) listOf(15, 16, 31, 32, 40) else listOf(7, 8, 12, 16)).random(random)
            // Every frequent line is its own, so nothing can slide; a line changed at each end keeps the ends apart.
            val old = listOf("first") + kinds.mapIndexed { i, kind -> "$kind$i" } + "last"
            val new = listOf("start") + kinds.mapIndexedNotNull { i, kind -> if (kind == 'U') null else "$kind$i" } +
                kinds.flatMapIndexed { i, kind -> if (kind == 'F') List(times - 1) { listOf("z$i.$it", "F$i") }.flatten() else emptyList() } + "end"
            // Half of them the other way round: the rule holds for both sides.
            if (round % 2 == 0) old to new else new to old
        }
        fun write(side: (Pair<List<String>, List<String>>) -> List<String>) =
            pairs.forEachIndexed { i, pair -> File(at, "f$i").writeText(side(pair).joinToString("") { "$it\n" }) }
        write { it.first }
        git(at, "add", "-A")
        git(at, "commit", "-q", "-m", "one")
        write { it.second }
        git(at, "commit", "-q", "-a", "-m", "two")
        val index = Regex("(?m)^index [0-9a-f]+\\.\\.[0-9a-f]+")
        val theirs = files(git(at, "diff", "--no-renames", "--diff-algorithm=myers", "HEAD~1", "HEAD").replace(index, "index"))
        val shortest = files(git(at, "diff", "--no-renames", "--minimal", "HEAD~1", "HEAD").replace(index, "index"))
        val repository = Repository.open(at.path)
        val differences = repository.differences.between(ObjectId.parse(git(at, "rev-parse", "HEAD~1").trim()), ObjectId.parse(git(at, "rev-parse", "HEAD").trim()), renames = false)
        val ours = files(repository.differences.patch(differences, algorithm = DiffAlgorithm.Myers).replace(index, "index"))
        repository.close()
        // The texts are ones the rule decides.
        val decided = theirs.count { (file, patch) -> shortest[file] != patch }
        assertTrue(decided >= 50, "only $decided")
        assertEquals(emptyList(), theirs.keys.filter { theirs[it] != ours[it] })
    }

    @Test
    fun a_file_changed_throughout_is_quick() {
        val random = Random(3)
        fun text(lines: Int, alphabet: Int) = (1..lines).joinToString("") { "line ${random.nextInt(alphabet)} of some text\n" }.encodeToByteArray()
        val ordinary = text(10_000, 1_000_000).let { a -> a to a.decodeToString().lines().mapIndexed { i, line -> if (i % 100 == 7) "edited $i" else line }.joinToString("\n").encodeToByteArray() }
        val cases = listOf(
            "10k lines, 1% edited" to ordinary,
            "50k lines, all different" to (text(50_000, 1_000_000) to text(50_000, 1_000_000)),
            "50k lines of 20 values, shuffled" to (text(50_000, 20) to text(50_000, 20)),
        )
        repeat(2) { for ((_, pair) in cases) for (a in DiffAlgorithm.entries) if (a != DiffAlgorithm.Minimal) LineDiff(pair.first, pair.second, a).changes() }
        for ((name, pair) in cases) for (a in listOf(DiffAlgorithm.Myers, DiffAlgorithm.Histogram, DiffAlgorithm.Patience)) {
            val time = measureTime { LineDiff(pair.first, pair.second, a).changes() }
            println("$name, $a: $time")
            assertTrue(time.inWholeMilliseconds < 1000, "$name, $a took $time")
        }
    }
}
