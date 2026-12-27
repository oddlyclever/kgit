package com.oddlyclever.kgit.internal

/** Which names a reference may have. They are paths below the repository, so this is also what keeps them there. */
internal object RefNames {
    /** Whether [name] is a whole name git allows: below `refs`, or one such as `HEAD` beside it. */
    fun isValid(name: String): Boolean {
        if ('/' !in name) return isBeside(name)
        return name.startsWith("refs/") && isWellFormed(name)
    }

    /** `HEAD`, `ORIG_HEAD` and the like: capitals only, so that `config` and `index` are not taken for references. */
    fun isBeside(name: String): Boolean = name.isNotEmpty() && name.all { it in 'A'..'Z' || it == '_' }

    /** The rules of `git check-ref-format`, for a name with or without `refs/` in front. */
    fun isWellFormed(name: String): Boolean {
        if (name.isEmpty() || name == "@" || name.endsWith('.') || ".." in name || "@{" in name) return false
        if (name.any { it <= ' ' || it == '\u007f' || it in "~^:?*[\\" }) return false
        return name.split('/').all { it.isNotEmpty() && !it.startsWith('.') && !it.endsWith(".lock") }
    }

    /** Whether each worktree has its own [name], as each has its own `HEAD`. The rest belong to all of them. */
    fun isPerWorktree(name: String): Boolean =
        '/' !in name || name.startsWith("refs/worktree/") || name.startsWith("refs/bisect/") || name.startsWith("refs/rewritten/")

    /** The order of the names as UTF-8, which is git's. Text compares the same but for characters written in two halves. */
    val order: Comparator<String> = Comparator { a, b ->
        val common = minOf(a.length, b.length)
        for (i in 0 until common) if (a[i] != b[i]) return@Comparator rank(a[i]) - rank(b[i])
        a.length - b.length
    }

    private fun rank(char: Char): Int = if (char.isSurrogate()) char.code + 0x10000 else char.code
}
