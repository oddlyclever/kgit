package com.oddlyclever.kgit.internal

/**
 * Which paths a sparse checkout keeps in the working tree, as git decides from `info/sparse-checkout`.
 *
 * In cone mode the file names directories: every file at the top is kept, every file below a directory named whole
 * (recursive), and the files directly in each directory above one (a parent). Otherwise its lines are patterns, as in a
 * `.gitignore` but saying what to keep: the last that matches a path decides, and a path none matches takes the answer
 * for the directory it is in, up to the top, where nothing matching means it is left out.
 *
 * A file that cone mode is asked for but that is not in cone form is read as patterns, as git falls back to them.
 */
internal class SparseRules private constructor(
    /** The directories kept whole, for cone mode; null when the file is read as patterns. */
    val recursive: Set<String>?,
    /** The directories whose own files are kept, for cone mode: those above each kept whole. */
    val parents: Set<String>,
    private val patterns: List<Pattern>,
    private val ignoreCase: Boolean,
) {
    val cone: Boolean get() = recursive != null

    /** Whether the file at [path] is kept in the working tree. */
    fun includes(path: String): Boolean {
        if (this === everything) return true
        val recursive = recursive
        if (recursive != null) {
            val directory = path.substringBeforeLast('/', "")
            return directory.isEmpty() || directory in parents || inRecursive(directory)
        }
        var at = path
        var directory = false
        while (true) {
            for (i in patterns.indices.reversed()) {
                val pattern = patterns[i]
                if (pattern.matches(at, directory, ignoreCase)) return !pattern.negative
            }
            if ('/' !in at) return false
            at = at.substringBeforeLast('/')
            directory = true
        }
    }

    /**
     * Whether the directory [directory], with no `/` at its end, lies wholly outside the cone, so that a sparse index
     * may keep it as one entry: never in a mode other than cone.
     */
    fun outsideCone(directory: String): Boolean {
        if (recursive == null || this === everything) return false
        return directory.isNotEmpty() && directory !in parents && !inRecursive(directory)
    }

    private fun inRecursive(directory: String): Boolean {
        val recursive = recursive ?: return false
        var at = directory
        while (true) {
            if (at in recursive) return true
            if ('/' !in at) return false
            at = at.substringBeforeLast('/')
        }
    }

    /** The directories kept whole, for `list` in cone mode, in git's order. */
    fun directories(): List<String> = recursive.orEmpty().sorted()

    companion object {
        /** Everything kept: what a sparse checkout with no pattern file does, as git reads it. */
        val everything = SparseRules(emptySet(), emptySet(), emptyList(), false)

        /**
         * The rules of a pattern file's [text]: in cone mode when [cone] and the text is in cone form, otherwise as
         * patterns.
         */
        fun read(text: String, cone: Boolean, ignoreCase: Boolean): SparseRules {
            if (cone) coneSets(text)?.let { (recursive, parents) -> return SparseRules(recursive, parents, emptyList(), ignoreCase) }
            return SparseRules(null, emptySet(), Pattern.ignoreFile(text, ""), ignoreCase)
        }

        /** The rules for the directories [directories] kept whole, in cone mode. */
        fun cone(directories: Collection<String>): SparseRules {
            val recursive = minimal(directories)
            return SparseRules(recursive, parentsOf(recursive), emptyList(), false)
        }

        /**
         * The directories kept whole and the parents a cone-mode file names, or null when it is not in that form: a line
         * keeping every file at the top and one leaving out every directory there, then `/dir/` for each directory,
         * followed by a line leaving out the directories in it where only its own files are kept.
         */
        private fun coneSets(text: String): Pair<Set<String>, Set<String>>? {
            val positive = LinkedHashSet<String>()
            val negative = LinkedHashSet<String>()
            var top = false
            for (raw in text.lines()) {
                val line = raw.trimEnd('\r')
                if (line.isBlank() || line.startsWith('#')) continue
                when {
                    line == "/*" -> top = true
                    line == "!/*/" -> {}
                    line.startsWith("!/") && line.endsWith("/*/") && line.length > 5 -> {
                        val directory = unescape(line.substring(2, line.length - 3)) ?: return null
                        if (directory !in positive) return null
                        negative += directory
                    }
                    line.startsWith("/") && line.endsWith("/") && line.length > 2 -> positive += unescape(line.substring(1, line.length - 1)) ?: return null
                    else -> return null
                }
            }
            if (!top) return null
            return (positive - negative) to negative
        }

        /** A directory as cone mode writes it, without the `\` git puts before a character a pattern would read. */
        private fun unescape(text: String): String? {
            val out = StringBuilder()
            var escaped = false
            for (c in text) {
                when {
                    escaped -> {
                        out.append(c)
                        escaped = false
                    }
                    c == '\\' -> escaped = true
                    c == '*' || c == '?' || c == '[' -> return null
                    else -> out.append(c)
                }
            }
            return if (escaped) null else out.toString()
        }

        /** [directories] without any that another of them holds already. */
        fun minimal(directories: Collection<String>): Set<String> {
            val sorted = directories.map { it.trim('/') }.filter { it.isNotEmpty() }.distinct().sorted()
            val kept = LinkedHashSet<String>()
            for (directory in sorted) {
                var at = directory
                var held = false
                while ('/' in at) {
                    at = at.substringBeforeLast('/')
                    if (at in kept) held = true
                }
                if (!held) kept += directory
            }
            return kept
        }

        /** Every directory above one of [recursive]. */
        fun parentsOf(recursive: Set<String>): Set<String> {
            val parents = LinkedHashSet<String>()
            for (directory in recursive) {
                var at = directory
                while ('/' in at) {
                    at = at.substringBeforeLast('/')
                    parents += at
                }
            }
            return parents
        }

        /** The pattern file cone mode writes for [directories] kept whole, as `git sparse-checkout set` writes it. */
        fun coneText(directories: Collection<String>): String {
            val recursive = minimal(directories)
            val parents = parentsOf(recursive)
            // As git writes it: the parents, each with the line leaving out what is below it, then the rest.
            val out = StringBuilder("/*\n!/*/\n")
            for (directory in parents.sorted()) out.append('/').append(escape(directory)).append("/\n!/").append(escape(directory)).append("/*/\n")
            for (directory in recursive.sorted()) out.append('/').append(escape(directory)).append("/\n")
            return out.toString()
        }

        private fun escape(directory: String): String = buildString {
            for (c in directory) {
                // git's glob-special characters, the ones it escapes here.
                if (c == '\\' || c == '*' || c == '?' || c == '[') append('\\')
                append(c)
            }
        }
    }
}
