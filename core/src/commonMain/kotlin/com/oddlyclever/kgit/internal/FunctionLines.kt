package com.oddlyclever.kgit.internal

/**
 * Which lines start a definition, for the line git shows after a hunk's header: a list of patterns tried in order, the
 * first that matches deciding. One written with a leading `!` says the line is not one; any other says it is, and what
 * is shown is its first group where it has one, or else what it matched, without trailing white space, at most 80
 * bytes. Patterns are matched against the line without its line ending.
 */
internal class FunctionLines private constructor(private val patterns: List<Pair<Boolean, Regex>>) {
    /** What git shows for [line] when it starts a definition, or null. */
    fun shown(line: String): String? {
        val text = line.removeSuffix("\n").removeSuffix("\r")
        for ((negative, regex) in patterns) {
            val match = regex.find(text) ?: continue
            if (negative) return null
            val chosen = match.groups.drop(1).firstOrNull() ?: match.groups[0]!!
            return limit(chosen.value.trimEnd(' ', '\t', '\r', '\n', '\u000b', '\u000c'))
        }
        return null
    }

    companion object {
        /** The most bytes of a function line git shows. */
        private const val MOST = 80

        private fun limit(text: String): String {
            val bytes = text.encodeToByteArray()
            if (bytes.size <= MOST) return text
            var end = MOST
            // Never in the middle of a character.
            while (end > 0 && (bytes[end].toInt() and 0xc0) == 0x80) end--
            return bytes.decodeToString(0, end)
        }

        /**
         * The patterns of [spec], one a line, as git's `diff.<driver>.xfuncname` takes them, extended regular expressions;
         * [basic] for `funcname`, basic ones. Null when one cannot be read.
         */
        fun of(spec: String, basic: Boolean = false, ignoreCase: Boolean = false): FunctionLines? = compile(spec, ignoreCase) { PosixRegex.translate(it, basic) }

        private fun compile(spec: String, ignoreCase: Boolean, dialect: (String) -> String): FunctionLines? {
            val patterns = spec.split('\n').filter { it.isNotEmpty() }.map { line ->
                val negative = line.startsWith('!')
                val body = dialect(if (negative) line.substring(1) else line)
                negative to (runCatching { Regex(body, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()) }.getOrNull() ?: return null)
            }
            return FunctionLines(patterns)
        }

        /** The built-in patterns for a `diff=<name>` driver git knows by that name, or null for one it does not. */
        fun builtIn(name: String): FunctionLines? = BUILT_IN[name]?.let { spec -> compile(spec, ignoreCase = false) { it } }

        /**
         * kgit's own patterns for git's built-in drivers, written to find the lines git finds in ordinary code of each
         * language rather than taken from git. Drivers not here are compared with the default rule.
         */
        private val BUILT_IN: Map<String, String> = mapOf(
            "java" to """
                !^[ \t]*(catch|do|for|if|instanceof|new|return|switch|throw|while)\b
                ^[ \t]*(([A-Za-z_@][A-Za-z_0-9<>,.?@-]*[ \t]+)*(class|enum|interface|record)[ \t]+.*)$
                ^[ \t]*(([A-Za-z_<][A-Za-z_0-9<>,.?\[\]]*[ \t]+)+[A-Za-z_][A-Za-z_0-9]*[ \t]*\([^;]*)$
            """,
            "kotlin" to """
                ^[ \t]*(([a-z]+[ \t]+)*(fun|class|interface)[ \t].*)$
            """,
            "python" to """
                ^[ \t]*((class|(async[ \t]+)?def)[ \t].*)$
            """,
            "cpp" to """
                !^[A-Za-z_][A-Za-z_0-9]*:[ \t]*($|/[/*])
                ^((::[ \t]*)?[A-Za-z_].*)$
            """,
            "golang" to """
                ^[ \t]*(func[ \t].*\{.*)$
                ^[ \t]*(type[ \t].*(struct|interface)[ \t]*\{).*$
            """,
            "rust" to """
                ^[ \t]*((pub(\([^)]+\))?[ \t]+)?((async|const|unsafe|extern[ \t]+"[^"]+")[ \t]+)?(struct|enum|union|mod|trait|fn|impl|macro_rules!)[< \t]+[^;]*)$
            """,
            "ruby" to """
                ^[ \t]*((class|module|def)[ \t].*)$
            """,
            "bash" to """
                ^[ \t]*((function[ \t]+[A-Za-z_][A-Za-z_0-9-]*([ \t]*\([ \t]*\))?|[A-Za-z_][A-Za-z_0-9-]*[ \t]*\([ \t]*\))[ \t]*(\{.*)?)$
            """,
            "css" to """
                ^([^ \t;{}][^;{}]*[,{].*)$
            """,
            "markdown" to """
                ^ {0,3}(#{1,6}[ \t].*)$
            """,
            "html" to """
                ^[ \t]*(<[Hh][1-6]([ \t].*)?>.*)$
            """,
            "php" to """
                ^[ \t]*(((public|protected|private|static|abstract|final)[ \t]+)*function.*)$
                ^[ \t]*((class|enum|interface|trait)[ \t].*)$
            """,
            "csharp" to """
                !^[ \t]*(do|while|for|foreach|if|else|new|return|switch|case|throw|catch|using|lock|fixed)\b
                ^[ \t]*(([A-Za-z_]+[ \t]+)*(class|enum|interface|struct|record|namespace)[ \t]+.*)$
                ^[ \t]*(([A-Za-z_][A-Za-z_0-9<>,.?\[\]]*[ \t]+)*[A-Za-z_][A-Za-z_0-9]*[ \t]*\([^;]*)$
            """,
            "perl" to """
                ^(package[ \t].*)$
                ^(sub[ \t]+[A-Za-z_0-9:]+[ \t]*\{)[ \t]*$
                ^(BEGIN|END|INIT|CHECK|UNITCHECK|AUTOLOAD|DESTROY)[ \t]*\{[ \t]*$
                ^(=head[0-9].*)$
            """,
            "tex" to """
                ^(\\((sub)*section|chapter|part)\*?\{.*)$
            """,
            "objc" to """
                ^([-+][ \t]*\(.*)$
                ^(@(implementation|interface|protocol)[ \t].*)$
                ^([A-Za-z_].*\(.*)$
            """,
        ).mapValues { (_, spec) -> spec.trimIndent().trim() }
    }
}

/**
 * POSIX regular expressions, as git's configuration holds them, in the dialect Kotlin's [Regex] reads on every target:
 * bracket classes such as `[[:space:]]` spelled out, and for a basic expression its `\(`, `\{` and `\|` made the
 * extended ones and its bare `(`, `{`, `|`, `+` and `?` taken literally.
 */
internal object PosixRegex {
    private val CLASSES = mapOf(
        "alpha" to "A-Za-z", "digit" to "0-9", "alnum" to "A-Za-z0-9", "upper" to "A-Z", "lower" to "a-z",
        "space" to " \\t\\n\\r\\f\\u000b", "blank" to " \\t", "xdigit" to "0-9A-Fa-f", "punct" to "!-/:-@\\[-`{-~",
        "cntrl" to "\\u0000-\\u001f\\u007f", "print" to " -~", "graph" to "!-~", "word" to "A-Za-z0-9_",
    )

    fun translate(pattern: String, basic: Boolean = false): String = buildString {
        var i = 0
        var bracket = false
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                bracket && c == '[' && pattern.startsWith("[:", i) -> {
                    val end = pattern.indexOf(":]", i + 2)
                    val name = if (end > 0) pattern.substring(i + 2, end) else null
                    val spelled = name?.let { CLASSES[it] }
                    if (spelled != null) {
                        append(spelled)
                        i = end + 2
                        continue
                    }
                    append("\\[")
                }
                bracket && c == ']' -> { append(']'); bracket = false }
                bracket && (c == '[' || c == '\\') -> append('\\').append(c)
                bracket -> append(c)
                c == '[' -> {
                    append('[')
                    bracket = true
                    // A `]` or `^]` first is literal.
                    if (i + 1 < pattern.length && pattern[i + 1] == '^') { append('^'); i++ }
                    if (i + 1 < pattern.length && pattern[i + 1] == ']') { append("\\]"); i++ }
                }
                c == '\\' && i + 1 < pattern.length -> {
                    val next = pattern[i + 1]
                    when {
                        basic && next in "(){}|+?" -> append(next)
                        else -> append('\\').append(next)
                    }
                    i += 2
                    continue
                }
                basic && c in "(){}|+?" -> append('\\').append(c)
                // A literal brace or bracket left bare is refused by some targets' engines; escape it.
                !basic && c == '{' && !isQuantifier(pattern, i) -> append("\\{")
                !basic && c == '}' && !closesQuantifier(pattern, i) -> append("\\}")
                c == ']' -> append("\\]")
                else -> append(c)
            }
            i++
        }
    }

    private fun isQuantifier(pattern: String, at: Int): Boolean = Regex("""^\{\d+(,\d*)?\}""").containsMatchIn(pattern.substring(at))

    private fun closesQuantifier(pattern: String, at: Int): Boolean {
        val open = pattern.lastIndexOf('{', at)
        return open >= 0 && isQuantifier(pattern, open) && pattern.indexOf('}', open) == at
    }
}
