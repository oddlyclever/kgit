package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.ConflictStyle
import com.oddlyclever.kgit.DiffAlgorithm

/**
 * Two texts that each changed one common ancestor, combined line by line, as git's merge combines them.
 *
 * The changes each side made to [base] are found with [algorithm], each run of changed lines slid as low as it can
 * go. Changes the two sides made in different places are both taken. Changes that overlap, or that touch, are taken
 * together when both sides made the same one, and are otherwise a conflict. What a conflict holds then depends on
 * [style], as `merge.conflictStyle` chooses it:
 * - [ConflictStyle.Merge]: each conflict is narrowed to the lines the two sides disagree on, and conflicts with three
 *   unchanged lines or fewer between them are joined, as their markers would take more room than those lines.
 * - [ConflictStyle.Diff3]: each conflict is left as wide as the changes that made it, and shows the base.
 * - [ConflictStyle.ZealousDiff3]: as [ConflictStyle.Diff3], with the lines both sides begin and end with taken out.
 *
 * [favor] settles each conflict instead, as git's `ours`, `theirs` and `union` do; [normalize] makes lines that differ
 * only in whitespace count as the same, as git's whitespace options do, the lines of ours being kept where the two
 * agree; and [alnum] joins conflicts with more lines between them when none of those lines holds a letter or a digit, as
 * `git merge-file` joins them.
 *
 * Written for kgit from those rules, which are the ones git documents and shows.
 */
internal class TextMerge(
    base: ByteArray,
    ours: ByteArray,
    theirs: ByteArray,
    private val algorithm: DiffAlgorithm = DiffAlgorithm.Histogram,
    private val style: ConflictStyle = ConflictStyle.Merge,
    /** How a conflict is settled: [FAVOR_NONE] leaves it, [FAVOR_OURS] and [FAVOR_THEIRS] take one side, [FAVOR_UNION] both. */
    private val favor: Int = FAVOR_NONE,
    private val normalize: ((ByteArray) -> ByteArray)? = null,
    private val alnum: Boolean = false,
) {
    val b: List<ByteArray> = LineDiff.split(base)
    val o: List<ByteArray> = LineDiff.split(ours)
    val t: List<ByteArray> = LineDiff.split(theirs)

    /**
     * A stretch of the result: lines [oStart] to [oEnd] of ours, [tStart] to [tEnd] of theirs and [bStart] to [bEnd] of
     * the base. A conflict shows all three; anything else is the lines of the side it [takes].
     */
    class Region(
        val conflict: Boolean,
        val bStart: Int, val bEnd: Int,
        val oStart: Int, val oEnd: Int,
        val tStart: Int, val tEnd: Int,
        /** For a region that is not a conflict: 1 for ours, 2 for theirs. */
        val takes: Int = 1,
        /** Whether a side changed anything here, rather than this being lines both kept as they were. */
        val changed: Boolean = conflict,
    )

    val regions: List<Region>

    /** Whether there is no conflict, or every one is settled by [favor]. */
    val clean: Boolean get() = favor != FAVOR_NONE || regions.none { it.conflict }

    init {
        var found = combine()
        found = when (style) {
            ConflictStyle.Merge -> simplify(found.flatMap(::refine))
            ConflictStyle.Diff3 -> found
            ConflictStyle.ZealousDiff3 -> found.flatMap(::trim)
        }
        regions = found
    }

    /** The changes of both sides, taken where they are apart and set against each other where they meet. */
    private fun combine(): List<Region> {
        val ours = changes(b, o)
        val theirs = changes(b, t)
        val result = ArrayList<Region>()
        var bPos = 0
        var oPos = 0
        var tPos = 0
        var i = 0
        var j = 0
        fun unchangedTo(bTo: Int) {
            if (bTo > bPos) {
                val n = bTo - bPos
                result += Region(false, bPos, bTo, oPos, oPos + n, tPos, tPos + n)
                bPos = bTo
                oPos += n
                tPos += n
            }
        }
        while (i < ours.size || j < theirs.size) {
            // The next group: the change that starts first, and every change of either side that touches the group.
            val firstOurs = j >= theirs.size || i < ours.size && ours[i].start1 <= theirs[j].start1
            var start = if (firstOurs) ours[i].start1 else theirs[j].start1
            var end = if (firstOurs) ours[i].end1 else theirs[j].end1
            val fromOurs = ArrayList<LineDiff.Change>()
            val fromTheirs = ArrayList<LineDiff.Change>()
            if (firstOurs) fromOurs += ours[i++] else fromTheirs += theirs[j++]
            while (true) {
                // A change of either side that starts at or before where the group ends meets it, as git counts it:
                // changes that only touch conflict too.
                val nextOurs = i < ours.size && ours[i].start1 <= end && (j >= theirs.size || ours[i].start1 <= theirs[j].start1)
                val nextTheirs = !nextOurs && j < theirs.size && theirs[j].start1 <= end
                if (nextOurs) {
                    end = maxOf(end, ours[i].end1); fromOurs += ours[i++]
                } else if (nextTheirs) {
                    end = maxOf(end, theirs[j].end1); fromTheirs += theirs[j++]
                } else {
                    break
                }
            }
            start = minOf(start, fromOurs.firstOrNull()?.start1 ?: start, fromTheirs.firstOrNull()?.start1 ?: start)
            unchangedTo(start)
            val oGrowth = fromOurs.sumOf { it.count2 - it.count1 }
            val tGrowth = fromTheirs.sumOf { it.count2 - it.count1 }
            val oEnd = oPos + (end - start) + oGrowth
            val tEnd = tPos + (end - start) + tGrowth
            val region = when {
                fromTheirs.isEmpty() -> Region(false, start, end, oPos, oEnd, tPos, tEnd, takes = 1, changed = true)
                fromOurs.isEmpty() -> Region(false, start, end, oPos, oEnd, tPos, tEnd, takes = 2, changed = true)
                same(o, oPos, oEnd, t, tPos, tEnd, normalize) -> Region(false, start, end, oPos, oEnd, tPos, tEnd, takes = 1, changed = true)
                else -> Region(true, start, end, oPos, oEnd, tPos, tEnd)
            }
            result += region
            bPos = end
            oPos = oEnd
            tPos = tEnd
        }
        unchangedTo(b.size)
        return result
    }

    private fun changes(from: List<ByteArray>, to: List<ByteArray>): List<LineDiff.Change> =
        LineDiff(join(from), join(to), algorithm, indentHeuristic = false, normalize = normalize).changes()

    /** A conflict narrowed to the lines its two sides disagree on, the lines they share between taken as they are. */
    private fun refine(region: Region): List<Region> {
        if (!region.conflict) return listOf(region)
        val oursPart = join(o.subList(region.oStart, region.oEnd))
        val theirsPart = join(t.subList(region.tStart, region.tEnd))
        val between = LineDiff(oursPart, theirsPart, algorithm, indentHeuristic = false, normalize = normalize).changes()
        if (between.isEmpty()) return listOf(Region(false, region.bStart, region.bEnd, region.oStart, region.oEnd, region.tStart, region.tEnd, changed = true))
        val whole = between.size == 1 && between[0].start1 == 0 && between[0].start2 == 0 &&
            between[0].count1 == region.oEnd - region.oStart && between[0].count2 == region.tEnd - region.tStart
        if (whole) return listOf(region)
        val result = ArrayList<Region>()
        var oPos = region.oStart
        var tPos = region.tStart
        for (change in between) {
            val oAt = region.oStart + change.start1
            val tAt = region.tStart + change.start2
            if (oAt > oPos) result += Region(false, region.bStart, region.bEnd, oPos, oAt, tPos, tAt)
            result += Region(true, region.bStart, region.bEnd, oAt, oAt + change.count1, tAt, tAt + change.count2)
            oPos = oAt + change.count1
            tPos = tAt + change.count2
        }
        if (oPos < region.oEnd) result += Region(false, region.bStart, region.bEnd, oPos, region.oEnd, tPos, region.tEnd)
        return result
    }

    /**
     * Conflicts with no more than three lines between them that neither side changed joined into one, the lines
     * between in both sides. A change between them, of one side or the same of both, keeps them apart.
     */
    private fun simplify(regions: List<Region>): List<Region> {
        val result = ArrayList<Region>()
        var k = 0
        while (k < regions.size) {
            var current = regions[k++]
            if (current.conflict) {
                while (true) {
                    var j = k
                    var lines = 0
                    var letters = false
                    while (j < regions.size && !regions[j].changed) {
                        val between = regions[j++]
                        lines += between.oEnd - between.oStart
                        if (alnum && !letters) letters = o.subList(between.oStart, between.oEnd).any(::holdsAlnum)
                    }
                    if (j >= regions.size || !regions[j].conflict || (lines > MOST_BETWEEN && (!alnum || letters))) break
                    val next = regions[j]
                    current = Region(
                        true, minOf(current.bStart, next.bStart), maxOf(current.bEnd, next.bEnd),
                        current.oStart, next.oEnd, current.tStart, next.tEnd,
                    )
                    k = j + 1
                }
            }
            result += current
        }
        return result
    }

    /** A conflict without the lines both of its sides begin and end with, which are taken as they are. */
    private fun trim(region: Region): List<Region> {
        if (!region.conflict) return listOf(region)
        var head = 0
        while (region.oStart + head < region.oEnd && region.tStart + head < region.tEnd && equal(o[region.oStart + head], t[region.tStart + head], normalize)) head++
        var tail = 0
        while (region.oEnd - tail > region.oStart + head && region.tEnd - tail > region.tStart + head &&
            equal(o[region.oEnd - tail - 1], t[region.tEnd - tail - 1], normalize)
        ) {
            tail++
        }
        if (head == 0 && tail == 0) return listOf(region)
        val result = ArrayList<Region>()
        if (head > 0) result += Region(false, region.bStart, region.bStart, region.oStart, region.oStart + head, region.tStart, region.tStart + head)
        result += Region(true, region.bStart, region.bEnd, region.oStart + head, region.oEnd - tail, region.tStart + head, region.tEnd - tail)
        if (tail > 0) result += Region(false, region.bEnd, region.bEnd, region.oEnd - tail, region.oEnd, region.tEnd - tail, region.tEnd)
        return result
    }

    /**
     * The merged text, each conflict between markers labelled [oursLabel], [baseLabel] and [theirsLabel] as git writes
     * them, [markerSize] characters long.
     */
    fun text(oursLabel: String?, baseLabel: String?, theirsLabel: String?, markerSize: Int = DEFAULT_MARKER_SIZE): ByteArray {
        val out = ByteBuilder()
        for (region in regions) {
            if (!region.conflict) {
                val lines = if (region.takes == 2) t.subList(region.tStart, region.tEnd) else o.subList(region.oStart, region.oEnd)
                lines.forEach(out::add)
                continue
            }
            if (favor != FAVOR_NONE) {
                val mine = o.subList(region.oStart, region.oEnd)
                val other = t.subList(region.tStart, region.tEnd)
                if (favor != FAVOR_THEIRS) mine.forEach(out::add)
                // Both sides one after the other, ours ending its last line where theirs follows, as git's union does.
                if (favor == FAVOR_UNION && mine.isNotEmpty() && other.isNotEmpty() && mine.last().last() != '\n'.code.toByte()) out.add('\n'.code.toByte())
                if (favor != FAVOR_OURS) other.forEach(out::add)
                continue
            }
            val ending = lineEnding(region)
            fun marker(c: Char, label: String?) {
                repeat(markerSize) { out.add(c.code.toByte()) }
                if (label != null) out.add(" $label".encodeToByteArray())
                out.add(ending)
            }
            fun side(lines: List<ByteArray>) {
                lines.forEach(out::add)
                if (lines.isNotEmpty() && lines.last().last() != '\n'.code.toByte()) out.add(ending)
            }
            marker('<', oursLabel)
            side(o.subList(region.oStart, region.oEnd))
            if (style != ConflictStyle.Merge) {
                marker('|', baseLabel)
                side(b.subList(region.bStart, region.bEnd))
            }
            marker('=', null)
            side(t.subList(region.tStart, region.tEnd))
            marker('>', theirsLabel)
        }
        return out.bytes()
    }

    /** A conflict's markers end their lines as its lines do: with CR LF where ours does. */
    private fun lineEnding(region: Region): ByteArray {
        val sample = (o.subList(region.oStart, region.oEnd) + t.subList(region.tStart, region.tEnd)).firstOrNull()
            ?: o.getOrNull(region.oStart - 1) ?: t.getOrNull(region.tStart - 1)
        val crlf = sample != null && sample.size >= 2 && sample[sample.size - 1] == '\n'.code.toByte() && sample[sample.size - 2] == '\r'.code.toByte()
        return if (crlf) "\r\n".encodeToByteArray() else "\n".encodeToByteArray()
    }

    private class ByteBuilder {
        private var buffer = ByteArray(1024)
        private var size = 0
        fun add(bytes: ByteArray) {
            if (size + bytes.size > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, size + bytes.size))
            bytes.copyInto(buffer, size)
            size += bytes.size
        }
        fun add(byte: Byte) = add(byteArrayOf(byte))
        fun bytes(): ByteArray = buffer.copyOf(size)
    }

    companion object {
        /** git's: seven characters. */
        const val DEFAULT_MARKER_SIZE = 7

        const val FAVOR_NONE = 0
        const val FAVOR_OURS = 1
        const val FAVOR_THEIRS = 2
        const val FAVOR_UNION = 3

        /** Whether [line] holds a letter or a digit, as git's `merge-file` asks of the lines between two conflicts. */
        private fun holdsAlnum(line: ByteArray): Boolean = line.any { b ->
            val c = b.toInt() and 0xff
            c in '0'.code..'9'.code || c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code
        }

        private fun equal(a: ByteArray, b: ByteArray, normalize: ((ByteArray) -> ByteArray)?): Boolean =
            if (normalize == null) a.contentEquals(b) else normalize(a).contentEquals(normalize(b))

        /**
         * A line as git compares it with its whitespace options: all whitespace gone, `ignore-all-space`; each run of it
         * one space and none at the end, `ignore-space-change`; none at the end, `ignore-space-at-eol`; or a carriage
         * return before the line's end gone, `ignore-cr-at-eol`. Null when none is asked for.
         */
        fun whitespace(all: Boolean, change: Boolean, atEol: Boolean, crAtEol: Boolean): ((ByteArray) -> ByteArray)? = when {
            all -> { line -> ByteArray(line.count { !space(it) }).also { out -> var i = 0; for (b in line) if (!space(b)) out[i++] = b } }
            change -> { line ->
                val out = ArrayList<Byte>(line.size)
                var inSpace = false
                for (b in line) {
                    if (space(b)) {
                        inSpace = true
                    } else {
                        if (inSpace) out += ' '.code.toByte()
                        inSpace = false
                        out += b
                    }
                }
                out.toByteArray()
            }
            atEol -> { line ->
                var end = line.size
                while (end > 0 && space(line[end - 1])) end--
                line.copyOf(end)
            }
            crAtEol -> { line ->
                when {
                    line.size >= 2 && line[line.size - 1] == '\n'.code.toByte() && line[line.size - 2] == '\r'.code.toByte() ->
                        line.copyOf(line.size - 2) + '\n'.code.toByte()
                    line.isNotEmpty() && line[line.size - 1] == '\r'.code.toByte() -> line.copyOf(line.size - 1)
                    else -> line
                }
            }
            else -> null
        }

        private fun space(b: Byte): Boolean = b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\n'.code.toByte() ||
            b == '\r'.code.toByte() || b == 0x0b.toByte() || b == 0x0c.toByte()

        /** Conflicts this close are joined. */
        private const val MOST_BETWEEN = 3

        fun join(lines: List<ByteArray>): ByteArray {
            val out = ByteArray(lines.sumOf { it.size })
            var at = 0
            for (line in lines) {
                line.copyInto(out, at)
                at += line.size
            }
            return out
        }

        private fun same(a: List<ByteArray>, aStart: Int, aEnd: Int, c: List<ByteArray>, cStart: Int, cEnd: Int, normalize: ((ByteArray) -> ByteArray)? = null): Boolean {
            if (aEnd - aStart != cEnd - cStart) return false
            for (k in 0 until aEnd - aStart) if (!equal(a[aStart + k], c[cStart + k], normalize)) return false
            return true
        }
    }
}

private val LineDiff.Change.end1: Int get() = start1 + count1
