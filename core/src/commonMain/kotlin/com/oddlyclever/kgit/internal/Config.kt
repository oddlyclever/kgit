package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.damaged

/**
 * A git configuration file. Keys are `section.name` or `section.subsection.name`, and a name given twice has its last
 * value, as for git. Files it includes are not read, nor are the person's own: git, too, decides what a repository is
 * from this one file.
 */
internal class Config private constructor(private val all: Map<String, List<String?>>) {
    private val values: Map<String, String?> = all.mapValues { it.value.last() }

    /** Every key, its section and name in lower case. */
    val keys: Set<String> get() = values.keys

    operator fun get(key: String): String? = values[key]

    /** Every value [key] has, in order, for a key such as `remote.origin.fetch` that git gives several. */
    fun all(key: String): List<String?> = all[key].orEmpty()

    /** A yes or no; null when it is not there. A name alone, with no `=`, is a yes. */
    fun boolean(key: String): Boolean? {
        if (key !in values) return null
        return when (values[key]?.lowercase()) {
            null, "true", "yes", "on" -> true
            "", "false", "no", "off" -> false
            else -> values[key]!!.toIntOrNull()?.let { it != 0 } ?: damaged("The configuration has $key = \"${values[key]}\", which is neither yes nor no")
        }
    }

    companion object {
        val empty = Config(emptyMap())

        fun read(text: String): Config = Config(Parser(text.removePrefix("﻿")).read())
    }

    private class Parser(text: String) {
        private val text = text.replace("\r\n", "\n")
        private var at = 0
        private val values = LinkedHashMap<String, MutableList<String?>>()

        fun read(): Map<String, List<String?>> {
            var section = ""
            while (true) {
                while (at < text.length && text[at].isWhitespace()) at++
                if (at == text.length) return values
                when {
                    text[at] == '#' || text[at] == ';' -> skipLine()
                    text[at] == '[' -> section = section()
                    text[at].isLetter() && section.isNotEmpty() -> variable(section)
                    else -> wrong()
                }
            }
        }

        private fun section(): String {
            at++
            val name = takeWhile { it.isLetterOrDigit() || it == '-' || it == '.' }.lowercase()
            if (name.isEmpty()) wrong()
            takeWhile { it == ' ' || it == '\t' }
            if (peek() == ']') {
                at++
                return name
            }
            if (peek() != '"') wrong()
            at++
            val subsection = StringBuilder()
            while (peek() != '"') {
                if (peek() == '\\') at++
                if (peek() == null || peek() == '\n') wrong()
                subsection.append(text[at++])
            }
            at++
            if (peek() != ']') wrong()
            at++
            return "$name.$subsection"
        }

        private fun variable(section: String) {
            val key = section + "." + takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase()
            takeWhile { it == ' ' || it == '\t' }
            when (peek()) {
                '=' -> {
                    at++
                    values.getOrPut(key) { ArrayList() } += value()
                }
                null, '\n', '#', ';' -> {
                    values.getOrPut(key) { ArrayList() } += null
                    skipLine()
                }
                else -> wrong()
            }
        }

        private fun value(): String {
            takeWhile { it == ' ' || it == '\t' }
            val out = StringBuilder()
            // Spaces at the end are not part of the value unless they are quoted; this is how much of it is certain.
            var certain = 0
            var quoted = false
            while (true) {
                val next = peek()
                when {
                    next == null || next == '\n' -> {
                        if (quoted) wrong()
                        break
                    }
                    next == '"' -> {
                        quoted = !quoted
                        at++
                        certain = out.length
                    }
                    next == '\\' -> {
                        at++
                        when (peek()) {
                            '\n' -> {}
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            'b' -> out.append('\b')
                            '"', '\\' -> out.append(text[at])
                            else -> wrong()
                        }
                        at++
                        certain = out.length
                    }
                    !quoted && (next == '#' || next == ';') -> {
                        skipLine()
                        break
                    }
                    else -> {
                        out.append(next)
                        at++
                        if (quoted || next != ' ' && next != '\t') certain = out.length
                    }
                }
            }
            return out.substring(0, certain)
        }

        private fun peek(): Char? = text.getOrNull(at)

        private fun skipLine() {
            while (at < text.length && text[at] != '\n') at++
        }

        private inline fun takeWhile(wanted: (Char) -> Boolean): String {
            val from = at
            while (at < text.length && wanted(text[at])) at++
            return text.substring(from, at)
        }

        private fun wrong(): Nothing = damaged("The repository's configuration cannot be read at line ${text.take(at).count { it == '\n' } + 1}")
    }
}
