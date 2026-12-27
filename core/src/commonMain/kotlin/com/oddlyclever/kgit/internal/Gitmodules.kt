package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.refused
import com.oddlyclever.kgit.unsupported
import com.oddlyclever.kgit.unwritable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One submodule as `.gitmodules` describes it, under [name]. Every value is as written, or null when it is not. */
internal class ModuleEntry(
    val name: String,
    val path: String?,
    val url: String?,
    val branch: String?,
    val update: String?,
    val ignore: String?,
    /** `submodule.<name>.shallow`: whether a clone of it should be shallow when shallow clones are recommended. */
    val shallow: Boolean? = null,
)

/**
 * `.gitmodules`, which names each submodule and says where it is and where it comes from, in git's configuration syntax;
 * and the checks git makes of what it says before acting on it, since anyone who can push to a repository can write it.
 */
internal object Gitmodules {
    /** Every submodule [text] describes, in the order they first appear. */
    fun parse(text: String): List<ModuleEntry> {
        val config = Config.read(text)
        val names = LinkedHashSet<String>()
        for (key in config.keys) {
            if (!key.startsWith("submodule.")) continue
            val rest = key.removePrefix("submodule.")
            if ('.' !in rest) continue
            names += rest.substringBeforeLast('.')
        }
        return names.map { name ->
            ModuleEntry(
                name,
                config["submodule.$name.path"],
                config["submodule.$name.url"],
                config["submodule.$name.branch"],
                config["submodule.$name.update"],
                config["submodule.$name.ignore"],
                config.boolean("submodule.$name.shallow"),
            )
        }
    }

    /**
     * Refuses a name git would not use: an empty one, or one with a `..` part between `/` or `\`, which would put the
     * submodule's repository outside `.git/modules`.
     */
    fun checkName(name: String) {
        if (name.isEmpty()) refused("A submodule has an empty name")
        if (name.split('/', '\\').any { it == ".." }) refused("The submodule name \"${shown(name)}\" has a .. in it, which git refuses as it could lead outside .git/modules")
        if (name.any { it.code < 0x20 }) refused("The submodule name \"${shown(name)}\" has a control character in it")
    }

    /**
     * Refuses a path that is not one inside the working tree: absolute, with an empty, `.` or `..` part, a `.git` part in
     * any case, or a backslash, which Windows takes for `/`. Returns it.
     */
    fun checkPath(path: String): String {
        if (path.isEmpty() || path.startsWith('/') || (path.length > 1 && path[1] == ':')) refused("The submodule path \"${shown(path)}\" is not inside the working tree")
        if ('\\' in path || path.any { it.code < 0x20 }) refused("The submodule path \"${shown(path)}\" has a character git refuses in a path")
        for (part in path.split('/')) {
            when {
                part.isEmpty() || part == "." || part == ".." -> refused("The submodule path \"${shown(path)}\" is not inside the working tree")
                part.trimEnd('.', ' ').equals(".git", ignoreCase = true) -> refused("The submodule path \"${shown(path)}\" is inside git's own directory")
            }
        }
        if (Paths.namesWindowsDevice(path)) refused("The submodule path \"${shown(path)}\" names a device on Windows")
        return path
    }

    /**
     * [url] as git resolves a submodule's address: one beginning `./` or `../` is taken from [base], the address of the
     * repository's remote, each `../` going up a part of it; any other is as it is. A relative one with no [base] is
     * refused: git would take it from the repository's own folder, a local path kgit does not fetch from.
     */
    fun resolve(url: String, base: String?): String {
        if (!url.startsWith("./") && !url.startsWith("../")) return url
        if (base == null) refused("The submodule address \"${shown(url)}\" is relative, and the repository has no remote to take it from")
        val scheme = base.indexOf("://")
        if (scheme < 0 && SshAddress.isOne(base)) return resolveFrom(url, base)
        if (scheme < 0) refused("The submodule address \"${shown(url)}\" is relative to ${shown(base)}, which kgit does not fetch from")
        val host = base.indexOf('/', scheme + 3).let { if (it < 0) base.length else it }
        return below(url, base, base.substring(0, host), base.substring(host), "/")
    }

    /** [resolve] from `host:path`, whose path may be from the user's own folder, and then has no `/` to begin it. */
    private fun resolveFrom(url: String, base: String): String {
        val host = base.indexOf(':', base.indexOf(']') + 1) + 1
        return below(url, base, base.substring(0, host), base.substring(host), if (base.startsWith("/", host)) "/" else "")
    }

    /** [url] taken from [path] below [start], the two parts of [base], with [between] put between them. */
    private fun below(url: String, base: String, start: String, path: String, between: String): String {
        val parts = path.trimEnd('/').split('/').filter { it.isNotEmpty() }.toMutableList()
        var rest = url
        while (true) {
            rest = when {
                rest.startsWith("../") -> {
                    if (parts.isEmpty()) refused("The submodule address \"${shown(url)}\" goes above the top of ${shown(base)}")
                    parts.removeAt(parts.size - 1)
                    rest.removePrefix("../")
                }
                rest.startsWith("./") -> rest.removePrefix("./")
                else -> break
            }
        }
        val joined = (parts + rest.trimEnd('/')).filter { it.isNotEmpty() }.joinToString("/")
        return if (joined.isEmpty()) start else "$start$between$joined"
    }

    /**
     * Refuses an address kgit will not fetch a submodule from: one that begins with `-`, which a command would take for an
     * option, one with a control character, and any that is not `https://`, SSH, or `http://` to this machine, such as a
     * local path or `file://`.
     */
    fun checkAddress(url: String) {
        if (url.startsWith('-')) refused("The submodule address \"${shown(url)}\" begins with -, which git refuses")
        if (url.any { it.code < 0x20 || it.code == 0x7f }) refused("The submodule address \"${shown(url)}\" has a control character in it")
        val lower = url.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://") && !SshAddress.isOne(url)) {
            unsupported("kgit fetches submodules over HTTPS or SSH, and \"${shown(url)}\" is not an address of either")
        }
        Connection.checkAddress(url)
    }

    /**
     * Refuses an update mode kgit does not carry out, as `submodule.<name>.update` sets it: a command, which is never run,
     * and `rebase` and `merge`. Null for none set, `checkout` and `none` are taken.
     */
    fun checkUpdate(name: String, mode: String?) {
        when {
            mode == null || mode == "checkout" || mode == "none" || mode == "rebase" || mode == "merge" -> {}
            mode.startsWith("!") -> refused("The submodule $name is to be updated by running a command, which kgit never does")
            else -> refused("The submodule $name has the update mode \"${shown(mode)}\", which git does not know")
        }
    }

    /** Whether [path] matches one of git's `submodule.active` pathspecs. */
    fun activeBy(patterns: List<String>, path: String): Boolean {
        var active = false
        for (pattern in patterns) {
            val negative = pattern.startsWith(":!") || pattern.startsWith(":^") || pattern.startsWith(":(exclude)")
            val text = pattern.removePrefix(":(exclude)").removePrefix(":!").removePrefix(":^")
            val matched = text.isEmpty() || text == "." || path == text.trimEnd('/') || path.startsWith(text.trimEnd('/') + "/") ||
                Wildmatch.matches(text.encodeToByteArray(), path.encodeToByteArray(), pathname = false)
            if (matched) {
                if (negative) return false
                active = true
            }
        }
        return active
    }

    fun shown(text: String) = text.take(200)
}

/**
 * Edits a configuration file as git does: under `path.lock`, which no one else may hold meanwhile, the file read, given
 * to [edit], and what it returns moved over it in one step.
 */
internal suspend fun WritableGitStorage.editConfig(path: String, limits: GitLimits, edit: (String) -> String) {
    Paths.parent(path)?.let { makeDirectory(it) }
    val lock = "$path.lock"
    val output = create(lock)
    try {
        val before = readWhole(path, limits)?.decodeToString().orEmpty()
        output.write(edit(before).encodeToByteArray())
        output.close()
        if (kind(path) == StorageKind.Directory) unwritable(path, "a directory is there")
        move(lock, path)
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            bestEffort { output.close() }
            bestEffort { remove(lock) }
        }
        throw e
    }
}

/** Editing the text of a configuration file, section by section, keeping everything else as it was written. */
internal object ConfigText {
    private val header = Regex("""^\s*\[\s*([A-Za-z0-9.-]+)(?:\s+"((?:[^"\\]|\\.)*)")?\s*\]""")

    /** The section and subsection a header line opens, the section in lower case; null when [line] is not a header. */
    private fun sectionOf(line: String): Pair<String, String?>? {
        val match = header.find(line) ?: return null
        val subsection = match.groupValues[2].takeIf { match.groups[2] != null }?.replace(Regex("""\\(.)"""), "$1")
        return match.groupValues[1].lowercase() to subsection
    }

    /**
     * [text] with `name` in the `[section]` with no subsection set to [setTo]: the line that sets it now replaced, or
     * one added to the section, or the section added at the end.
     */
    fun setValue(text: String, section: String, name: String, setTo: String): String {
        val lines = text.split('\n').let { if (text.endsWith('\n')) it.dropLast(1) else it }.toMutableList()
        val written = ConfigWriter().also { it.value(name, setTo) }.bytes().decodeToString().trimEnd('\n')
        var inside = false
        var last = -1
        val setting = Regex("""^\s*${Regex.escape(name)}\s*(=|$)""", RegexOption.IGNORE_CASE)
        for ((i, line) in lines.withIndex()) {
            sectionOf(line)?.let { inside = it.first == section && it.second == null }
            if (!inside) continue
            if (sectionOf(line) == null && setting.containsMatchIn(line)) {
                lines[i] = written
                return lines.joinToString("\n", postfix = "\n")
            }
            last = i
        }
        if (last < 0) {
            lines += "[$section]"
            lines += written
        } else {
            lines.add(last + 1, written)
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    /** [text] without every `[section "subsection"]` and what is in it. */
    fun removeSection(text: String, section: String, subsection: String): String {
        val out = StringBuilder()
        var dropping = false
        for (line in text.split('\n').let { if (text.endsWith('\n')) it.dropLast(1) else it }) {
            sectionOf(line)?.let { dropping = it.first == section && it.second == subsection }
            if (!dropping) out.append(line).append('\n')
        }
        return out.toString()
    }

    /** Whether [text] has a `[section "subsection"]`. */
    fun hasSection(text: String, section: String, subsection: String): Boolean =
        text.split('\n').any { line -> sectionOf(line)?.let { it.first == section && it.second == subsection } == true }

    /**
     * [text] with each of [values] that `[section "subsection"]` does not have yet: added to the end of its last such
     * section, or a new section at the end of the file.
     */
    fun addMissing(text: String, section: String, subsection: String, values: List<Pair<String, String>>, present: (String) -> Boolean): String {
        val missing = values.filter { !present(it.first) }
        if (missing.isEmpty()) return text
        val lines = text.split('\n').let { if (text.endsWith('\n')) it.dropLast(1) else it }.toMutableList()
        var at = -1
        var inside = false
        for ((i, line) in lines.withIndex()) {
            sectionOf(line)?.let { inside = it.first == section && it.second == subsection }
            if (inside) at = i
        }
        val written = ConfigWriter().also { w -> missing.forEach { (key, setTo) -> w.value(key, setTo) } }.bytes().decodeToString().trimEnd('\n').split('\n')
        if (at < 0) {
            val added = ConfigWriter().also { it.section(section, subsection) }.bytes().decodeToString().trimEnd('\n')
            lines += added
            lines += written
        } else {
            lines.addAll(at + 1, written)
        }
        return lines.joinToString("\n", postfix = "\n")
    }
}
