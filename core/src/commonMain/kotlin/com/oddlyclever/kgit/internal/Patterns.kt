package com.oddlyclever.kgit.internal

/**
 * One line of a `.gitignore` or `.gitattributes`, as git reads it: a pattern, and for `.gitattributes` what follows it.
 *
 * A pattern with no `/` but at its end matches a name at any depth below its file's directory; any other is anchored
 * there. A `/` at its end matches only a directory. In `.gitignore` a `!` in front turns it round.
 */
internal class Pattern(
    /** The directory of the file it came from, from the top of the working tree, with `/` at its end; empty at the top. */
    val base: String,
    private val pattern: ByteArray,
    val negative: Boolean,
    private val directoryOnly: Boolean,
    private val anywhere: Boolean,
    /** For `.gitattributes`: the rest of the line. */
    val rest: String = "",
) {
    /** The pattern's text; for a macro, its name. */
    fun pattern(): String = pattern.decodeToString()

    /** Whether this matches [path], from the top of the working tree, which is a directory when [directory]. */
    fun matches(path: String, directory: Boolean, ignoreCase: Boolean): Boolean {
        if (directoryOnly && !directory) return false
        if (!path.startsWith(base)) return false
        val inside = path.substring(base.length)
        val text = (if (anywhere) inside.substringAfterLast('/') else inside).encodeToByteArray()
        return Wildmatch.matches(pattern, text, pathname = true, ignoreCase = ignoreCase)
    }

    companion object {
        /** The patterns of a `.gitignore` in [base], in the order they come. */
        fun ignoreFile(text: String, base: String): List<Pattern> = text.lines().mapNotNull { raw -> line(trimSpaces(raw), base, negatable = true) }

        /** The lines of a `.gitattributes` in [base]: each pattern with what it says. */
        fun attributesFile(text: String, base: String): List<Pattern> = text.lines().mapNotNull { raw ->
            val line = raw.trim(' ', '\t', '\r')
            if (line.isEmpty() || line.startsWith('#')) return@mapNotNull null
            val (pattern, rest) = if (line.startsWith('"')) {
                // A quoted pattern, as git writes a name it must escape.
                val close = line.indexOf('"', 1).takeIf { it > 0 } ?: return@mapNotNull null
                unquote(line.substring(1, close)) to line.substring(close + 1)
            } else {
                val cut = line.indexOfFirst { it == ' ' || it == '\t' }
                if (cut < 0) line to "" else line.substring(0, cut) to line.substring(cut + 1)
            }
            // A macro is kept as a pattern whose base marks it, for the attributes to define.
            if (pattern.startsWith("[attr]")) return@mapNotNull Pattern(MACRO, pattern.removePrefix("[attr]").encodeToByteArray(), false, false, false, rest)
            // git takes no negative pattern in .gitattributes.
            if (pattern.startsWith('!')) return@mapNotNull null
            line(pattern, base, negatable = false, rest = rest)
        }

        const val MACRO = "\u0000macro"

        private fun line(text: String, base: String, negatable: Boolean, rest: String = ""): Pattern? {
            var line = text
            if (line.isEmpty() || line.startsWith('#')) return null
            var negative = false
            if (negatable && line.startsWith('!')) {
                negative = true
                line = line.substring(1)
            }
            if (line.startsWith("\\!") || line.startsWith("\\#")) line = line.substring(1)
            var directoryOnly = false
            if (line.endsWith('/') && !line.endsWith("\\/")) {
                directoryOnly = true
                line = line.trimEnd('/')
            }
            if (line.isEmpty()) return null
            val anywhere = '/' !in line
            if (line.startsWith('/')) line = line.substring(1)
            return Pattern(base, line.encodeToByteArray(), negative, directoryOnly, anywhere, rest)
        }

        /** Spaces at the end are left out unless a `\` keeps the last of them. */
        private fun trimSpaces(line: String): String {
            var end = line.removeSuffix("\r").length
            while (end > 0 && line[end - 1] == ' ' && !(end > 1 && line[end - 2] == '\\')) end--
            return line.substring(0, end)
        }

        private fun unquote(text: String): String = buildString {
            var i = 0
            while (i < text.length) {
                val c = text[i++]
                if (c != '\\' || i >= text.length) {
                    append(c)
                    continue
                }
                when (val e = text[i++]) {
                    'n' -> append('\n')
                    't' -> append('\t')
                    else -> append(e)
                }
            }
        }
    }
}
