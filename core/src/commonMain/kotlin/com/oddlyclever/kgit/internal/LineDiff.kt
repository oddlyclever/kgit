package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.DiffAlgorithm

/**
 * Which lines differ between two texts, then each run of changed lines slid to where a reader expects it. A run that
 * can move lines up with a change on the other side; otherwise it goes where the indentation around it reads best, the
 * heuristic git has used by default since version 2.14 (M. Haggerty's "diff slider" measurements).
 *
 * The lines that differ are found by [algorithm]:
 * - [DiffAlgorithm.Minimal]: the shortest edit, by Myers' algorithm (E. W. Myers, "An O(ND) Difference Algorithm and
 *   Its Variations", 1986) in its linear-space form. Lines that occur nowhere on the other side are set aside first,
 *   since no shortest edit keeps them, which leaves a text changed throughout almost nothing to search.
 * - [DiffAlgorithm.Myers]: the same, with git's two shortcuts, after which the edit can be longer than the shortest. A
 *   line that occurs very often on the other side, such as a closing brace or a blank line, is set aside too where most
 *   lines around it changed, since matching it there would only cut a change in two. And the search's cost is bounded:
 *   past a number of edits that grows with the square root of the texts' length, the furthest point either search
 *   reached is taken as the middle and each half searched on its own, so time stays close to linear on texts that
 *   differ throughout.
 * - [DiffAlgorithm.Histogram]: the histogram diff git and JGit offer. Common lines anchor the edit, the one that occurs
 *   least often in the old text first, and each side of the anchor is diffed the same way; a region whose rarest
 *   common line occurs more than 64 times there is diffed with [DiffAlgorithm.Myers] instead.
 * - [DiffAlgorithm.Patience]: B. Cohen's patience diff. The lines that occur exactly once on each side anchor the
 *   edit, the longest run of them in the same order on both, found by patience sorting; each anchor is grown over the
 *   equal lines around it, and each gap between anchors diffed the same way. A gap with no such line is diffed with
 *   [DiffAlgorithm.Myers].
 *
 * Written for kgit from those descriptions, and the rule on frequent lines from how git answers crafted texts.
 */
internal class LineDiff(
    old: ByteArray,
    new: ByteArray,
    algorithm: DiffAlgorithm = DiffAlgorithm.Myers,
    /** Whether a run that can slide goes where the indentation reads best, as `git diff` places it, or as low as it can, as git's merge places it. */
    private val indentHeuristic: Boolean = true,
    /**
     * What a line is compared as, where lines that differ only in some way are to count as the same, as git's
     * whitespace options make them: each line as it is unless given. Lines are still given as they are.
     */
    normalize: ((ByteArray) -> ByteArray)? = null,
) {
    /** Each line, with its newline when it has one. */
    val lines1: List<ByteArray> = split(old)
    val lines2: List<ByteArray> = split(new)

    private val ids1: IntArray
    private val ids2: IntArray
    private val distinct: Int
    private val removed = BooleanArray(lines1.size)
    private val added = BooleanArray(lines2.size)

    init {
        val ids = HashMap<Line, Int>()
        fun key(line: ByteArray) = Line(normalize?.invoke(line) ?: line)
        ids1 = IntArray(lines1.size) { ids.getOrPut(key(lines1[it])) { ids.size } }
        ids2 = IntArray(lines2.size) { ids.getOrPut(key(lines2[it])) { ids.size } }
        distinct = ids.size
        when (algorithm) {
            DiffAlgorithm.Myers -> classic(0, lines1.size, 0, lines2.size, bounded = true)
            DiffAlgorithm.Minimal -> classic(0, lines1.size, 0, lines2.size, bounded = false)
            DiffAlgorithm.Histogram -> Histogram().between(0, lines1.size, 0, lines2.size)
            DiffAlgorithm.Patience -> patience(0, lines1.size, 0, lines2.size)
        }
        slide(lines1, ids1, removed, added)
        slide(lines2, ids2, added, removed)
    }

    /** A run of lines removed at [start1] and added at [start2], 0-based. */
    class Change(val start1: Int, val count1: Int, val start2: Int, val count2: Int)

    fun changes(): List<Change> = buildList {
        var i1 = 0
        var i2 = 0
        while (i1 < lines1.size || i2 < lines2.size) {
            if (i1 < lines1.size && removed[i1] || i2 < lines2.size && added[i2]) {
                val s1 = i1
                val s2 = i2
                while (i1 < lines1.size && removed[i1]) i1++
                while (i2 < lines2.size && added[i2]) i2++
                add(Change(s1, i1 - s1, s2, i2 - s2))
            } else {
                i1++
                i2++
            }
        }
    }

    private class Line(val bytes: ByteArray) {
        private val hash = bytes.contentHashCode()
        override fun hashCode() = hash
        override fun equals(other: Any?) = other is Line && other.bytes.contentEquals(bytes)
    }

    /**
     * Myers' search over lines [from1] to [to1] and [from2] to [to2], between the equal lines at their ends. A line
     * that occurs nowhere in the other range is marked changed and left out of the search. [bounded] takes git's two
     * shortcuts, as [DiffAlgorithm.Myers] describes: the search's cost is capped, and a line that occurs very often in
     * the other range is left out too where [crowded] says so.
     */
    private fun classic(from1: Int, to1: Int, from2: Int, to2: Int, bounded: Boolean) {
        val in1 = IntArray(distinct)
        val in2 = IntArray(distinct)
        for (i in from1 until to1) in1[ids1[i]]++
        for (i in from2 until to2) in2[ids2[i]]++
        var start = 0
        while (from1 + start < to1 && from2 + start < to2 && ids1[from1 + start] == ids2[from2 + start]) start++
        var end = 0
        while (to1 - end > from1 + start && to2 - end > from2 + start && ids1[to1 - end - 1] == ids2[to2 - end - 1]) end++
        val kept1 = searched(ids1, from1 + start, to1 - end, in2, if (bounded) often(to1 - from1) else Int.MAX_VALUE, removed)
        val kept2 = searched(ids2, from2 + start, to2 - end, in1, if (bounded) often(to2 - from2) else Int.MAX_VALUE, added)
        val a = IntArray(kept1.size) { ids1[kept1[it]] }
        val b = IntArray(kept2.size) { ids2[kept2[it]] }
        val gone = BooleanArray(a.size)
        val new = BooleanArray(b.size)
        val cost = if (bounded) maxOf(MIN_COST, sqrt(a.size + b.size)) else Int.MAX_VALUE
        Myers(a, b, gone, new, cost).between(0, a.size, 0, b.size)
        for (i in gone.indices) if (gone[i]) removed[kept1[i]] = true
        for (i in new.indices) if (new[i]) added[kept2[i]] = true
    }

    /**
     * The places from [from] to [to] worth searching; the others are marked in [changed]. [there] is how often each
     * line occurs in the other text, and one that does [often] times or more is a frequent line.
     */
    private fun searched(ids: IntArray, from: Int, to: Int, there: IntArray, often: Int, changed: BooleanArray): IntArray {
        val kept = IntArray(to - from)
        var size = 0
        for (i in from until to) {
            val occurs = there[ids[i]]
            if (occurs == 0 || occurs >= often && crowded(ids, i, from, to, there, often)) changed[i] = true else kept[size++] = i
        }
        return kept.copyOf(size)
    }

    /**
     * Whether the frequent line at [at] is among lines that changed anyway, so that matching it would only cut a change
     * in two. Looking each way as far as the nearest line that is neither frequent nor without a match, the end of what
     * is searched, or [REACH] lines: there is a line without a match on both sides, and all of those number more than
     * three times the frequent lines and two.
     */
    private fun crowded(ids: IntArray, at: Int, from: Int, to: Int, there: IntArray, often: Int): Boolean {
        var unmatched = 0
        var frequent = 0
        for (step in intArrayOf(-1, 1)) {
            var here = 0
            var i = at + step
            while (i in from until to && (i - at) * step <= REACH) {
                val occurs = there[ids[i]]
                if (occurs == 0) here++ else if (occurs >= often) frequent++ else break
                i += step
            }
            if (here == 0) return false
            unmatched += here
        }
        return unmatched > 3 * (frequent + 2)
    }

    /** The shortest edit between [a] and [b], or near it past [cost] edits, found by halving it at the snake in its middle, again and again. */
    private class Myers(private val a: IntArray, private val b: IntArray, private val gone: BooleanArray, private val new: BooleanArray, private val cost: Int) {
        // A diagonal is x - y. Searching a range n by m, the backward paths sit around n - m and reach up to
        // (n + m + 1) / 2 edits, plus one either side to read from; so no diagonal is further than twice both texts from 0.
        private val zero = 2 * (a.size + b.size) + 2
        private val forward = IntArray(2 * zero + 1)
        private val backward = IntArray(2 * zero + 1)

        fun between(from1: Int, to1: Int, from2: Int, to2: Int) {
            var p = from1
            var q = from2
            var c = to1
            var d = to2
            while (p < c && q < d && a[p] == b[q]) { p++; q++ }
            while (p < c && q < d && a[c - 1] == b[d - 1]) { c--; d-- }
            when {
                p == c -> for (i in q until d) new[i] = true
                q == d -> for (i in p until c) gone[i] = true
                else -> {
                    val middle = middle(p, c, q, d)
                    between(p, middle[0], q, middle[1])
                    between(middle[2], c, middle[3], d)
                }
            }
        }

        /**
         * Where the snake in the middle of the shortest edit starts and ends: x and y at each end. Paths search forward
         * from the top left and backward from the bottom right, d edits at a time, until they meet on a diagonal.
         * Every point a path reaches stays inside the grid: a diagonal no path can reach within it after d edits holds
         * [UNREACHED_FORWARD] or [UNREACHED_BACKWARD], and is never taken as a meeting place. Past [cost] edits each
         * way, the point either search got furthest with is the middle, an empty snake.
         */
        private fun middle(from1: Int, to1: Int, from2: Int, to2: Int): IntArray {
            val n = to1 - from1
            val m = to2 - from2
            val delta = n - m
            val odd = delta and 1 != 0
            for (d in 0..(n + m + 1) / 2) {
                var k = d
                while (k >= -d) {
                    var x: Int
                    if (d == 0) {
                        x = 0
                    } else {
                        // Down from the diagonal above, or right from the one below, whichever reaches further in the grid.
                        val down = if (k != d) forward[zero + k + 1] else UNREACHED_FORWARD
                        val right = if (k != -d) forward[zero + k - 1] else UNREACHED_FORWARD
                        x = UNREACHED_FORWARD
                        if (down != UNREACHED_FORWARD && down - k <= m) x = down
                        if (right != UNREACHED_FORWARD && right + 1 <= n && right + 1 > x) x = right + 1
                    }
                    if (x == UNREACHED_FORWARD) {
                        forward[zero + k] = UNREACHED_FORWARD
                        k -= 2
                        continue
                    }
                    var y = x - k
                    val startX = x
                    val startY = y
                    while (x < n && y < m && a[from1 + x] == b[from2 + y]) { x++; y++ }
                    forward[zero + k] = x
                    if (odd && d > 0 && k >= delta - (d - 1) && k <= delta + (d - 1)) {
                        val met = backward[zero + k]
                        if (met != UNREACHED_BACKWARD && met <= x) return intArrayOf(from1 + startX, from2 + startY, from1 + x, from2 + y)
                    }
                    k -= 2
                }
                var j = d
                while (j >= -d) {
                    val kk = delta + j
                    var x: Int
                    if (d == 0) {
                        x = n
                    } else {
                        // Up from the diagonal below, or left from the one above, whichever reaches further in the grid.
                        val up = if (j != -d) backward[zero + kk - 1] else UNREACHED_BACKWARD
                        val left = if (j != d) backward[zero + kk + 1] else UNREACHED_BACKWARD
                        x = UNREACHED_BACKWARD
                        if (up != UNREACHED_BACKWARD && up - kk >= 0) x = up
                        if (left != UNREACHED_BACKWARD && left - 1 >= 0 && left - 1 < x) x = left - 1
                    }
                    if (x == UNREACHED_BACKWARD) {
                        backward[zero + kk] = UNREACHED_BACKWARD
                        j -= 2
                        continue
                    }
                    var y = x - kk
                    val endX = x
                    val endY = y
                    while (x > 0 && y > 0 && a[from1 + x - 1] == b[from2 + y - 1]) { x--; y-- }
                    backward[zero + kk] = x
                    if (!odd && kk >= -d && kk <= d) {
                        val met = forward[zero + kk]
                        if (met != UNREACHED_FORWARD && x <= met) return intArrayOf(from1 + x, from2 + y, from1 + endX, from2 + endY)
                    }
                    j -= 2
                }
                if (d >= cost) return furthest(d, n, m, delta, from1, from2)
            }
            error("no middle snake")
        }

        /** After [d] edits each way, the point the forward or the backward search got furthest from its corner with. */
        private fun furthest(d: Int, n: Int, m: Int, delta: Int, from1: Int, from2: Int): IntArray {
            // Progress is x + y from the top left going forward, and from the bottom right going back.
            var forwardBest = -1
            var forwardX = 0
            var forwardK = 0
            var k = -d
            while (k <= d) {
                val x = forward[zero + k]
                if (x != UNREACHED_FORWARD && 2 * x - k > forwardBest) {
                    forwardBest = 2 * x - k
                    forwardX = x
                    forwardK = k
                }
                k += 2
            }
            var backwardBest = -1
            var backwardX = 0
            var backwardK = 0
            var j = -d
            while (j <= d) {
                val kk = delta + j
                val x = backward[zero + kk]
                if (x != UNREACHED_BACKWARD && n + m - (2 * x - kk) > backwardBest) {
                    backwardBest = n + m - (2 * x - kk)
                    backwardX = x
                    backwardK = kk
                }
                j += 2
            }
            val x = if (forwardBest >= backwardBest) forwardX else backwardX
            val y = if (forwardBest >= backwardBest) forwardX - forwardK else backwardX - backwardK
            return intArrayOf(from1 + x, from2 + y, from1 + x, from2 + y)
        }
    }

    /** The patience diff of lines [from1] to [to1] against [from2] to [to2], as [DiffAlgorithm.Patience] describes. */
    private fun patience(from1: Int, to1: Int, from2: Int, to2: Int) {
        if (from1 == to1) { for (i in from2 until to2) added[i] = true; return }
        if (from2 == to2) { for (i in from1 until to1) removed[i] = true; return }
        val anchors = uniqueInOrder(from1, to1, from2, to2)
        if (anchors.isEmpty()) {
            classic(from1, to1, from2, to2, bounded = true)
            return
        }
        var line1 = from1
        var line2 = from2
        var at = 0
        while (true) {
            // Where the next anchor begins, grown back over the equal lines before it; the end, after the last.
            var next1 = to1
            var next2 = to2
            if (at < anchors.size) {
                next1 = first(anchors[at])
                next2 = second(anchors[at])
                while (next1 > line1 && next2 > line2 && ids1[next1 - 1] == ids2[next2 - 1]) { next1--; next2-- }
            }
            while (line1 < next1 && line2 < next2 && ids1[line1] == ids2[line2]) { line1++; line2++ }
            if (next1 > line1 || next2 > line2) patience(line1, next1, line2, next2)
            if (at == anchors.size) return
            // Anchors that follow on from each other are one run.
            while (at + 1 < anchors.size && first(anchors[at + 1]) == first(anchors[at]) + 1 && second(anchors[at + 1]) == second(anchors[at]) + 1) at++
            line1 = first(anchors[at]) + 1
            line2 = second(anchors[at]) + 1
            at++
        }
    }

    private fun first(pair: Long): Int = (pair ushr 32).toInt()

    private fun second(pair: Long): Int = pair.toInt()

    /**
     * The lines that occur exactly once in each range, as pairs of places packed high and low in a [Long]: the longest
     * run of them in the same order on both sides, found by patience sorting over them in the old range's order.
     */
    private fun uniqueInOrder(from1: Int, to1: Int, from2: Int, to2: Int): LongArray {
        val count1 = HashMap<Int, Int>()
        val place1 = HashMap<Int, Int>()
        for (i in from1 until to1) {
            count1[ids1[i]] = (count1[ids1[i]] ?: 0) + 1
            place1[ids1[i]] = i
        }
        val count2 = HashMap<Int, Int>()
        val place2 = HashMap<Int, Int>()
        for (i in from2 until to2) {
            count2[ids2[i]] = (count2[ids2[i]] ?: 0) + 1
            place2[ids2[i]] = i
        }
        val pairs = ArrayList<Long>()
        for (i in from1 until to1) {
            val id = ids1[i]
            if (count1[id] == 1 && count2[id] == 1) pairs += (i.toLong() shl 32) or place2.getValue(id).toLong()
        }
        if (pairs.isEmpty()) return LongArray(0)
        // Patience sorting: each pile's top has the least new place of any run of that length; each pair remembers
        // the top of the pile to its left when it was placed, which links the longest run back from the last pile.
        val tops = IntArray(pairs.size)
        val before = IntArray(pairs.size)
        var piles = 0
        for ((k, pair) in pairs.withIndex()) {
            var low = 0
            var high = piles
            while (low < high) {
                val middle = (low + high) ushr 1
                if (second(pairs[tops[middle]]) < second(pair)) low = middle + 1 else high = middle
            }
            before[k] = if (low > 0) tops[low - 1] else -1
            tops[low] = k
            if (low == piles) piles++
        }
        val run = LongArray(piles)
        var k = tops[piles - 1]
        for (i in piles - 1 downTo 0) {
            run[i] = pairs[k]
            k = before[k]
        }
        return run
    }

    /** The histogram diff of lines [from1] to [to1] against [from2] to [to2], as [DiffAlgorithm.Histogram] describes. */
    private inner class Histogram {
        // For the old range being searched: how often each line occurs, where it first does, and where it next does after each place.
        private val count = IntArray(distinct)
        private val first = IntArray(distinct)
        private val next = IntArray(lines1.size)

        fun between(from1: Int, to1: Int, from2: Int, to2: Int) {
            var a1 = from1
            var b1 = from2
            while (true) {
                if (a1 == to1) { for (i in b1 until to2) added[i] = true; return }
                if (b1 == to2) { for (i in a1 until to1) removed[i] = true; return }
                val anchor = anchor(a1, to1, b1, to2)
                when {
                    anchor == null -> { classic(a1, to1, b1, to2, bounded = true); return }
                    anchor[0] < 0 -> {
                        for (i in a1 until to1) removed[i] = true
                        for (i in b1 until to2) added[i] = true
                        return
                    }
                    else -> {
                        between(a1, anchor[0], b1, anchor[1])
                        a1 = anchor[2] + 1
                        b1 = anchor[3] + 1
                    }
                }
            }
        }

        /**
         * The run of common lines to anchor on, first and last line on each side, inclusive: of the runs found from
         * each line of the new range, a longer run wins, and so does one whose rarest line is rarer in the old range.
         * `[-1, ...]` when the ranges share no line; null when every common line occurs more than [MAX_OCCURRENCES]
         * times, and the range is to be diffed another way.
         */
        private fun anchor(from1: Int, to1: Int, from2: Int, to2: Int): IntArray? {
            for (i in to1 - 1 downTo from1) {
                val id = ids1[i]
                next[i] = if (count[id] > 0) first[id] else -1
                first[id] = i
                count[id]++
            }
            var common = false
            var best = MAX_OCCURRENCES + 1
            var begin1 = 0
            var end1 = 0
            var begin2 = 0
            var end2 = 0
            var found = false
            var at = from2
            while (at < to2) {
                var after = at + 1
                val occurs = count[ids2[at]]
                if (occurs > 0) {
                    common = true
                    if (occurs <= best) {
                        var place = first[ids2[at]]
                        while (true) {
                            val following = next[place]
                            var s1 = place
                            var s2 = at
                            var e1 = place
                            var e2 = at
                            var rarest = occurs
                            while (s1 > from1 && s2 > from2 && ids1[s1 - 1] == ids2[s2 - 1]) {
                                s1--
                                s2--
                                if (rarest > 1) rarest = minOf(rarest, count[ids1[s1]])
                            }
                            while (e1 < to1 - 1 && e2 < to2 - 1 && ids1[e1 + 1] == ids2[e2 + 1]) {
                                e1++
                                e2++
                                if (rarest > 1) rarest = minOf(rarest, count[ids1[e1]])
                            }
                            if (after <= e2) after = e2 + 1
                            if (end1 - begin1 < e1 - s1 || rarest < best) {
                                begin1 = s1
                                begin2 = s2
                                end1 = e1
                                end2 = e2
                                best = rarest
                                found = true
                            }
                            var then = following
                            while (then != -1 && then <= e1) then = next[then]
                            if (then == -1) break
                            place = then
                        }
                    }
                }
                at = after
            }
            for (i in from1 until to1) count[ids1[i]] = 0
            return when {
                !common -> intArrayOf(-1, -1, -1, -1)
                best > MAX_OCCURRENCES || !found -> null
                else -> intArrayOf(begin1, begin2, end1, end2)
            }
        }
    }

    /**
     * Moves each run of changed lines in one text to where it reads best. A run can move down while the line after it
     * equals its first line, and up while the line before it equals its last; moving, it may join the next. Among the
     * places it can be, one level with a run of changes in the other text wins, the lowest such; otherwise the place
     * the indentation around it scores best.
     */
    private fun slide(lines: List<ByteArray>, ids: IntArray, mine: BooleanArray, theirs: BooleanArray) {
        val n = lines.size
        // Unchanged lines pair up in order; the gap before the g-th of them, here and there, is the same gap.
        fun gapsOf(changed: BooleanArray): BooleanArray {
            val gaps = ArrayList<Boolean>()
            var pending = false
            for (c in changed) if (c) pending = true else { gaps += pending; pending = false }
            gaps += pending
            return gaps.toBooleanArray()
        }
        val otherGaps = gapsOf(theirs)
        var start = 0
        // How many unchanged lines come before [start]: which gap the run is in.
        var gap = 0
        while (start < n) {
            if (!mine[start]) {
                start++
                gap++
                continue
            }
            var end = start
            while (end < n && mine[end]) end++
            var size: Int
            var lowest: Int
            var aligned: Int
            do {
                size = end - start
                while (start > 0 && ids[start - 1] == ids[end - 1]) {
                    mine[--start] = true
                    mine[--end] = false
                    gap--
                    while (start > 0 && mine[start - 1]) start--
                }
                lowest = end
                aligned = if (otherGaps[gap]) end else -1
                while (end < n && ids[start] == ids[end]) {
                    mine[start++] = false
                    mine[end++] = true
                    gap++
                    while (end < n && mine[end]) end++
                    if (otherGaps[gap]) aligned = end
                }
            } while (size != end - start)
            if (end != lowest) {
                val target = if (aligned != -1) aligned else if (indentHeuristic) best(lines, lowest, end, size) else end
                while (end > target) {
                    mine[--start] = true
                    mine[--end] = false
                    gap--
                }
            }
            start = end
        }
    }

    /** Of the places a run of [size] lines can end, from [lowest] to [highest], the one whose two edges read best. */
    private fun best(lines: List<ByteArray>, lowest: Int, highest: Int, size: Int): Int {
        var from = maxOf(lowest, highest - size - 1, highest - MAX_SLIDING)
        var bestEnd = -1
        var bestIndent = 0
        var bestPenalty = 0
        while (from <= highest) {
            val (indentA, penaltyA) = edge(lines, from)
            val (indentB, penaltyB) = edge(lines, from - size)
            val indent = indentA + indentB
            val penalty = penaltyA + penaltyB
            if (bestEnd == -1 || INDENT_WEIGHT * indent.compareTo(bestIndent).coerceIn(-1, 1) + penalty - bestPenalty <= 0) {
                bestEnd = from
                bestIndent = indent
                bestPenalty = penalty
            }
            from++
        }
        return bestEnd
    }

    /** How the edge of a run before line [at] reads: the indent there, and a penalty for blank lines and odd breaks. */
    private fun edge(lines: List<ByteArray>, at: Int): Pair<Int, Int> {
        val atEnd = at >= lines.size
        val here = if (atEnd) -1 else indentOf(lines[at])
        var blankBefore = 0
        var before = -1
        for (i in at - 1 downTo 0) {
            before = indentOf(lines[i])
            if (before != -1) break
            if (++blankBefore == MAX_BLANKS) { before = 0; break }
        }
        var blankAfterNext = 0
        var after = -1
        for (i in at + 1 until lines.size) {
            after = indentOf(lines[i])
            if (after != -1) break
            if (++blankAfterNext == MAX_BLANKS) { after = 0; break }
        }
        var penalty = 0
        if (before == -1 && blankBefore == 0) penalty += START_OF_FILE
        if (atEnd) penalty += END_OF_FILE
        val blankAfter = if (here == -1) 1 + blankAfterNext else 0
        val blank = blankBefore + blankAfter
        penalty += TOTAL_BLANK * blank + POST_BLANK * blankAfter
        val indent = if (here != -1) here else after
        val blanks = blank != 0
        if (indent != -1 && before != -1) {
            penalty += when {
                indent > before -> if (blanks) INDENT_WITH_BLANK else INDENT
                indent == before -> 0
                after != -1 && after > indent -> if (blanks) OUTDENT_WITH_BLANK else OUTDENT
                else -> if (blanks) DEDENT_WITH_BLANK else DEDENT
            }
        }
        return indent to penalty
    }

    /** The columns a line is indented, a tab to the next multiple of eight; -1 for a line of white space alone. */
    private fun indentOf(line: ByteArray): Int {
        var columns = 0
        for (b in line) {
            when (b.toInt()) {
                ' '.code -> columns++
                '\t'.code -> columns += 8 - columns % 8
                '\n'.code, '\r'.code, 11, 12 -> {}
                else -> return columns
            }
            if (columns >= MAX_INDENT) return MAX_INDENT
        }
        return -1
    }

    companion object {
        private const val UNREACHED_FORWARD = -1
        /** The fewest edits [DiffAlgorithm.Myers] searches before it may settle for an edit that is not the shortest. */
        private const val MIN_COST = 256
        /** How often a common line may occur in the old range and still anchor a histogram diff, as git and JGit allow. */
        private const val MAX_OCCURRENCES = 64

        /** How far from a frequent line git looks for what is around it. */
        private const val REACH = 100
        /** The most often a line has to occur to be a frequent one, however long the text. */
        private const val MAX_OFTEN = 1024

        /** How often a line of a text of [lines] lines has to occur in the other to be a frequent one: the least power of two above the square root of [lines]. */
        private fun often(lines: Int): Int {
            var limit = 1
            while (limit < MAX_OFTEN && limit.toLong() * limit <= lines) limit *= 2
            return limit
        }

        /** The integer square root of [value], at least 1. */
        private fun sqrt(value: Int): Int {
            var root = 1
            while ((root + 1).toLong() * (root + 1) <= value) root++
            return root
        }
        private const val UNREACHED_BACKWARD = Int.MAX_VALUE
        // The weights of the indent heuristic, as git uses them.
        private const val MAX_INDENT = 200
        private const val MAX_BLANKS = 20
        private const val MAX_SLIDING = 100
        private const val START_OF_FILE = 1
        private const val END_OF_FILE = 21
        private const val TOTAL_BLANK = -30
        private const val POST_BLANK = 6
        private const val INDENT = -4
        private const val INDENT_WITH_BLANK = 10
        private const val OUTDENT = 24
        private const val OUTDENT_WITH_BLANK = 17
        private const val DEDENT = 23
        private const val DEDENT_WITH_BLANK = 17
        private const val INDENT_WEIGHT = 60

        fun split(text: ByteArray): List<ByteArray> {
            val lines = ArrayList<ByteArray>()
            var start = 0
            for (i in text.indices) if (text[i] == '\n'.code.toByte()) {
                lines += text.copyOfRange(start, i + 1)
                start = i + 1
            }
            if (start < text.size) lines += text.copyOfRange(start, text.size)
            return lines
        }
    }
}
