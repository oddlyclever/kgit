package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.unsupported

/**
 * git's pathspecs, as gitglossary(7) describes them, from the top of the working tree: a path or directory, or a
 * pattern in which `*`, `?` and `[...]` match across `/` as git's default does, and the magic before it, in the long
 * form `:(glob,icase)` or the short `:!` and `:^` for exclude and `:/` for the top.
 *
 * - `glob`: the pattern is matched as a shell glob over the whole path, `*` stopping at `/` and `**` crossing it.
 * - `icase`: case is ignored.
 * - `literal`: no character is a wildcard.
 * - `exclude`: what it matches is taken away from what the others match; with no other, from everything.
 * - `top`: from the top, which every kgit path is already.
 *
 * Magic git has and kgit does not read, `attr`, is refused by name.
 *
 * @param normal makes a path as the caller's paths are: a working-tree path, without `.` or `..`.
 */
internal class Pathspec(specs: List<String>, normal: (String) -> String = { it }) {
    class Item(val text: String, val pattern: String, val glob: Boolean, val icase: Boolean, val literal: Boolean, val exclude: Boolean) {
        private val wild = !literal && pattern.any { it == '*' || it == '?' || it == '[' || it == '\\' }

        fun matches(path: String): Boolean {
            if (pattern.isEmpty()) return true
            val p = if (icase) pattern.lowercase() else pattern
            val t = if (icase) path.lowercase() else path
            val directory = p.trimEnd('/')
            if (t == directory || t.startsWith("$directory/")) return true
            if (!wild) return false
            return Wildmatch.matches(pattern.encodeToByteArray(), path.encodeToByteArray(), pathname = glob, ignoreCase = icase)
        }
    }

    val items: List<Item> = specs.map { parse(it, normal) }
    private val includes = items.filter { !it.exclude }
    private val excludes = items.filter { it.exclude }

    /** Whether nothing was given, which matches everything. */
    val isEmpty: Boolean get() = items.isEmpty()

    /** What the patterns given, not taken away, are: each must match something, as git asks. */
    val included: List<Item> get() = includes

    fun matches(path: String): Boolean = (includes.isEmpty() || includes.any { it.matches(path) }) && excludes.none { it.matches(path) }

    private fun parse(spec: String, normal: (String) -> String): Item {
        var glob = false
        var icase = false
        var literal = false
        var exclude = false
        var rest = spec
        if (rest.startsWith(":(")) {
            val end = rest.indexOf(')')
            if (end < 0) unsupported("$spec: the magic is not closed with )")
            for (word in rest.substring(2, end).split(',').map { it.trim() }.filter { it.isNotEmpty() }) when (word) {
                "glob" -> glob = true
                "icase" -> icase = true
                "literal" -> literal = true
                "exclude" -> exclude = true
                "top" -> {}
                else -> if (word.startsWith("attr:")) unsupported("$spec: attr magic is not read") else unsupported("$spec: there is no magic called $word")
            }
            rest = rest.substring(end + 1)
        } else if (rest.startsWith(":") && rest.length > 1 && rest[1] in "!^/") {
            var at = 1
            while (at < rest.length && rest[at] in "!^/") {
                if (rest[at] != '/') exclude = true
                at++
            }
            if (at < rest.length && rest[at] == ':') at++
            rest = rest.substring(at)
        }
        if (glob && literal) unsupported("$spec: glob and literal cannot go together")
        // A pattern keeps its wildcards and is not made normal; a path is.
        val wild = !literal && rest.any { it == '*' || it == '?' || it == '[' || it == '\\' }
        val pattern = if (wild || rest.isEmpty()) rest else normal(rest)
        return Item(spec, pattern, glob, icase, literal, exclude)
    }
}
