package com.oddlyclever.kgit

import com.oddlyclever.kgit.internal.LineDiff
import com.oddlyclever.kgit.internal.TextMerge
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Merging texts line by line, against `git merge-file` merging the same three, with the histogram diff git's merge
 * uses, in each conflict style: the same text and markers, and the same number of conflicts.
 *
 * Where kgit's histogram diff finds other changed lines than git's, which happens on a few texts, the merges are
 * built on different changes and may rightly differ; those are counted, and only the rest are compared.
 */
class TextMergeByGitTest {
    private val root = Files.createTempDirectory("kgit-text-merge").toRealPath().toFile()

    @AfterTest
    fun after() {
        root.deleteRecursively()
    }

    private val words = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta")

    private fun edited(random: Random, base: List<String>): List<String> {
        val lines = base.toMutableList()
        repeat(random.nextInt(0, 5)) {
            val at = random.nextInt(0, lines.size + 1)
            when (random.nextInt(3)) {
                0 -> lines.add(at, words.random(random))
                1 -> if (at < lines.size) lines.removeAt(at)
                else -> if (at < lines.size) lines[at] = words.random(random) + " " + random.nextInt(100)
            }
        }
        return lines
    }

    /** git's changed lines from [from] to [to], as `-start,count +start,count` hunks. */
    private fun gitChanges(from: String, to: String): String {
        val process = ProcessBuilder("git", "diff", "--no-index", "--histogram", "--no-indent-heuristic", "-U0", from, to).directory(root).apply {
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        }.start()
        val out = process.inputStream.readBytes().decodeToString()
        process.waitFor()
        return out.lines().filter { it.startsWith("@@") }.joinToString(" ") { it.substringAfter("@@ ").substringBefore(" @@") }
    }

    private fun kgitChanges(from: String, to: String): String =
        LineDiff(File(root, from).readBytes(), File(root, to).readBytes(), DiffAlgorithm.Histogram, indentHeuristic = false).changes().joinToString(" ") { c ->
            fun range(start: Int, count: Int) = when (count) {
                0 -> "$start,0"
                1 -> "${start + 1}"
                else -> "${start + 1},$count"
            }
            "-${range(c.start1, c.count1)} +${range(c.start2, c.count2)}"
        }

    @Test
    fun random_texts_merge_as_git_merges_them() {
        val random = Random(20261215)
        var conflicted = 0
        var compared = 0
        for (case in 0 until 400) {
            val base = List(random.nextInt(0, 25)) { words.random(random) }
            val ours = edited(random, base)
            val theirs = edited(random, base)
            fun text(lines: List<String>) = lines.joinToString("") { "$it\n" }
            File(root, "base").writeText(text(base))
            File(root, "ours").writeText(text(ours))
            File(root, "theirs").writeText(text(theirs))
            if (gitChanges("base", "ours") != kgitChanges("base", "ours") || gitChanges("base", "theirs") != kgitChanges("base", "theirs")) continue
            compared++
            for ((style, flag) in listOf(ConflictStyle.Merge to null, ConflictStyle.Diff3 to "--diff3", ConflictStyle.ZealousDiff3 to "--zdiff3")) {
                val arguments = listOfNotNull("git", "merge-file", "-p", "--diff-algorithm=histogram", flag, "-L", "HEAD", "-L", "base", "-L", "topic", "ours", "base", "theirs")
                val process = ProcessBuilder(arguments).directory(root).redirectErrorStream(false).apply {
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                }.start()
                val expected = process.inputStream.readBytes().decodeToString()
                val conflicts = process.waitFor()
                val merge = TextMerge(text(base).encodeToByteArray(), text(ours).encodeToByteArray(), text(theirs).encodeToByteArray(), DiffAlgorithm.Histogram, style)
                val actual = merge.text("HEAD", "base", "topic").decodeToString()
                assertEquals(expected, actual, "case $case, $style:\nbase:\n${text(base)}\nours:\n${text(ours)}\ntheirs:\n${text(theirs)}")
                assertEquals(conflicts, merge.regions.count { it.conflict }, "case $case, $style: conflicts")
                if (conflicts > 0) conflicted++
            }
        }
        // Nearly all were compared, and enough of them conflicted for the markers to have been compared.
        check(compared >= 360) { "Only $compared of 400 had the same changed lines as git's" }
        check(conflicted > 100) { "Only $conflicted merges conflicted" }
        println("$compared of 400 compared, $conflicted merges with conflicts")
    }
}
