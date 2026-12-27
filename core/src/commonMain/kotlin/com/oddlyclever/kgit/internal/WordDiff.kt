package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.DiffAlgorithm
import com.oddlyclever.kgit.WordKind
import com.oddlyclever.kgit.WordPart

/**
 * The words that changed between the lines one run of a hunk removed and the lines it added, as git's word diff finds
 * them: each side cut into words, by [regex] or else at white space, the two lists of words compared as lines are,
 * and the result told as the new side's text between the changes, then the words removed, then the words added. Lines
 * only removed are told whole, the white space around their words with them.
 * Written for kgit from git's description of `--word-diff`.
 */
internal object WordDiff {
    /** The parts for [removed] becoming [added], each the text of whole lines with their newlines. */
    fun parts(removed: String, added: String, regex: Regex?): List<WordPart> {
        // Lines only removed have no new side to give the white space around their words, so they are told whole.
        if (added.isEmpty()) return ArrayList<WordPart>().also { emit(it, WordKind.Removed, removed) }
        val minus = words(removed, regex)
        val plus = words(added, regex)
        val changes = LineDiff(lines(removed, minus), lines(added, plus), DiffAlgorithm.Myers, indentHeuristic = false).changes()
        val out = ArrayList<WordPart>()
        var current = 0
        for (c in changes) {
            // A side with no words in the change has it just after its word before, as git places it.
            val minusBegin = if (c.count1 > 0) minus[c.start1].first else if (c.start1 > 0) minus[c.start1 - 1].last + 1 else 0
            val minusEnd = if (c.count1 > 0) minus[c.start1 + c.count1 - 1].last + 1 else minusBegin
            val plusBegin = if (c.count2 > 0) plus[c.start2].first else if (c.start2 > 0) plus[c.start2 - 1].last + 1 else 0
            val plusEnd = if (c.count2 > 0) plus[c.start2 + c.count2 - 1].last + 1 else plusBegin
            if (current < plusBegin) emit(out, WordKind.Context, added.substring(current, plusBegin))
            if (minusBegin < minusEnd) emit(out, WordKind.Removed, removed.substring(minusBegin, minusEnd))
            if (plusBegin < plusEnd) emit(out, WordKind.Added, added.substring(plusBegin, plusEnd))
            current = plusEnd
        }
        if (current < added.length) emit(out, WordKind.Context, added.substring(current))
        return out
    }

    /** [text] as parts of [kind], each newline in it a [WordKind.LineBreak]. */
    fun emit(out: MutableList<WordPart>, kind: WordKind, text: String) {
        var start = 0
        while (true) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            if (end > start) out += WordPart(kind, text.substring(start, end))
            if (newline < 0) return
            out += WordPart(WordKind.LineBreak, "")
            start = newline + 1
        }
    }

    /** Where each word of [text] is: matches of [regex] cut at a newline, or else runs of what is not white space. */
    private fun words(text: String, regex: Regex?): List<IntRange> = buildList {
        if (regex == null) {
            var i = 0
            while (i < text.length) {
                if (space(text[i])) { i++; continue }
                val start = i
                while (i < text.length && !space(text[i])) i++
                add(start until i)
            }
            return@buildList
        }
        var from = 0
        while (from < text.length) {
            val match = regex.find(text, from) ?: break
            val start = match.range.first
            var end = match.range.last + 1
            if (end <= start) {
                from = start + 1
                continue
            }
            val newline = text.indexOf('\n', start)
            if (newline in start until end) end = newline
            if (end > start) add(start until end)
            from = maxOf(end, start + 1)
        }
    }

    private fun space(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'

    /** The words of [text] one to a line, for comparing as lines. */
    private fun lines(text: String, words: List<IntRange>): ByteArray = buildString {
        for (w in words) append(text, w.first, w.last + 1).append('\n')
    }.encodeToByteArray()
}
