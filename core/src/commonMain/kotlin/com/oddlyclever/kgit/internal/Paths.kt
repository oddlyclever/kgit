package com.oddlyclever.kgit.internal

/** Paths as text, with `/` between their parts. */
internal object Paths {
    /** Whether [path] says where it is by itself, and not from the directory it is read in. */
    fun isAbsolute(path: String): Boolean =
        path.startsWith('/') || path.length > 2 && path[1] == ':' && path[2] == '/' && path[0].isLetter()

    /** [path] as seen from the directory [from]. */
    fun resolve(from: String, path: String): String = when {
        isAbsolute(path) -> path
        from.endsWith('/') -> from + path
        else -> "$from/$path"
    }

    /** The directory [path] is in, or null for a root. [path] has no `.`, `..` or `/` at its end. */
    fun parent(path: String): String? {
        val cut = path.lastIndexOf('/')
        return when {
            cut < 0 || cut == path.length - 1 -> null
            cut == 0 -> "/"
            cut == 2 && path[1] == ':' -> path.substring(0, 3)
            else -> path.substring(0, cut)
        }
    }

    fun name(path: String): String = path.substringAfterLast('/')

    /**
     * [to] as a path from the directory [from], both from the same root, with `..` for each part of [from] not shared:
     * as git writes where a submodule's repository is from its working tree, and back.
     */
    fun relative(from: String, to: String): String {
        val a = from.split('/').filter { it.isNotEmpty() }
        val b = to.split('/').filter { it.isNotEmpty() }
        var shared = 0
        while (shared < a.size && shared < b.size && a[shared] == b[shared]) shared++
        return (List(a.size - shared) { ".." } + b.drop(shared)).joinToString("/").ifEmpty { "." }
    }

    /**
     * [path] from the root, its `.` and `..` worked out by their text alone: right only where there are no links. A
     * Windows drive stays in front, `C:/`, and is a root: `..` does not leave it.
     */
    fun normal(path: String): String {
        val drive = if (isAbsolute(path) && !path.startsWith('/')) path.substring(0, 2) else ""
        val parts = ArrayList<String>()
        for (part in path.substring(drive.length).split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> parts.removeLastOrNull()
                else -> parts += part
            }
        }
        return parts.joinToString("/", prefix = "$drive/")
    }

    /**
     * Whether a part of [path] is a name Windows gives to a device, `CON` or `com1.txt`, which opens the device and
     * waits on it wherever the path says it is.
     */
    fun namesWindowsDevice(path: String): Boolean = path.split('/').any { part ->
        val stem = part.substringBefore('.').substringBefore(':').trimEnd(' ').uppercase()
        when (stem.length) {
            3 -> stem == "CON" || stem == "PRN" || stem == "AUX" || stem == "NUL"
            4 -> (stem.startsWith("COM") || stem.startsWith("LPT")) && (stem[3] in '0'..'9' || stem[3] in "\u00b9\u00b2\u00b3")
            else -> stem == "CONIN$" || stem == "CONOUT$"
        }
    }
}
