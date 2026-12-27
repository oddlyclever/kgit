package com.oddlyclever.kgit.internal

import com.oddlyclever.kgit.Commit
import com.oddlyclever.kgit.GitLimits
import com.oddlyclever.kgit.GitStorage
import com.oddlyclever.kgit.ObjectDatabase
import com.oddlyclever.kgit.ObjectId
import com.oddlyclever.kgit.References
import com.oddlyclever.kgit.StorageKind
import com.oddlyclever.kgit.WritableGitStorage
import com.oddlyclever.kgit.unsupported
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Expiring reflog entries, as `git reflog expire --all` does, which `git gc` runs first.
 *
 * Each entry older than its reference's expiry goes. An entry older than the expiry for unreachable entries goes too
 * when a commit it names, before or after, is not reachable from the reference's current value; for `HEAD`, from any
 * reference. A reflog whose reference is gone, or names no commit, has every such entry go. A name that is missing, or
 * names something other than a commit, counts as reachable, and a name of nothing, as a new reference's first entry
 * has, is reachable.
 *
 * The expiries are `gc.reflogExpire` and `gc.reflogExpireUnreachable`, 90 and 30 days unless set, as git documents
 * them; `gc.<pattern>.reflogExpire` and `gc.<pattern>.reflogExpireUnreachable` speak for the references the pattern
 * matches, the first pattern in the configuration that matches deciding, and what such a pattern leaves unset is never.
 * A value is `never` or `false` for never, `now` for anything older than this second, `all` for everything, an age as
 * `90.days.ago`, `90 days ago` or `90.days`, or a moment as seconds since 1970.
 *
 * Every reflog is rewritten under its reference's lock, as git rewrites it, so a reference git is moving meanwhile is
 * not lost a line, and each entry kept is written as git writes it, a tab before its message even when that is empty.
 * The file stays, empty where every entry went. The old values of the entries kept are left as they were, and a
 * reflog whose reference git holds locked is passed over.
 */
internal class ReflogExpiry(
    private val storage: GitStorage,
    private val gitDirectory: String,
    private val commonDirectory: String,
    private val limits: GitLimits,
    private val objects: ObjectDatabase,
    private val references: References,
    private val config: suspend () -> Config,
) {
    /** Expires every reflog of the repository, its other checkouts' included; returns how many entries went. */
    suspend fun run(): Int {
        val writable = storage as? WritableGitStorage ?: unsupported("The repository's storage cannot be written")
        val config = config()
        val now = Clock.System.now().epochSeconds
        val policy = Policy(config, now)
        val shallow = Shallow.read(storage, commonDirectory, limits)
        val reach = Reach(shallow)
        var removed = 0
        val directories = buildList {
            add(commonDirectory)
            if (gitDirectory != commonDirectory) add(gitDirectory)
            for (name in storage.list("$commonDirectory/worktrees")) add("$commonDirectory/worktrees/$name")
        }.distinct()
        for (directory in directories) {
            val own = directory != commonDirectory
            val logs = ArrayList<String>()
            listLogs("$directory/logs", "", logs, 0)
            for (name in logs.sorted()) {
                // A checkout's own directory holds its HEAD and per-checkout references; the shared ones are logged in common.
                if (own && name.startsWith("refs/") && !perCheckout(name)) continue
                removed += expire(writable, directory, name, policy, reach, now)
            }
        }
        return removed
    }

    private suspend fun listLogs(path: String, prefix: String, into: MutableList<String>, depth: Int) {
        if (depth > MOST_DEPTH) return
        for (entry in storage.list(path)) {
            if (entry.endsWith(".lock")) continue
            val name = if (prefix.isEmpty()) entry else "$prefix/$entry"
            when (storage.kind("$path/$entry")) {
                StorageKind.Directory -> listLogs("$path/$entry", name, into, depth + 1)
                StorageKind.File -> into += name
                else -> {}
            }
        }
    }

    private fun perCheckout(name: String) = name.startsWith("refs/bisect/") || name.startsWith("refs/worktree/") || name.startsWith("refs/rewritten/")

    /** Expires [name]'s reflog in [directory]; returns how many entries went. */
    private suspend fun expire(writable: WritableGitStorage, directory: String, name: String, policy: Policy, reach: Reach, now: Long): Int {
        val logPath = "$directory/logs/$name"
        val (total, unreachable) = policy.of(name)
        if (storage.stat(logPath) == null) return 0
        val lockPath = "$directory/$name.lock"
        // A reference whose directory is gone has its lock's directory made, as git makes it, and removed after.
        val made = madeFor(writable, directory, lockPath)
        // A reference git holds locked is being moved: its reflog is left for the next time, as git leaves it.
        val lock = try {
            writable.create(lockPath)
        } catch (_: com.oddlyclever.kgit.GitException) {
            removeEmpty(writable, made)
            return 0
        }
        try {
            val bytes = storage.readWhole(logPath, limits) ?: return 0
            val lines = split(bytes)
            var resolved: Tip? = null
            suspend fun tip(): Tip = resolved ?: tipOf(directory, name).also { resolved = it }
            val kept = ArrayList<ByteArray>()
            var removed = 0
            for (line in lines) {
                val entry = Entry.parse(line)
                val goes = when {
                    entry == null -> false
                    entry.time < total -> true
                    entry.time < unreachable -> when (val t = tip()) {
                        Tip.None -> true
                        else -> !reach.reachable(entry.old, t) || !reach.reachable(entry.new, t)
                    }
                    else -> false
                }
                if (goes) removed++ else kept += if (entry == null) line else written(line)
            }
            // git rewrites every reflog it looks at, each entry as it writes one, so kgit does too.
            val out = ByteArray(kept.sumOf { it.size })
            var at = 0
            for (line in kept) {
                line.copyInto(out, at)
                at += line.size
            }
            if (!out.contentEquals(bytes)) writable.replace(logPath, out)
            lock.close()
            return removed
        } finally {
            withContext(NonCancellable) {
                bestEffort { lock.close() }
                bestEffort { writable.remove(lockPath) }
                removeEmpty(writable, made)
            }
        }
    }

    /** Makes the directories [lock] is to be in that are not there, below [directory]; returns them, deepest first. */
    private suspend fun madeFor(writable: WritableGitStorage, directory: String, lock: String): List<String> {
        val made = ArrayList<String>()
        var parent = Paths.parent(lock)
        while (parent != null && parent != directory && storage.kind(parent) == null) {
            made += parent
            parent = Paths.parent(parent)
        }
        if (made.isNotEmpty()) writable.makeDirectory(made.first())
        return made
    }

    private suspend fun removeEmpty(writable: WritableGitStorage, made: List<String>) {
        for (path in made) bestEffort { if (storage.list(path).isEmpty()) writable.remove(path) }
    }

    /** What [name]'s entries are reachable from now. */
    private suspend fun tipOf(directory: String, name: String): Tip {
        if (name == "HEAD") return Tip.Everything(references.all().mapNotNull { commitOf(it.id) })
        val id = if (directory == commonDirectory) {
            references.find(name)?.takeIf { it.name == name }?.id
        } else {
            storage.readStart("$directory/$name", ObjectId.DIGITS + 2)?.trim()?.let(ObjectId::parseOrNull)
        }
        return id?.let { commitOf(it) }?.let { Tip.One(it) } ?: Tip.None
    }

    /** The commit [id] is or leads to, through tags; null when it is missing or leads to something else. */
    private suspend fun commitOf(id: ObjectId): ObjectId? {
        if (!objects.contains(id)) return null
        return try {
            (objects.peel(id) as? Commit)?.id
        } catch (_: com.oddlyclever.kgit.GitException) {
            null
        }
    }

    private sealed interface Tip {
        data object None : Tip
        class One(val commit: ObjectId) : Tip
        class Everything(val commits: List<ObjectId>) : Tip
    }

    /** Which commits each tip reaches, found once each and kept for the run. */
    private inner class Reach(private val shallow: Set<ObjectId>) {
        private val found = HashMap<ObjectId, Set<ObjectId>>()
        private var everything: Set<ObjectId>? = null

        suspend fun reachable(id: ObjectId?, tip: Tip): Boolean {
            if (id == null) return true
            val commit = commitOf(id) ?: return true
            return when (tip) {
                is Tip.One -> commit in from(tip.commit)
                is Tip.Everything -> commit in (everything ?: tip.commits.flatMapTo(HashSet()) { from(it) }.also { everything = it })
                else -> false
            }
        }

        private suspend fun from(tip: ObjectId): Set<ObjectId> = found.getOrPut(tip) {
            val seen = HashSet<ObjectId>()
            val waiting = ArrayDeque(listOf(tip))
            while (waiting.isNotEmpty()) {
                val id = waiting.removeLast()
                if (!seen.add(id)) continue
                if (id in shallow) continue
                val commit = try {
                    objects.read(id) as? Commit
                } catch (_: com.oddlyclever.kgit.GitException) {
                    null
                } ?: continue
                for (parent in commit.parents) if (objects.contains(parent)) waiting += parent
            }
            seen
        }
    }

    /** One line of a reflog: what the reference named before and after, and when. */
    private class Entry(val old: ObjectId?, val new: ObjectId?, val time: Long) {
        companion object {
            fun parse(line: ByteArray): Entry? {
                val text = line.decodeToString()
                if (text.length < 2 * ObjectId.DIGITS + 2) return null
                val old = ObjectId.parseOrNull(text.take(ObjectId.DIGITS)) ?: return null
                val new = ObjectId.parseOrNull(text.substring(ObjectId.DIGITS + 1, 2 * ObjectId.DIGITS + 1)) ?: return null
                val head = text.substringBefore('\t')
                val close = head.lastIndexOf('>')
                if (close < 0) return null
                val time = head.substring(close + 1).trim().substringBefore(' ').toLongOrNull() ?: return null
                return Entry(old.takeUnless { it.isZero() }, new.takeUnless { it.isZero() }, time)
            }

            private fun ObjectId.isZero() = toString() == RefUpdates.ZERO
        }
    }

    /** The expiries the configuration gives each reference, as moments: entries before them go. */
    private class Policy(config: Config, private val now: Long) {
        private val total = config["gc.reflogexpire"]?.let { momentOf(it, now) } ?: (now - DEFAULT_TOTAL)
        private val unreachable = config["gc.reflogexpireunreachable"]?.let { momentOf(it, now) } ?: (now - DEFAULT_UNREACHABLE)

        /** Each pattern, in the order the configuration first names it, with what it sets. */
        private val patterns: List<Triple<String, Long?, Long?>> = buildList {
            val seen = LinkedHashSet<String>()
            for (key in config.keys) {
                if (!key.startsWith("gc.")) continue
                val pattern = when {
                    key.endsWith(".reflogexpireunreachable") -> key.removePrefix("gc.").removeSuffix(".reflogexpireunreachable")
                    key.endsWith(".reflogexpire") -> key.removePrefix("gc.").removeSuffix(".reflogexpire")
                    else -> continue
                }
                if (pattern.isEmpty() || !seen.add(pattern)) continue
                add(
                    Triple(
                        pattern,
                        config["gc.$pattern.reflogexpire"]?.let { momentOf(it, now) },
                        config["gc.$pattern.reflogexpireunreachable"]?.let { momentOf(it, now) },
                    ),
                )
            }
        }

        /** The moments before which [name]'s entries go, and its unreachable ones. */
        fun of(name: String): Pair<Long, Long> {
            for ((pattern, t, u) in patterns) {
                if (Wildmatch.matches(pattern.encodeToByteArray(), name.encodeToByteArray(), pathname = false)) return (t ?: NEVER) to (u ?: NEVER)
            }
            // The stash's reflog is the list of stashes, and git's general expiries never reach it: only a pattern does.
            if (name == "refs/stash") return NEVER to NEVER
            return total to unreachable
        }
    }

    companion object {
        /** No entry is older than this, so nothing goes. */
        const val NEVER = Long.MIN_VALUE

        private const val DAY = 24L * 60 * 60
        private const val DEFAULT_TOTAL = 90 * DAY
        private const val DEFAULT_UNREACHABLE = 30 * DAY
        private const val MOST_DEPTH = 64

        /**
         * The moment a reflog expiry says: entries before it go. A minus sign before a number of units ago is passed
         * over, as git passes over it. Anything not understood is never, which removes nothing that might be wanted.
         */
        fun momentOf(text: String, now: Long): Long {
            val value = text.trim().lowercase()
            when (value) {
                "never", "false" -> return NEVER
                "now" -> return now
                "all" -> return Long.MAX_VALUE
            }
            value.toLongOrNull()?.let { return it }
            val parts = value.split('.', ' ').filter(String::isNotEmpty)
            val ago = when {
                parts.size == 3 && parts[2] == "ago" -> parts.take(2)
                parts.size == 2 -> parts
                else -> return NEVER
            }
            // git's date reading passes over a minus sign: `-90.days.ago` is ninety days ago, never a moment to come.
            val count = ago[0].removePrefix("-").toLongOrNull() ?: return NEVER
            val unit = when (ago[1].removeSuffix("s")) {
                "second" -> 1L
                "minute" -> 60L
                "hour" -> 60L * 60
                "day" -> DAY
                "week" -> 7 * DAY
                "month" -> 30 * DAY
                "year" -> 365 * DAY
                else -> return NEVER
            }
            return now - count * unit
        }

        /**
         * [line] as git writes an entry it keeps when it rewrites a reflog: with the tab that comes before the message,
         * even when the message is empty, and its newline.
         */
        private fun written(line: ByteArray): ByteArray {
            val text = line.decodeToString().removeSuffix("\n")
            return (if ('\t' in text) "$text\n" else "$text\t\n").encodeToByteArray()
        }

        /** [bytes] as its lines, each with its newline. */
        private fun split(bytes: ByteArray): List<ByteArray> {
            val lines = ArrayList<ByteArray>()
            var start = 0
            for (i in bytes.indices) {
                if (bytes[i] == '\n'.code.toByte()) {
                    lines += bytes.copyOfRange(start, i + 1)
                    start = i + 1
                }
            }
            if (start < bytes.size) lines += bytes.copyOfRange(start, bytes.size)
            return lines
        }
    }
}
