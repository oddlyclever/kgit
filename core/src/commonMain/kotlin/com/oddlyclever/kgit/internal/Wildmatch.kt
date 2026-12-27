package com.oddlyclever.kgit.internal

/**
 * Pattern matching as `.gitignore` and `.gitattributes` use it, written for kgit from git's documentation of those
 * files: `?` is one character, `*` any run of them, `[...]` one of a set, with ranges, `!` or `^` to turn it round and
 * `[:alpha:]` and the other POSIX classes, and `\` takes the next character as it is. With [pathname], none of these
 * match a `/`, and two stars as a whole part of a path match any number of directories: at the start, the name in any
 * of them; at the end, everything inside; between two parts, none or more directories between them. A pattern with a
 * `[` that never closes matches nothing.
 */
internal object Wildmatch {
    fun matches(pattern: ByteArray, text: ByteArray, pathname: Boolean, ignoreCase: Boolean = false): Boolean {
        val tokens = compile(pattern, pathname) ?: return false
        return Matcher(tokens, text, pathname, ignoreCase).at(0, 0)
    }

    private sealed interface Token {
        class Literal(val byte: Int) : Token
        object One : Token
        /** Any run without a `/` when matching paths. */
        object Run : Token
        /** Any run at all. */
        object Everything : Token
        /** Nothing, or any run that ends with a `/`: the directories two stars and a slash stand for. */
        object Directories : Token
        class Set(val negated: Boolean, val ranges: List<IntRange>, val classes: List<String>) : Token
    }

    private fun compile(pattern: ByteArray, pathname: Boolean): List<Token>? {
        val tokens = ArrayList<Token>()
        var i = 0
        fun at(k: Int) = if (k < pattern.size) pattern[k].toInt() and 0xff else -1
        while (i < pattern.size) {
            val c = at(i)
            when (c) {
                '\\'.code -> {
                    // A \ at the very end stands for itself.
                    tokens += Token.Literal(if (i + 1 < pattern.size) at(i + 1) else c)
                    i += 2
                }
                '?'.code -> {
                    tokens += Token.One
                    i++
                }
                '*'.code -> {
                    var stars = 0
                    while (at(i) == '*'.code) {
                        stars++
                        i++
                    }
                    val startsPart = tokens.isEmpty() || (tokens.last() as? Token.Literal)?.byte == '/'.code
                    val endsPart = i >= pattern.size || at(i) == '/'.code
                    when {
                        !pathname -> tokens += Token.Everything
                        stars < 2 || !startsPart || !endsPart -> tokens += Token.Run
                        i >= pattern.size -> {
                            // Two stars at the end are everything inside; alone, everything.
                            tokens += Token.Everything
                        }
                        else -> {
                            // Two stars then a slash, at the start or between parts: none or more directories.
                            tokens += Token.Directories
                            i++
                        }
                    }
                }
                '['.code -> {
                    var k = i + 1
                    var negated = false
                    if (at(k) == '!'.code || at(k) == '^'.code) {
                        negated = true
                        k++
                    }
                    val ranges = ArrayList<IntRange>()
                    val classes = ArrayList<String>()
                    var first = true
                    while (true) {
                        val d = at(k)
                        if (d == -1) return null
                        if (d == ']'.code && !first) break
                        first = false
                        if (d == '['.code && at(k + 1) == ':'.code) {
                            val close = (k + 2 until pattern.size - 1).firstOrNull { at(it) == ':'.code && at(it + 1) == ']'.code }
                            val name = close?.let { pattern.decodeToString(k + 2, it) }
                            if (name != null && name.all { it in 'a'..'z' }) {
                                if (name !in CLASSES) return null
                                classes += name
                                k = close + 2
                                continue
                            }
                        }
                        var low = d
                        if (d == '\\'.code) {
                            low = at(++k)
                            if (low == -1) return null
                        }
                        k++
                        if (at(k) == '-'.code && at(k + 1) != ']'.code && at(k + 1) != -1) {
                            var high = at(k + 1)
                            k += 2
                            if (high == '\\'.code) {
                                high = at(k++)
                                if (high == -1) return null
                            }
                            ranges += low..high
                        } else {
                            ranges += low..low
                        }
                    }
                    tokens += Token.Set(negated, ranges, classes)
                    i = k + 1
                }
                else -> {
                    tokens += Token.Literal(c)
                    i++
                }
            }
        }
        return tokens
    }

    private val CLASSES = setOf("alnum", "alpha", "blank", "cntrl", "digit", "graph", "lower", "print", "punct", "space", "upper", "xdigit")

    private class Matcher(val tokens: List<Token>, val text: ByteArray, val pathname: Boolean, val fold: Boolean) {
        // What has been tried already, so that runs of stars cannot take exponential time.
        private val failed = HashSet<Long>()

        fun c(k: Int) = text[k].toInt() and 0xff

        fun same(a: Int, b: Int) = a == b || fold && lower(a) == lower(b)

        fun lower(x: Int) = if (x in 'A'.code..'Z'.code) x + 32 else x

        fun at(t: Int, k: Int): Boolean {
            if (t == tokens.size) return k == text.size
            val key = t.toLong() shl 32 or k.toLong()
            if (key in failed) return false
            val result = when (val token = tokens[t]) {
                is Token.Literal -> k < text.size && same(c(k), token.byte) && at(t + 1, k + 1)
                Token.One -> k < text.size && !(pathname && c(k) == '/'.code) && at(t + 1, k + 1)
                is Token.Set -> k < text.size && !(pathname && c(k) == '/'.code) && inSet(token, c(k)) && at(t + 1, k + 1)
                Token.Run -> {
                    var end = k
                    var found = at(t + 1, end)
                    while (!found && end < text.size && !(pathname && c(end) == '/'.code)) {
                        end++
                        found = at(t + 1, end)
                    }
                    found
                }
                Token.Everything -> (k..text.size).any { at(t + 1, it) }
                Token.Directories -> at(t + 1, k) || (k until text.size).any { c(it) == '/'.code && at(t + 1, it + 1) }
            }
            if (!result) failed += key
            return result
        }

        fun inSet(set: Token.Set, x: Int): Boolean {
            val hit = set.ranges.any { x in it || fold && (lower(x) in it || upper(x) in it) } || set.classes.any { inClass(it, x) }
            return hit != set.negated
        }

        fun upper(x: Int) = if (x in 'a'.code..'z'.code) x - 32 else x

        fun inClass(name: String, x: Int): Boolean {
            val letter = x in 'a'.code..'z'.code || x in 'A'.code..'Z'.code
            val digit = x in '0'.code..'9'.code
            return when (name) {
                "alnum" -> letter || digit
                "alpha" -> letter
                "blank" -> x == ' '.code || x == '\t'.code
                "cntrl" -> x < 32 || x == 127
                "digit" -> digit
                "graph" -> x in 33..126
                "lower" -> x in 'a'.code..'z'.code || fold && x in 'A'.code..'Z'.code
                "print" -> x in 32..126
                "punct" -> x in 33..126 && !letter && !digit
                "space" -> x == ' '.code || x in 9..13
                "upper" -> x in 'A'.code..'Z'.code || fold && x in 'a'.code..'z'.code
                "xdigit" -> digit || x in 'a'.code..'f'.code || x in 'A'.code..'F'.code
                else -> false
            }
        }
    }
}
