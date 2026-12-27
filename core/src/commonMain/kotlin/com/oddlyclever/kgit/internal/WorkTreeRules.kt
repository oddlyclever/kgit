package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage

/**
 * Which files of a working tree git ignores: `.gitignore` in each directory, `.git/info/exclude`, and a file of the
 * person's own when the application names one. A directory's `.gitignore` is read once.
 */
internal class Ignores(
    private val storage: GitStorage,
    private val workTree: String,
    commonDirectory: String,
    private val limits: GitLimits,
    private val ignoreCase: Boolean,
    private val outside: List<Pattern>,
) {
    private val read = HashMap<String, List<Pattern>>()
    private val exclude = PatternSource(storage, "$commonDirectory/info/exclude", limits)

    /**
     * Whether [path], from the top of the working tree, is ignored by the patterns that reach it. Whether the directory
     * it is in is ignored is for the caller to have asked first: git never looks inside one.
     */
    suspend fun ignored(path: String, directory: Boolean): Boolean {
        // The nearest .gitignore first, then those above it, then info/exclude, then the person's own: the first list
        // with a pattern that matches decides, and within one list the last such pattern does.
        var dir = path
        while (true) {
            val cut = dir.lastIndexOf('/')
            dir = if (cut < 0) "" else dir.substring(0, cut)
            decide(patternsOf(dir), path, directory)?.let { return it }
            if (dir.isEmpty()) break
        }
        decide(exclude.patterns(""), path, directory)?.let { return it }
        return decide(outside, path, directory) ?: false
    }

    private fun decide(patterns: List<Pattern>, path: String, directory: Boolean): Boolean? {
        for (i in patterns.indices.reversed()) if (patterns[i].matches(path, directory, ignoreCase)) return !patterns[i].negative
        return null
    }

    private suspend fun patternsOf(dir: String): List<Pattern> = read.getOrPut(dir) {
        val base = if (dir.isEmpty()) "" else "$dir/"
        val file = if (dir.isEmpty()) "$workTree/.gitignore" else "$workTree/$dir/.gitignore"
        storage.readWhole(file, limits)?.let { Pattern.ignoreFile(it.decodeToString(), base) }.orEmpty()
    }

    companion object {
        /** The patterns of a file outside the working tree, the person's own excludes, which apply everywhere. */
        suspend fun outside(storage: GitStorage, path: String?, limits: GitLimits): List<Pattern> =
            path?.let { storage.readWhole(it, limits) }?.let { Pattern.ignoreFile(it.decodeToString(), "") }.orEmpty()
    }
}

/** A file of patterns read when first wanted. */
internal class PatternSource(private val storage: GitStorage, private val path: String, private val limits: GitLimits) {
    private var patterns: List<Pattern>? = null

    suspend fun patterns(base: String): List<Pattern> =
        patterns ?: (storage.readWhole(path, limits)?.let { Pattern.ignoreFile(it.decodeToString(), base) }.orEmpty()).also { patterns = it }
}

/**
 * The attributes `.gitattributes` gives a path: those in each directory from the top down to the path's own, then
 * `.git/info/attributes`, each overriding what came before. Only what decides how a file is stored is asked for.
 *
 * @param staged reads the `.gitattributes` staged at a path, for one that is missing from the working tree.
 * @param coming reads the `.gitattributes` about to be written at a path, which counts in place of what is there.
 */
internal class Attributes(
    private val storage: GitStorage,
    private val workTree: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val ignoreCase: Boolean,
    private val staged: (suspend (String) -> ByteArray?)? = null,
    private val coming: (suspend (String) -> ByteArray?)? = null,
) {
    private val read = HashMap<String, List<Pattern>>()
    private var info: List<Pattern>? = null

    /**
     * Each attribute set for [path]: [SET], [UNSET], or its value. One not there is unspecified.
     *
     * As git decides it, the last pattern to say anything of an attribute has the last word, `!attribute` among them, and
     * a macro gives what it stands for only where the last word on the macro itself is that it is set.
     */
    suspend fun of(path: String): Map<String, String> {
        val macros = HashMap<String, String>(BUILT_IN)
        val matched = ArrayList<String>()
        val dirs = ArrayList<String>()
        var dir = path
        while (true) {
            val cut = dir.lastIndexOf('/')
            dir = if (cut < 0) "" else dir.substring(0, cut)
            dirs += dir
            if (dir.isEmpty()) break
        }
        val files = dirs.reversed().map { patternsOf(it) } + listOf(infoPatterns())
        for ((index, patterns) in files.withIndex()) {
            // git takes macros only from the top .gitattributes and from info/attributes.
            val macrosAllowed = index == 0 || index == files.size - 1
            for (pattern in patterns) {
                if (pattern.base == Pattern.MACRO) {
                    if (macrosAllowed) macros[pattern.pattern()] = pattern.rest
                    continue
                }
                if (pattern.matches(path, directory = false, ignoreCase)) matched += pattern.rest
            }
        }
        val values = HashMap<String, String>()
        for (assignments in matched.asReversed()) apply(assignments, values, macros)
        return values.filterValues { it != UNSPECIFIED }
    }

    /** Takes from [assignments], last first, what nothing after them has said already. */
    private fun apply(assignments: String, values: MutableMap<String, String>, macros: Map<String, String>) {
        for (token in assignments.split(' ', '\t').filter(String::isNotEmpty).asReversed()) {
            val (name, value) = when {
                token.startsWith('-') -> token.substring(1) to UNSET
                token.startsWith('!') -> token.substring(1) to UNSPECIFIED
                '=' in token -> token.substringBefore('=') to token.substringAfter('=')
                else -> token to SET
            }
            if (name in values) continue
            values[name] = value
            // Each name is settled once, so a macro that names itself ends here too.
            if (value == SET) macros[name]?.let { apply(it, values, macros) }
        }
    }

    private suspend fun patternsOf(dir: String): List<Pattern> = read.getOrPut(dir) {
        val base = if (dir.isEmpty()) "" else "$dir/"
        val file = "$base.gitattributes"
        (coming?.invoke(file) ?: storage.readWhole("$workTree/$file", limits) ?: staged?.invoke(file))?.let { Pattern.attributesFile(it.decodeToString(), base) }.orEmpty()
    }

    private suspend fun infoPatterns(): List<Pattern> = info
        ?: (storage.readWhole("$commonDirectory/info/attributes", limits)?.let { Pattern.attributesFile(it.decodeToString(), "") }.orEmpty()).also { info = it }

    companion object {
        const val SET = "\u0000set"
        const val UNSET = "\u0000unset"
        private const val UNSPECIFIED = "\u0000unspecified"
        private val BUILT_IN = mapOf("binary" to "-diff -merge -text")
    }
}

/**
 * How git turns a file of the working tree into what it stores, and back, as far as line endings go: `core.autocrlf`,
 * `core.eol`, and the `text`, `eol` and `crlf` attributes. A filter of the repository's own, such as Git LFS's, runs a
 * program, which kgit does not: a file under one is written as it is, and refused where it would be stored; see
 * [Storing].
 *
 * Where nothing says which line endings a text file has in the working tree, git uses the system's own; kgit uses LF on
 * every system, Windows among them, where git for Windows usually has `core.autocrlf` set instead.
 */
internal class LineEndings(private val autocrlf: String?, private val eol: String? = null) {
    /** git's own names for what it does with a file's line endings. */
    private enum class Action { Binary, Text, TextInput, TextCrlf, Auto, AutoInput, AutoCrlf }

    private val auto: String? = when (autocrlf?.lowercase()) {
        "true", "yes", "on", "1" -> "true"
        "input" -> "input"
        else -> null
    }

    private fun action(attributes: Map<String, String>): Action {
        var action = when (attributes["text"]) {
            Attributes.SET -> Action.Text
            Attributes.UNSET -> Action.Binary
            "auto" -> Action.Auto
            else -> null
        }
        if (action == null) action = when (attributes["crlf"]) {
            Attributes.SET -> Action.Text
            Attributes.UNSET -> Action.Binary
            "input" -> Action.TextInput
            else -> null
        }
        val eol = attributes["eol"]
        action = when {
            action == Action.Auto && eol == "lf" -> Action.AutoInput
            action == Action.Auto && eol == "crlf" -> Action.AutoCrlf
            action != Action.Binary && eol == "lf" -> Action.TextInput
            action != Action.Binary && eol == "crlf" -> Action.TextCrlf
            else -> action
        }
        if (action == Action.Text) action = if (crlfInWorkTree()) Action.TextCrlf else Action.TextInput
        return action ?: when (auto) {
            "true" -> Action.AutoCrlf
            "input" -> Action.AutoInput
            else -> Action.Binary
        }
    }

    private fun crlfInWorkTree(): Boolean = when {
        auto == "true" -> true
        auto == "input" -> false
        else -> eol?.lowercase() == "crlf"
    }

    private fun Action.guess() = this == Action.Auto || this == Action.AutoInput || this == Action.AutoCrlf

    /**
     * [content] as git stores it: CRLF made LF where the file is text. A guess of text, with `text=auto` or
     * `core.autocrlf`, leaves a file that looks binary alone, and one whose staged version has a CR in it, as git does
     * to avoid changing a file someone committed with CRLF; [staged] reads that version when it is needed.
     */
    suspend fun clean(content: ByteArray, attributes: Map<String, String>, staged: suspend () -> ByteArray?): ByteArray {
        val action = action(attributes)
        if (action == Action.Binary || content.isEmpty()) return content
        val stats = Stats(content)
        if (stats.crlf == 0) return content
        if (action.guess()) {
            if (stats.binary) return content
            if (staged()?.any { it == CR } == true) return content
        }
        val out = ByteArray(content.size - stats.crlf)
        var o = 0
        for (i in content.indices) {
            val c = content[i]
            // A guess has already turned down a file with a lone CR, so every CR goes; text keeps a lone one.
            if (c == CR && (action.guess() || (i + 1 < content.size && content[i + 1] == LF))) continue
            out[o++] = c
        }
        return if (o == out.size) out else out.copyOf(o)
    }

    /** [stored], as git writes it into the working tree: LF made CRLF where the file is text and wants CRLF there. */
    fun smudge(stored: ByteArray, attributes: Map<String, String>): ByteArray {
        val action = action(attributes)
        val crlf = when (action) {
            Action.TextCrlf, Action.AutoCrlf -> true
            Action.Auto -> crlfInWorkTree()
            else -> false
        }
        if (!crlf || stored.isEmpty()) return stored
        val stats = Stats(stored)
        if (stats.loneLf == 0) return stored
        if (action.guess() && (stats.loneCr > 0 || stats.crlf > 0 || stats.binary)) return stored
        val out = ByteArray(stored.size + stats.loneLf)
        var o = 0
        for (i in stored.indices) {
            val c = stored[i]
            if (c == LF && (i == 0 || stored[i - 1] != CR)) out[o++] = CR
            out[o++] = c
        }
        return out
    }

    /** Counted as git counts to guess whether a file is text. */
    class Stats(content: ByteArray) {
        var nul = 0
        var loneCr = 0
        var crlf = 0
        var loneLf = 0
        var printable = 0
        var nonPrintable = 0

        init {
            var i = 0
            while (i < content.size) {
                val c = content[i].toInt() and 0xff
                when {
                    c == 13 -> if (i + 1 < content.size && content[i + 1] == LF) {
                        crlf++
                        i++
                    } else {
                        loneCr++
                    }
                    c == 10 -> loneLf++
                    c == 127 -> nonPrintable++
                    c < 32 -> when (c) {
                        8, 9, 27, 12 -> printable++
                        0 -> {
                            nul++
                            nonPrintable++
                        }
                        else -> nonPrintable++
                    }
                    else -> printable++
                }
                i++
            }
            // A file ending in ^Z, as some old editors write, is not counted the less text for it.
            if (content.isNotEmpty() && content.last().toInt() == 26) nonPrintable--
        }

        val binary: Boolean get() = loneCr > 0 || nul > 0 || (printable shr 7) < nonPrintable
    }

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
