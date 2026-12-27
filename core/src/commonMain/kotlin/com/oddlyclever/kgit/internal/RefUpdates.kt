package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.Person
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.conflict
import com.oddlyclever.kgit.damaged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Changes to references as git makes them: under each one's lock, from the value it was expected to have. */
internal class RefUpdates(
    private val storage: WritableGitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    /** Whether git keeps reflogs here: `core.logAllRefUpdates`, true unless the repository is bare. */
    private val logAll: Boolean,
) {
    /** Where [name] is kept: `HEAD` and other per-worktree names in [gitDirectory], the rest in [commonDirectory]. */
    private fun directoryOf(name: String) = if (name == "HEAD" || !name.startsWith("refs/")) gitDirectory else commonDirectory

    /** What [name] names directly now: its loose file, or else `packed-refs`; null when it is not there. */
    suspend fun current(name: String): ObjectId? {
        val loose = storage.readWhole("${directoryOf(name)}/$name", limits)?.decodeToString()?.trim()
        if (loose != null) return ObjectId.parseOrNull(loose) ?: damaged("$name does not name an object")
        return packed()[name]
    }

    /**
     * Points [name] at [new], from [expected], which is null for a name that must not exist yet. Another program that
     * moved it meanwhile is refused: the value is checked again once git's lock is held.
     */
    suspend fun update(name: String, expected: ObjectId?, new: ObjectId, log: Pair<Person, String>?) {
        val path = "${directoryOf(name)}/$name"
        Paths.parent(path)?.let { storage.makeDirectory(it) }
        val lock = "$path.lock"
        val output = storage.create(lock)
        try {
            val now = current(name)
            if (now != expected) conflict("$name moved meanwhile: it names ${now ?: "nothing"}, not ${expected ?: "nothing"}")
            output.write("$new\n".encodeToByteArray())
            output.close()
            storage.move(lock, path)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                bestEffort { output.close() }
                bestEffort { storage.remove(lock) }
            }
            throw e
        }
        if (log != null) log(name, expected, new, log.first, log.second)
    }

    /** Removes [name], loose and packed, and its reflog. */
    suspend fun delete(name: String) {
        val path = "${directoryOf(name)}/$name"
        if (name in packed()) {
            val text = storage.readWhole("$commonDirectory/packed-refs", limits)?.decodeToString().orEmpty()
            val lines = text.lines()
            val kept = ArrayList<String>()
            var skipping = false
            for (line in lines) {
                if (skipping && line.startsWith("^")) continue
                skipping = line.length > ObjectId.DIGITS && line.substring(ObjectId.DIGITS + 1) == name && line[ObjectId.DIGITS] == ' '
                if (!skipping) kept += line
            }
            storage.replace("$commonDirectory/packed-refs", kept.joinToString("\n").encodeToByteArray())
        }
        storage.remove(path)
        storage.remove("${directoryOf(name)}/logs/$name")
        // The directories it leaves empty go, as git's do.
        var parent = Paths.parent(path)
        while (parent != null && parent != "${directoryOf(name)}/refs" && storage.list(parent).isEmpty()) {
            storage.remove(parent)
            parent = Paths.parent(parent)
        }
    }

    /** Adds a line to [name]'s reflog, as git does where it keeps one. */
    suspend fun log(name: String, old: ObjectId?, new: ObjectId, who: Person, message: String) {
        val path = "${directoryOf(name)}/logs/$name"
        val keeps = name == "HEAD" || name.startsWith("refs/heads/") || name.startsWith("refs/remotes/") || name.startsWith("refs/notes/")
        if (!(logAll && keeps) && storage.stat(path) == null) return
        val said = message.lineSequence().first()
        val line = "${old ?: ZERO} $new ${who.line()}${if (said.isEmpty()) "" else "\t$said"}\n"
        val before = storage.readWhole(path, limits) ?: ByteArray(0)
        storage.replace(path, before + line.encodeToByteArray())
    }

    /** Moves [name]'s reflog to [to], for a branch renamed. */
    suspend fun moveLog(name: String, to: String) {
        val from = "${directoryOf(name)}/logs/$name"
        if (storage.stat(from) == null) return
        val target = "${directoryOf(to)}/logs/$to"
        Paths.parent(target)?.let { storage.makeDirectory(it) }
        storage.move(from, target)
    }

    private suspend fun packed(): Map<String, ObjectId> {
        val text = storage.readWhole("$commonDirectory/packed-refs", limits)?.decodeToString() ?: return emptyMap()
        return buildMap {
            for (line in text.lineSequence()) {
                if (line.isEmpty() || line[0] == '#' || line[0] == '^' || line.length <= ObjectId.DIGITS) continue
                ObjectId.parseOrNull(line.take(ObjectId.DIGITS))?.let { put(line.substring(ObjectId.DIGITS + 1), it) }
            }
        }
    }

    companion object {
        val ZERO = "0".repeat(ObjectId.DIGITS)
    }
}

/** A git configuration file's text with the section `[section "subsection"]` taken out, or renamed to [renamed]. */
internal fun withoutSection(text: String, section: String, subsection: String, renamed: String? = null): String {
    val out = StringBuilder()
    var inside = false
    val header = Regex("""^\s*\[\s*([A-Za-z0-9.\-]+)(?:\s+"((?:[^"\\]|\\.)*)")?\s*\]""")
    for (line in text.lineSequence()) {
        val match = header.find(line)
        if (match != null) {
            inside = match.groupValues[1].equals(section, ignoreCase = true) && match.groupValues[2] == subsection
            if (inside && renamed != null) {
                out.append("[$section \"$renamed\"]\n")
                continue
            }
        }
        if (inside && renamed == null) continue
        out.append(line).append('\n')
    }
    return out.toString().trimEnd('\n') + if (text.endsWith("\n") || text.isEmpty()) "\n" else ""
}
