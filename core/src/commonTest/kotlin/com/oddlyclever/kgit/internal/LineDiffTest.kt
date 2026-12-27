package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.DiffAlgorithm
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The line diff on random texts: under every algorithm an edit that turns the old text into the new, and under Minimal
 * the shortest one. Myers' is longer where it leaves frequent lines out, by the rule its own test pins.
 */
class LineDiffTest {
    private fun shortest(a: List<String>, b: List<String>): Int {
        val common = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
        return a.size + b.size - 2 * common[0][0]
    }

    @Test
    fun random_texts_get_the_shortest_edit_that_works() {
        val random = Random(11)
        repeat(3000) { round ->
            val alphabet = 1 + random.nextInt(if (round % 3 == 0) 3 else 12)
            val a = List(random.nextInt(40)) { "l${random.nextInt(alphabet)}\n" }
            val b = if (random.nextBoolean()) List(random.nextInt(40)) { "l${random.nextInt(alphabet)}\n" }
            else a.toMutableList().apply { repeat(random.nextInt(6)) { if (isNotEmpty() && random.nextBoolean()) removeAt(random.nextInt(size)) else add(random.nextInt(size + 1), "l${random.nextInt(alphabet)}\n") } }
            for (algorithm in DiffAlgorithm.entries) {
            val diff = LineDiff(a.joinToString("").encodeToByteArray(), b.joinToString("").encodeToByteArray(), algorithm)
            val changes = diff.changes()
            if (algorithm == DiffAlgorithm.Minimal) assertEquals(shortest(a, b), changes.sumOf { it.count1 + it.count2 }, "$algorithm round $round: $a -> $b")
            val rebuilt = ArrayList<String>()
            var at = 0
            for (c in changes) {
                rebuilt += a.subList(at, c.start1)
                rebuilt += b.subList(c.start2, c.start2 + c.count2)
                at = c.start1 + c.count1
            }
            rebuilt += a.subList(at, a.size)
            assertEquals(b, rebuilt, "$algorithm round $round: $a -> $b")
            }
        }
    }

    /**
     * Whether Myers keeps a line that occurs [times] in the new text, on its own among [around] lines changed on each
     * side of it. Without git's rule on frequent lines it always would, as the shortest edit does.
     */
    private fun keeps(around: Int, times: Int, algorithm: DiffAlgorithm = DiffAlgorithm.Myers, beside: String = "u"): Boolean {
        val old = List(around) { "$beside$it" } + "x" + List(around) { "t$it" }
        val new = List(times) { listOf("v$it", "x") }.flatten() + "w" + if (beside == "m") listOf("m${around - 1}") else emptyList()
        fun text(lines: List<String>) = lines.joinToString("") { "$it\n" }.encodeToByteArray()
        val changes = LineDiff(text(old), text(new), algorithm, indentHeuristic = false).changes()
        return changes.none { around in it.start1 until it.start1 + it.count1 }
    }

    @Test
    fun a_frequent_line_among_changed_ones_is_set_aside_as_git_does() {
        // As git 2.56 answers: how often is frequent goes up where the text's length passes a power of four.
        for ((around, often) in listOf(7 to 4, 8 to 8, 31 to 8, 32 to 16, 127 to 16, 128 to 32, 512 to 64)) {
            // 2 * around + 1 lines: 15, 17, 63, 65, 255, 257, 1025.
            assertEquals(true, keeps(around, often - 1), "$around lines each side, ${often - 1} times")
            assertEquals(false, keeps(around, often), "$around lines each side, $often times")
        }
        // The shortest edit is still the shortest.
        assertEquals(true, keeps(32, 40, DiffAlgorithm.Minimal))
        // Too few changed lines around it: six, where it takes seven.
        assertEquals(true, keeps(3, 20))
        // With a line that has its match right beside it, matching it cuts nothing in two.
        assertEquals(true, keeps(32, 40, beside = "m"))
    }
}
